package ai.kent.code;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** Developer Mode operations on project directories and files. */
final class ProjectTools {
    private static final int MAX_TEXT_CHARS = 5_000;
    private final ProjectService projects;
    private final MissionStore missions;
    private final KentAgent.Events events;
    private final GitHubAgentTools.ClientSource github;
    private final File exportCache;
    private final Supplier<String[]> secretValues;
    private final Map<String, String> generatedRevisions = new HashMap<>();
    private final Object transferLock = new Object();
    private Thread transferThread;
    private GitHubClient importClient;
    private boolean interruptedByCancel;

    ProjectTools(ProjectService projects, MissionStore missions, KentAgent.Events events,
                 GitHubAgentTools.ClientSource github, File exportCache, Supplier<String[]> secretValues) {
        this.projects = projects;
        this.missions = missions;
        this.events = events;
        this.github = github;
        this.exportCache = exportCache;
        this.secretValues = secretValues;
    }

    ToolDispatcher.Result execute(String name, JSONObject args, String apiKey) {
        if (events.cancelled()) return new ToolDispatcher.Result("Действие остановлено.", false, true);
        MissionStore.Mission mission = missions.active();
        String project = args.optString("project", mission == null ? "" : mission.projectId);
        String path = args.optString("path");
        String target = path.isEmpty() ? project : project.isEmpty() ? path : project + "/" + path;
        String action = missions.startAction(name, redact(target, apiKey), mutates(name));
        events.missionChanged();
        boolean transfer = "project_import".equals(name) || "project_export".equals(name);
        if (transfer) beginTransfer();
        Outcome outcome;
        try {
            validate(name, args);
            outcome = events.cancelled() ? stoppedOrDenied() : scopedRun(name, args, project, path, apiKey, mission);
        } catch (ProjectHistory.InterruptedChange uncertain) {
            outcome = new Outcome(uncertain.getMessage(), MissionStore.UNKNOWN, false, "", "");
        } catch (Exception failure) {
            outcome = new Outcome(errorText(failure), events.cancelled() ? MissionStore.INTERRUPTED : MissionStore.FAILED,
                    false, "", "");
        } finally {
            if (transfer) endTransfer();
        }
        String result = redact(outcome.text, apiKey);
        missions.finishAction(action, outcome.status, result, outcome.changed,
                redact(outcome.patch, apiKey), redact(outcome.reason, apiKey));
        events.missionChanged();
        return new ToolDispatcher.Result(result, MissionStore.DENIED.equals(outcome.status) || MissionStore.UNKNOWN.equals(outcome.status),
                !MissionStore.SUCCEEDED.equals(outcome.status));
    }

    void cancel() {
        GitHubClient client;
        synchronized (transferLock) {
            if (transferThread != null && !transferThread.isInterrupted()) {
                interruptedByCancel = true;
                transferThread.interrupt();
            }
            client = importClient;
        }
        if (client != null) client.cancel();
    }

    private void beginTransfer() {
        synchronized (transferLock) {
            transferThread = Thread.currentThread();
        }
    }

    private void endTransfer() {
        synchronized (transferLock) {
            if (interruptedByCancel) Thread.interrupted();
            interruptedByCancel = false;
            importClient = null;
            transferThread = null;
        }
    }

    private Outcome scopedRun(String name, JSONObject args, String project, String path, String apiKey,
                              MissionStore.Mission mission) throws Exception {
        if (mission == null || !mission.developerMode) throw new IOException("Нет активной задачи разработчика");
        boolean selects = "project_open".equals(name) || "project_create".equals(name) || "project_import".equals(name);
        if (!project.equals(mission.projectId) && !selects)
            throw new IOException("Путь находится за пределами выбранного проекта. Используйте project_open.");
        boolean readsExternal = "project_import".equals(name);
        if (readsExternal) GitHubScope.authorizeImport(events.settings(), mission, args);
        if (selects && (!project.equals(mission.projectId) || readsExternal)) {
            String detail = project + (readsExternal ? "\nИсточник: " +
                    args.optString("repository", args.optString("zip_path")) + "\nВерсия: " + args.optString("ref") : "");
            if (!events.approve("Область задачи · " + name, redact(detail, apiKey)) || events.cancelled())
                return stoppedOrDenied();
        }
        return run(name, args, project, path, apiKey);
    }

