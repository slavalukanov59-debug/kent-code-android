package ai.kent.code;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Single in-process worker, owned by a user-started service. The UI can detach at any boundary. */
final class AgentRuntime {
    interface Screen {
        void runtimeChanged();
        void runtimeMessage(ChatJournal.Record record);
        void runtimeStream(String partial);
        boolean runtimeExport(WorkspaceZipExporter.Archive archive);
    }

    record Approval(String id, String title, String detail, String project, String fingerprint) {}

    private final Context context;
    private final KentLocalData data;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ProjectPermissions permissions;
    private WeakReference<Screen> screen = new WeakReference<>(null);
    private volatile Session active;
    private volatile String partial = "";
    private final AtomicBoolean changeQueued = new AtomicBoolean();
    private Approval pending;
    private Boolean decision;

    AgentRuntime(Context context, KentLocalData data) {
        this.context = context;
        this.data = data;
        permissions = new ProjectPermissions(context);
        permissions.migrate(data.keys);
    }

    void attach(Screen listener) {
        screen = new WeakReference<>(listener);
        listener.runtimeChanged();
        listener.runtimeStream(partial);
    }

    void detach(Screen listener) {
        if (screen.get() == listener) screen.clear();
    }

    synchronized Approval approval() { return pending; }
    boolean busy() { return active != null; }
    boolean stopping() { Session session = active; return session != null && session.stopped; }
    boolean owns(String runId) { Session session = active; return session != null && session.mission.runId.equals(runId); }

    synchronized void decide(String id, boolean allow) { decide(id, allow, false); }

    synchronized void decide(String id, boolean allow, boolean remember) {
        if (pending == null || !pending.id.equals(id) || decision != null) return;
        Session session = active;
        allow = allow && session != null && !session.cancelled() && session.actionStillAllowed();
        if (allow && remember && !pending.project.isEmpty() && !pending.fingerprint.isEmpty())
            permissions.grantCheck(pending.project, pending.fingerprint);
        decision = allow;
        notifyAll();
    }

    synchronized void enqueue(MissionStore.Mission mission, String instruction, String key) {
        if (active != null) throw new IllegalStateException("Остановка предыдущей задачи ещё не завершена");
        if (mission.developerMode && !data.keys.toolsVerified(mission.provider, mission.model)) {
            String detail = "Проверьте инструменты выбранной модели в настройках подключения.";
            data.missions.noteError("Модель", detail);
            data.missions.finish(MissionStore.PAUSED);
            throw new IllegalStateException(detail);
        }
        String mode = data.missions.bindMode(permissions.mode(data.keys, mission.developerMode));
        active = new Session(mission, instruction, key, mode);
        try {
            context.startForegroundService(AgentService.intent(context, mission.runId));
        } catch (RuntimeException failure) {
            active = null;
            data.missions.noteError("Фоновая задача", "Android отклонил запуск. Откройте KENT и продолжите задачу.");
            data.missions.finish(MissionStore.PAUSED);
            throw new IllegalStateException("Android отклонил запуск фоновой задачи.", failure);
        }
    }

    synchronized void launch(String runId, Runnable onFinished) {
        if (!owns(runId) || active.started) return;
        Session session = active;
        session.started = true;
        new Thread(() -> {
            try {
                SafeWorkspace selected = null;
                if (session.hasWorkspaceContext()) {
                    if (!session.mission.workspaceId.isEmpty()) selected = LabWorkspace.open(context, session.mission.workspaceId);
                    else if (session.isExplanation()) selected = data.projects.projectWorkspace(session.mission.projectId);
                    else selected = data.workspace;
                }
                KentAgent.Events events = session;
                ToolDispatcher tools = session.mission.developerMode ? new ToolDispatcher(data.projects,
                        data.terminal, data.missions, events, session.mission.id,
                        () -> new GitHubClient(data.keys.loadGitHubToken()), new File(context.getCacheDir(), "workspace-zip"),
                        data.keys::exportSecrets) : null;
                session.agent = new KentAgent(selected, data.tokens, data.missions, events, tools);
                boolean autoWrite = !session.mission.developerMode && session.mission.workspaceId.isEmpty()
                        && session.mission.attempts == 1 && data.keys.autopilotEnabled();
                session.agent.task(session.mission, session.instruction, autoWrite, session.key);
            } catch (Exception failure) {
                if (owns(runId) && data.missions.hasActive()) {
                    String detail = SensitiveData.redact(String.valueOf(failure.getMessage()), session.key);
                    data.missions.noteError("Исполнение", detail);
                    data.missions.finish(session.stopped ? session.stopStatus : MissionStore.ERROR);
                    session.log("Ошибка", detail);
                }
            } finally {
                synchronized (AgentRuntime.this) {
                    if (active == session) {
                        if (session.mission.developerMode && session.mission.projectId.equals(data.keys.developerProject())) {
                            MissionStore.Mission completed = data.missions.find(session.mission.id);
                            if (completed != null && !completed.projectId.equals(session.mission.projectId))
                                data.keys.developerProject(completed.projectId);
                        }
                        pending = null;
                        decision = null;
                        active = null;
                        partial = "";
                        AgentRuntime.this.notifyAll();
                    }
                }
                main.post(() -> {
                    Screen listener = screen.get();
                    if (listener != null) {
                        listener.runtimeStream(partial);
                        listener.runtimeChanged();
                    }
                    onFinished.run();
                });
            }
        }, "kent-mission").start();
    }

