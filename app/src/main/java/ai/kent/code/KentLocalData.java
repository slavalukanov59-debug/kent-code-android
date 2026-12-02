package ai.kent.code;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/** In-process owner of the local stores so Activity recreation cannot race recovery. */
final class KentLocalData {
    private static KentLocalData instance;
    final SafeWorkspace workspace;
    final SecureKeyStore keys;
    final ChatJournal chat;
    final TokenMeter tokens;
    final MissionStore missions;
    final ProjectService projects;
    final DiagnosticsStore diagnostics;
    final TermuxBridge officialTermux;
    final LocalTermuxBridge localTermux;
    final HeadlessTermux headless;
    final TerminalTools terminal;
    final AgentRuntime runtime;

    private KentLocalData(Context context) throws IOException {
        workspace = new SafeWorkspace(new File(context.getFilesDir(), "workspace"));
        keys = new SecureKeyStore(context);
        chat = new ChatJournal(context);
        tokens = new TokenMeter(context);
        missions = new MissionStore(context);
        projects = new ProjectService(workspace, context.getCacheDir());
        diagnostics = new DiagnosticsStore(context.getFilesDir());
        officialTermux = new TermuxBridge(context);
        localTermux = new LocalTermuxBridge(keys);
        headless = new HeadlessTermux(keys, officialTermux, localTermux);
        terminal = new TerminalTools(keys, officialTermux, localTermux, headless, diagnostics,
                context.getCacheDir());
        if (!missions.loadFailed()) recover(context, missions);
        tokens.recoverInterrupted();
        BudgetController.recoverInterrupted(keys);
        runtime = new AgentRuntime(context, this);
    }

    private static void recover(Context context, MissionStore store) {
        if (android.os.Build.VERSION.SDK_INT >= 30 && store.list().stream().anyMatch(m -> MissionStore.RUNNING.equals(m.status))) {
            try {
                android.app.ActivityManager am = context.getSystemService(android.app.ActivityManager.class);
                java.util.List<android.app.ApplicationExitInfo> recent = am.getHistoricalProcessExitReasons(null, 0, 1);
                if (!recent.isEmpty()) {
                    android.app.ApplicationExitInfo entry = recent.get(0);
                    String reason;
                    switch (entry.getReason()) {
                        case android.app.ApplicationExitInfo.REASON_USER_REQUESTED:
                        case android.app.ApplicationExitInfo.REASON_USER_STOPPED:
                            reason = "Android зафиксировал пользовательскую остановку процесса."; break;
                        case android.app.ApplicationExitInfo.REASON_LOW_MEMORY:
                            reason = "Android освободил память."; break;
                        case android.app.ApplicationExitInfo.REASON_ANR:
                        case android.app.ApplicationExitInfo.REASON_CRASH:
                        case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE:
                            reason = "Android зарегистрировал сбой или зависание приложения."; break;
                        default: reason = "Код завершения процесса Android: " + entry.getReason() + ".";
                    }
                    store.recoverInterrupted(reason, entry.getTimestamp());
                    return;
                }
            } catch (SecurityException unavailable) {
                // Older OEM implementations can withhold exit details for the application's own process.
            }
        }
        store.recoverInterrupted();
    }

    static synchronized KentLocalData get(Context context) throws IOException {
        if (instance == null) instance = new KentLocalData(context.getApplicationContext());
        return instance;
    }
}