    private static void validate(String name, JSONObject args) throws JSONException, IOException {
        JSONArray tools = new JSONArray();
        addTools(tools);
        for (int i = 0; i < tools.length(); i++) {
            JSONObject function = tools.getJSONObject(i).getJSONObject("function");
            if (!name.equals(function.getString("name"))) continue;
            JSONObject spec = function.getJSONObject("parameters");
            JSONArray required = spec.getJSONArray("required");
            for (int j = 0; j < required.length(); j++) {
                if (!args.has(required.getString(j))) throw new IOException("Укажите параметр " + required.getString(j));
            }
            JSONObject properties = spec.getJSONObject("properties");
            for (Iterator<String> it = args.keys(); it.hasNext();) {
                String key = it.next();
                JSONObject field = properties.optJSONObject(key);
                Object value = args.get(key);
                if (field == null) throw new IOException("Неизвестный параметр " + key);
                boolean valid = switch (field.getString("type")) {
                    case "string" -> value instanceof String;
                    case "integer" -> value instanceof Integer || value instanceof Long;
                    case "boolean" -> value instanceof Boolean;
                    default -> false;
                };
                if (!valid) throw new IOException("Неверный тип параметра " + key);
            }
            return;
        }
        throw new IOException("Неизвестный инструмент проектов");
    }

    private String taskId() throws IOException {
        MissionStore.Mission mission = missions.active();
        if (mission == null) throw new IOException("Задача остановлена");
        return mission.id;
    }

    private Outcome run(String name, JSONObject args, String project, String path, String apiKey) throws Exception {
        switch (name) {
            case "project_create":
                project = projects.create(required(args, "project"));
                missions.selectProject(project);
                return success("Папка проекта создана и выбрана: " + project + ". Добавьте исходные файлы.");
            case "project_open":
                project = projects.open(required(args, "project"));
                missions.selectProject(project);
                return success("Выбран проект: " + project);
            case "project_list": {
                List<String> items = projects.list();
                int offset = bounded(args, "offset", 0, 0, Integer.MAX_VALUE);
                int limit = bounded(args, "limit", 35, 1, 500);
                int end = (int) Math.min(items.size(), (long) offset + limit);
                List<String> page = offset >= items.size() ? Collections.emptyList() : items.subList(offset, end);
                return success(paths("Проекты (" + items.size() + ")", page, offset, end < items.size()));
            }
            case "project_tree": {
                project = selected(project);
                long offset = nonnegativeOffset(args);
                int limit = bounded(args, "limit", 50, 1, 500);
                ProjectService.TreePage page = projects.tree(project, args.optString("directory"),
                        offset, limit, args.optBoolean("recursive", true));
                return success(paths("Дерево проекта " + project, page.paths, offset, page.hasMore));
            }
            case "project_read": {
                project = selected(project);
                long offset = nonnegativeOffset(args);
                SafeWorkspace.TextPage page = projects.read(project, path, offset,
                        bounded(args, "max_chars", MAX_TEXT_CHARS, 1, MAX_TEXT_CHARS));
                if (args.has("revision") && !page.revision.equals(args.getString("revision")))
                    throw new IOException("Файл изменился с предыдущей страницы. Начните чтение сначала.");
                projects.exporter().requireDisclosable(projects.filePath(project, path), page.revision, credentials(apiKey));
                JSONObject result = new JSONObject().put("path", path).put("bytes", page.bytes)
                        .put("revision", page.revision).put("offset", offset).put("truncated", !page.eof);
                if (offset == 0 && page.bytes <= SafeWorkspace.MAX_PROJECT_EDIT_BYTES) {
                    var meta = projects.exporter().metadata(projects.filePath(project, path), true);
                    if (!meta.revision().equals(page.revision)) throw new IOException("Файл изменился во время чтения");
                    result.put("sha256", meta.sha256());
                }
                if (!page.eof) result.put("next_offset", page.nextOffset);
                return success(result.put("text", page.text).toString());
            }
            case "project_metadata": {
                var meta = projects.exporter().metadata(projects.filePath(selected(project), path), true);
                return success(new JSONObject().put("path", path).put("bytes", meta.bytes())
                        .put("revision", meta.revision()).put("sha256", meta.sha256()).toString());
            }
            case "project_inspect": {
                ProjectService.TreePage page = projects.tree(selected(project), "", 0, 60, false);
                return success(paths("Проект " + project, page.paths, 0, page.hasMore));
            }
            case "project_search":
                return success(projects.search.search(selected(project), required(args, "query"), nonnegativeOffset(args),
                        bounded(args, "line_offset", 0, 0, Integer.MAX_VALUE), events::cancelled, credentials(apiKey)).toString());
            case "project_checkpoint":
                return success("Контрольная точка: " + projects.history.create(selected(project), taskId(), required(args, "label")));
            case "project_diff": {
                project = selected(project);
                if (!args.has("checkpoint")) {
                    JSONArray points = new JSONArray();
                    List<ProjectHistory.Point> all = projects.history.list(project);
                    int offset = bounded(args, "offset", 0, 0, Integer.MAX_VALUE);
                    for (int i = offset; i < all.size() && i - offset < 20; i++) {
                        var point = all.get(i);
                        points.put(new JSONObject().put("id", point.id()).put("files", point.files())
                                .put("label", point.label()).put("state", point.state()));
                    }
                    JSONObject result = new JSONObject().put("checkpoints", points);
                    if ((long)offset + points.length() < all.size()) result.put("next_offset", offset + points.length());
                    return success(result.toString());
                }
                if (!path.isEmpty()) {
                    var file = projects.history.fileDiff(project, required(args, "checkpoint"), path, args.optBoolean("live"),
                            bounded(args, "offset", 0, 0, Integer.MAX_VALUE), MAX_TEXT_CHARS,
                            args.optString("revision"), credentials(apiKey));
                    JSONObject result = new JSONObject().put("revision", file.revision()).put("diff", file.page().text())
                            .put("truncated", file.page().more());
                    if (file.page().more()) result.put("next_offset", file.page().nextOffset());
                    return success(result.toString());
                }
                ProjectHistory.Review review = projects.history.review(project, required(args, "checkpoint"), path, credentials(apiKey));
                String diff = review.diff();
                int start = bounded(args, "offset", 0, 0, diff.length());
                int end = Math.min(start + MAX_TEXT_CHARS, diff.length());
                JSONObject page = new JSONObject().put("revision", review.revision()).put("conflict", review.conflict())
                        .put("diff", diff.substring(start, end));
                if (end < diff.length()) page.put("next_offset", end);
                return success(page.toString());
            }
            case "project_restore": {
                String id = required(args, "checkpoint");
                ProjectHistory.Review review = projects.history.review(selected(project), id, "", credentials(apiKey));
                if (!review.revision().equals(required(args, "revision"))) throw new IOException("Точка изменилась. Обновите diff.");
                if (review.conflict()) throw new IOException("После записи файлы изменились. Сравните project_diff.");
                if (!events.approve("Откат изменений · " + project, redact(id + "\n" + review.diff(), apiKey)) || events.cancelled())
                    return stoppedOrDenied();
                projects.history.restore(project, id, review.revision());
                return new Outcome("Восстановлена точка " + id, MissionStore.SUCCEEDED, review.point().files() > 0, "", "");
            }
            case "project_move":
                return move(args, selected(project), path, apiKey);
            case "project_write":
            case "project_edit":
                return change(name, args, selected(project), path, apiKey);
            case "project_delete":
                return delete(args, selected(project), path, apiKey);
            case "project_export":
                return export(selected(project));
            case "project_import":
                return importProject(args, required(args, "project"), apiKey);
            default:
                throw new IOException("Неизвестный инструмент проектов.");
        }
    }