    synchronized void stop(String status, String runId) {
        if (!owns(runId)) return;
        Session session = active;
        if (session.stopped) return;
        session.stopStatus = status;
        session.stopped = true;
        notifyAll();
        KentAgent agent = session.agent;
        if (agent != null) new Thread(agent::disconnectRequest, "kent-mission-stop").start();
        changed();
    }

    synchronized void systemStop(String runId, String detail) {
        if (!owns(runId) || active.stopped) return;
        try { data.missions.systemPauseReason(runId, detail); }
        finally { stop(MissionStore.PAUSED, runId); }
    }

    synchronized void startupFailure(String runId) {
        if (!owns(runId) || active.started) return;
        data.missions.noteError("Служба Android", "Не удалось показать уведомление и запустить задачу.");
        data.missions.finish(MissionStore.PAUSED);
        active = null;
        changed();
    }

    private void changed() {
        if (!changeQueued.compareAndSet(false, true)) return;
        main.postDelayed(() -> {
            changeQueued.set(false);
            Screen listener = screen.get();
            if (listener != null) listener.runtimeChanged();
        }, 90L);
    }

    private final class Session implements KentAgent.Events {
        final MissionStore.Mission mission;
        final String instruction, key, mode;
        boolean started;
        volatile KentAgent agent;
        volatile boolean stopped;
        volatile String stopStatus = MissionStore.PAUSED;
        private String currentTool = "";
        private org.json.JSONObject currentArgs;
        private String approvalTool = "";
        private org.json.JSONObject approvalArgs;

        Session(MissionStore.Mission mission, String instruction, String key, String mode) {
            this.mode = mode;
            this.mission = mission;
            this.instruction = instruction;
            this.key = key;
        }

        @Override public boolean cancelled() { return stopped || active != this; }
        @Override public String stopStatus() { return stopStatus; }
        @Override public SecureKeyStore settings() { return data.keys; }
        private boolean isExplanation() {
            return WorkPolicy.EXPLAIN.equals(mode) || WorkPolicy.EXPLAIN.equals(permissions.mode(data.keys, mission.developerMode));
        }

        @Override public boolean canRestoreWorkspaceHistory() {
            return hasWorkspaceContext() && (!isExplanation() || WorkPolicy.EXPLAIN.equals(mode));
        }

        @Override public boolean hasWorkspaceContext() {
            return WorkPolicy.hasWorkspaceContext(mode, mission.projectId, mission.workspaceId)
                    && WorkPolicy.hasWorkspaceContext(permissions.mode(data.keys, mission.developerMode),
                            mission.projectId, mission.workspaceId);
        }

        @Override public boolean allowTools() {
            return hasWorkspaceContext() && data.keys.toolsVerified(mission.provider, mission.model);
        }
        @Override public synchronized boolean permits(String name, org.json.JSONObject args) {
            if (args != null) {
                currentTool = name;
                currentArgs = args;
            }
            return permittedByProfile(name, args);
        }

        private synchronized boolean actionStillAllowed() {
            return allowTools() && permittedByProfile(approvalTool, approvalArgs);
        }