    private Outcome change(String name, JSONObject args, String project, String path, String apiKey) throws Exception {
        String scopedPath = projects.filePath(project, path);
        String before = projects.currentText(project, path);
        String expected = required(args, "expected_sha256");
        if (!ProjectHistory.hash(before).equals(expected))
            throw new IOException("Исходный SHA-256 изменился. Перечитайте файл и подготовьте новую правку.");
        String after = "project_write".equals(name) ? args.getString("content")
                : SafeWorkspace.replaceFragment(before, args.getString("old_text"), args.getString("new_text"),
                args.optBoolean("replace_all", false));
        if (before != null && SensitiveData.containsCredential(before, credentials(apiKey)) ||
                SensitiveData.containsCredential(after, credentials(apiKey))) {
            throw new IOException("Текст содержит данные, похожие на закрытые учётные данные.");
        }
        if (Objects.equals(before, after)) return success("Содержимое файла уже совпадает: " + scopedPath);
        boolean owned = before == null || digest(before).equals(generatedRevisions.get(scopedPath));
        String patch = owned ? WorkDiff.preview(scopedPath, before, after) : WorkDiff.between(scopedPath, before, after);
        String reason = args.optString("reason").trim();
        if (!owned && !events.allowsProjectEdits(project) && !events.approve("Изменение файла · " + scopedPath,
                redact(reason.isEmpty() ? patch : reason + "\n\n" + patch, apiKey))) return stoppedOrDenied();
        if (events.cancelled()) return stoppedOrDenied();
        missions.expectFile(project, path, before, after);
        String checkpoint = projects.history.change(project, taskId(), reason.isEmpty() ? path : reason,
                Collections.singletonMap(path, new ProjectHistory.Edit(before, after)));
        if (owned) generatedRevisions.put(scopedPath, digest(after));
        else generatedRevisions.remove(scopedPath);
        return new Outcome("Файл сохранён: " + scopedPath + "\nSHA-256 " + digest(after) + "\nТочка " + checkpoint, MissionStore.SUCCEEDED, true, patch, reason);
    }

    private Outcome move(JSONObject args, String project, String path, String apiKey) throws Exception {
        String to = required(args, "destination");
        String before = projects.currentText(project, path);
        if (before == null || !ProjectHistory.hash(before).equals(required(args, "expected_sha256")))
            throw new IOException("Исходный файл изменился. Перечитайте его.");
        if (SensitiveData.containsCredential(before, credentials(apiKey))) throw new IOException("Файл содержит закрытые учётные данные.");
        if (projects.currentText(project, to) != null) throw new IOException("Файл назначения уже существует");
        String detail = project + "/" + path + " → " + to + "\nSHA-256 " + ProjectHistory.hash(before);
        if (!events.allowsProjectEdits(project) && !events.approve("Перемещение файла", detail) || events.cancelled())
            return stoppedOrDenied();
        Map<String, ProjectHistory.Edit> edits = new LinkedHashMap<>();
        edits.put(to, new ProjectHistory.Edit(null, before));
        edits.put(path, new ProjectHistory.Edit(before, null));
        String id = projects.history.change(project, taskId(), "Перемещение " + path, edits);
        return new Outcome(detail + "\nТочка " + id, MissionStore.SUCCEEDED, true,
                "rename from " + path + "\nrename to " + to, args.optString("reason"));
    }

    private Outcome delete(JSONObject args, String project, String path, String apiKey) throws Exception {
        ProjectService.DeletePlan plan = projects.prepareDelete(project, path);
        String reason = args.optString("reason").trim();
        String preview = plan.path + "\nОбъект переместится в корзину проектов. Его можно восстановить.";
        if (!reason.isEmpty()) preview += "\nПричина: " + reason;
        if (!events.approve("Переместить в корзину", redact(preview, apiKey)) || events.cancelled()) {
            return stoppedOrDenied();
        }
        ProjectService.TrashEntry trash = projects.delete(plan);
        MissionStore.Mission mission = missions.active();
        if (mission != null && (mission.projectId.equals(trash.project) ||
                mission.projectId.startsWith(trash.project + "/"))) missions.selectProject("");
        generatedRevisions.keySet().removeIf(key -> key.equals(trash.project) || key.startsWith(trash.project + "/"));
        return new Outcome("В корзине: " + trash.project + " · " + trash.id, MissionStore.SUCCEEDED, true, "", reason);
    }

    private Outcome export(String project) throws Exception {
        WorkspaceZipExporter.Archive archive = projects.exporter().stage(project, exportCache, secretValues.get());
        boolean accepted = false;
        try {
            if (!events.cancelled()) accepted = events.offerProjectExport(archive);
            if (!accepted) {
                if (events.cancelled()) return stoppedOrDenied();
                throw new IOException("Не удалось открыть сохранение проверенного ZIP. Повторите экспорт из менеджера проектов.");
            }
            return success("ZIP подготовлен и проверен: " + archive.suggestedName + "\nФайлов: " + archive.fileCount +
                    " · " + archive.bytes + " байт\nSHA-256 " + archive.sha256 +
                    "\nНажмите «Сохранить подготовленный ZIP» в чате и выберите место в системном окне Android.");
        } finally {
            if (!accepted) archive.close();
        }
    }