        private boolean permittedByProfile(String name, org.json.JSONObject args) {
            return WorkPolicy.allows(mode, name, args)
                    && WorkPolicy.allows(permissions.mode(data.keys, mission.developerMode), name, args)
                    && !(WorkPolicy.PROJECT.equals(mode) && "terminal_run".equals(name) && args != null
                            && !args.has("source") && data.missions.projectForRun(mission.runId).isEmpty());
        }
        @Override public int maxCalls(String id) { return data.keys.maxCalls(id); }
        @Override public int maxMinutes(String id) { return data.keys.maxMinutes(id); }
        @Override public String projectNotes() {
            return cancelled() ? "" : ProjectNotes.read(context, data.keys, mission.provider,
                    data.missions.projectForRun(mission.runId));
        }

        @Override public boolean allowsProjectEdits(String project) {
            return !cancelled() && project != null && project.equals(data.missions.projectForRun(mission.runId)) && permissions.editsAllowed(project);
        }

        @Override public void streamText(String text) {
            if (cancelled()) return;
            String value = SensitiveData.partial(text, key);
            partial = value;
            main.post(() -> {
                Screen listener = screen.get();
                if (listener != null && active == this) listener.runtimeStream(value);
            });
        }

        @Override public void log(String title, String text) {
            try {
                String safe = SensitiveData.redact(text, key);
                ChatJournal.Record record = data.chat.append(mission.id, title, safe);
                main.post(() -> {
                    Screen listener = screen.get();
                    if (listener != null) listener.runtimeMessage(record);
                });
            } catch (IOException failure) {
                throw new IllegalStateException("Запись в журнал чата не удалась", failure);
            }
        }

        @Override public void usage(TokenMeter.Snapshot snapshot) { changed(); }
        @Override public void missionChanged() { changed(); }

        @Override public boolean approveProjectCheck(String project, String fingerprint, String title, String detail) {
            if (project == null || project.isEmpty() || !project.equals(data.missions.projectForRun(mission.runId))
                    || fingerprint == null || fingerprint.isEmpty()) return approve(title, detail);
            if (!cancelled() && permissions.checkAllowed(project, fingerprint)) return true;
            return ask(title, detail, project, fingerprint);
        }

        @Override public boolean approve(String title, String detail) {
            return ask(title, detail, "", "");
        }

        private boolean ask(String title, String detail, String project, String fingerprint) {
            synchronized (AgentRuntime.this) {
                String requestedTool;
                org.json.JSONObject requestedArgs;
                synchronized (this) {
                    requestedTool = project.isEmpty() ? currentTool : "terminal_run";
                    requestedArgs = project.isEmpty() ? currentArgs : null;
                }
                try {
                    while (pending != null && !cancelled()) AgentRuntime.this.wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                if (cancelled()) return false;
                String safe = SensitiveData.redact(detail, key);
                if (!data.missions.approvalState(mission.runId, MissionStore.APPROVAL, title + "\n" + safe)) return false;
                synchronized (this) {
                    approvalTool = requestedTool;
                    approvalArgs = requestedArgs;
                }
                Approval requested = new Approval(UUID.randomUUID().toString(), title, safe, project, fingerprint);
                pending = requested;
                decision = null;
                changed();
                long deadline = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(5);
                try {
                    while (pending == requested && decision == null && !cancelled()) {
                        long remain = deadline - SystemClock.elapsedRealtime();
                        if (remain <= 0) {
                            stopped = true;
                            log("Пауза", "Время ожидания решения истекло. Продолжите задачу на экране.");
                            break;
                        }
                        AgentRuntime.this.wait(remain);
                    }
                    return pending == requested && !cancelled() && Boolean.TRUE.equals(decision) && actionStillAllowed();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    stopped = true;
                    return false;
                } finally {
                    if (pending == requested) {
                        pending = null;
                        decision = null;
                        data.missions.approvalState(mission.runId, MissionStore.RUNNING, "");
                        AgentRuntime.this.notifyAll();
                        changed();
                    }
                }
            }
        }

        @Override public boolean offerProjectExport(WorkspaceZipExporter.Archive archive) {
            CountDownLatch replied = new CountDownLatch(1);
            AtomicBoolean accepted = new AtomicBoolean(false);
            AtomicBoolean open = new AtomicBoolean(true);
            main.post(() -> {
                synchronized (open) {
                    Screen listener = screen.get();
                    if (open.getAndSet(false) && listener != null && !cancelled())
                        accepted.set(listener.runtimeExport(archive));
                }
                replied.countDown();
            });
            try { replied.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            synchronized (open) {
                open.set(false);
                return accepted.get();
            }
        }
    }
}