    private Outcome importProject(JSONObject args, String project, String apiKey) throws Exception {
        String repository = args.optString("repository").trim();
        String zip = args.optString("zip_path");
        if (repository.isEmpty() == zip.isEmpty()) {
            throw new IOException("Укажите один источник: repository или zip_path, либо выберите ZIP в менеджере проектов.");
        }
        MissionStore.Mission mission = missions.active();
        GitHubScope grant = GitHubScope.authorizeImport(events.settings(), mission, args);
        ProjectService.ImportTarget destination = projects.prepareTarget(project);
        try (ProjectService.PreparedImport prepared = repository.isEmpty()
                ? projects.prepareWorkspaceZip(zip, args.optString("sha256"))
                : prepareGitHub(repository, args.optString("ref"))) {
            String source = prepared.source + "\nФайлов: " + prepared.fileCount + " · " + prepared.bytes + " байт" +
                    (prepared.skippedCount > 0 ? " · Пропущено: " + prepared.skippedCount : "") +
                    (prepared.sha256.isEmpty() ? "" : "\nSHA-256 " + prepared.sha256);
            boolean replace = destination.exists && events.approve("Заменить проект · " + project,
                    redact(source + "\nТекущая папка будет перемещена в корзину проектов целиком.", apiKey));
            if (destination.exists && !replace || events.cancelled()) return stoppedOrDenied();
            if (!repository.isEmpty()) GitHubScope.ensureCurrent(events.settings(), mission, grant);
            ProjectService.ImportResult result = projects.publish(prepared, destination, replace, events::cancelled);
            missions.selectProject(result.project);
            return new Outcome("Импортирован проект " + result.project + "\n" + source +
                    (result.previousProject == null ? "" : "\nПредыдущая папка в корзине: " + result.previousProject.id),
                    MissionStore.SUCCEEDED, result.fileCount > 0, "", "");
        }
    }

    private ProjectService.PreparedImport prepareGitHub(String repository, String ref) throws Exception {
        GitHubClient client = github.get();
        synchronized (transferLock) {
            ProjectService.checkInterrupted();
            if (events.cancelled()) throw new IOException("Импорт GitHub остановлен.");
            importClient = client;
        }
        return projects.prepareGitHub(client, repository, ref);
    }

    private String[] credentials(String apiKey) {
        String[] known = secretValues.get();
        String[] values = java.util.Arrays.copyOf(known, known.length + 1);
        values[known.length] = apiKey;
        return values;
    }

    private String redact(String value, String apiKey) {
        String text = SensitiveData.redact(value, apiKey);
        for (String secret : secretValues.get()) {
            if (secret != null && secret.length() >= 8) text = text.replace(secret, "[секрет скрыт]");
        }
        return text;
    }

    private static String digest(String text) {
        return WorkspaceZipExporter.toHex(WorkspaceZipExporter.sha256Digest().digest(
                text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static String paths(String title, List<String> items, long offset, boolean hasMore) {
        StringBuilder result = new StringBuilder(title);
        int count = 0;
        for (String item : items) {
            if (count > 0 && result.length() + item.length() > MAX_TEXT_CHARS) break;
            result.append('\n').append(item);
            count++;
        }
        if (count == 0 && items.isEmpty()) result.append("\nЗаписей нет.");
        if (hasMore || count < items.size()) result.append("\nnext_offset=").append(offset + count);
        return result.toString();
    }

    private static String selected(String project) throws IOException {
        if (project.isEmpty()) throw new IOException("Сначала выберите существующий проект или создайте папку проекта.");
        return project;
    }

    private static String required(JSONObject args, String name) throws IOException, JSONException {
        String value = args.getString(name);
        if (value.trim().isEmpty()) throw new IOException("Укажите параметр " + name);
        return value;
    }

    private static long nonnegativeOffset(JSONObject args) throws IOException, JSONException {
        long value = args.has("offset") ? args.getLong("offset") : 0;
        if (value < 0) throw new IOException("Смещение должно быть неотрицательным");
        return value;
    }

    private static int bounded(JSONObject args, String name, int fallback, int minimum, int maximum)
            throws IOException, JSONException {
        long value = args.has(name) ? args.getLong(name) : fallback;
        if (value < minimum || value > maximum) throw new IOException("Недопустимое значение параметра " + name);
        return (int) value;
    }

    private static String errorText(Exception error) {
        if (error instanceof SocketException || error instanceof SocketTimeoutException ||
                error instanceof UnknownHostException) return "Связь с GitHub недоступна. Импорт не завершён.";
        if (error instanceof JSONException) return "Проверьте обязательные параметры инструмента.";
        String message = error.getMessage();
        return message == null || message.isEmpty() ? "Действие с проектом завершилось ошибкой." : message;
    }

    private static boolean mutates(String name) {
        switch (name) {
            case "project_create": case "project_write": case "project_edit": case "project_delete":
            case "project_import": case "project_export": case "project_move": case "project_restore": return true;
            default: return false;
        }
    }

    private Outcome stoppedOrDenied() {
        return events.cancelled() ? new Outcome("Действие остановлено.", MissionStore.INTERRUPTED, false, "", "")
                : new Outcome("Пользователь отклонил действие.", MissionStore.DENIED, false, "", "");
    }

    private static Outcome success(String text) {
        return new Outcome(text, MissionStore.SUCCEEDED, false, "", "");
    }

    private static final class Outcome {
        final String text, status, patch, reason;
        final boolean changed;

        Outcome(String text, String status, boolean changed, String patch, String reason) {
            this.text = text;
            this.status = status;
            this.changed = changed;
            this.patch = patch;
            this.reason = reason;
        }
    }

    static void addTools(JSONArray tools) throws JSONException {
        tools.put(schema("project_create", "Create an actual private workspace directory and select it for this task.",
                strings("project"), "project"));
        tools.put(schema("project_open", "Select an existing workspace project for this task.",
                strings("project"), "project"));
        tools.put(schema("project_list", "List existing project directories. Use next_offset for more.",
                strings().put("offset", typed("integer")).put("limit", typed("integer"))));
        tools.put(schema("project_tree", "List files in the selected project or a relative subdirectory. Use next_offset for more.",
                strings("project", "directory").put("offset", typed("integer")).put("limit", typed("integer"))
                        .put("recursive", typed("boolean"))));
        tools.put(schema("project_read", "Read a UTF-8 source page. Pass the reported next_offset to continue.",
                strings("project", "path", "revision").put("offset", typed("integer")).put("max_chars", typed("integer")), "path"));
        tools.put(schema("project_metadata", "Read file size, revision and SHA-256.", strings("project", "path"), "path"));
        tools.put(schema("project_inspect", "Inspect the selected project root for instructions and build files.", strings("project")));
        tools.put(schema("project_search", "Local case-insensitive search in indexed UTF-8 files up to 192 KiB. Pass next_offset and next_line for more.",
                strings("project", "query").put("offset", typed("integer")).put("line_offset", typed("integer")), "query"));
        tools.put(schema("project_checkpoint", "Start a recoverable group of subsequent file edits for this task.",
                strings("project", "label"), "label"));
        tools.put(schema("project_diff", "List project checkpoints or read the diff of a checkpoint. Pass path to filter, offset for next page.",
                strings("project", "checkpoint", "path", "revision").put("live", typed("boolean")).put("offset", typed("integer"))));
        tools.put(schema("project_restore", "Review and undo checkpoint changes. Concurrent edits block restore.",
                strings("project", "checkpoint", "revision"), "checkpoint", "revision"));
        tools.put(schema("project_move", "Move a UTF-8 project file to a new relative path after matching its SHA-256.",
                strings("project", "path", "destination", "expected_sha256", "reason"), "path", "destination", "expected_sha256", "reason"));
        tools.put(schema("project_write", "Save a UTF-8 project file. Set expected_sha256 to the hash from read or metadata, or 'absent' for a new file.",
                strings("project", "path", "content", "reason", "expected_sha256"), "path", "content", "reason", "expected_sha256"));
        tools.put(schema("project_edit", "Replace an exact text fragment in a project file.",
                strings("project", "path", "old_text", "new_text", "reason", "expected_sha256").put("replace_all", typed("boolean")),
                "path", "old_text", "new_text", "reason", "expected_sha256"));
        tools.put(schema("project_delete", "Ask before moving a file or project to recoverable trash. Omit path for the whole project.",
                strings("project", "path", "reason"), "reason"));
        tools.put(schema("project_export", "Prepare and verify a real ZIP, then offer the user the Android save dialog.",
                strings("project")));
        tools.put(schema("project_import", "Import a GitHub repository at a ref, or a workspace ZIP at zip_path. Existing targets require approval.",
                strings("project", "repository", "ref", "zip_path", "sha256"), "project"));
    }

    private static JSONObject strings(String... names) throws JSONException {
        JSONObject properties = new JSONObject();
        for (String name : names) properties.put(name, typed("string"));
        return properties;
    }

    private static JSONObject typed(String type) throws JSONException {
        return new JSONObject().put("type", type);
    }

    private static JSONObject schema(String name, String description, JSONObject properties, String... mandatory)
            throws JSONException {
        JSONArray required = new JSONArray();
        for (String field : mandatory) required.put(field);
        JSONObject parameters = new JSONObject().put("type", "object").put("properties", properties)
                .put("required", required).put("additionalProperties", false);
        return new JSONObject().put("type", "function").put("function", new JSONObject()
                .put("name", name).put("description", description).put("parameters", parameters));
    }
}
