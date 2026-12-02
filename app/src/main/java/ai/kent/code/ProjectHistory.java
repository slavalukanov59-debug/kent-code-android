package ai.kent.code;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/** Content-addressed text checkpoints kept outside the workspace. All state changes share its lock. */
final class ProjectHistory {
    static final String ABSENT = "absent";
    private static final long MAX_STORED_BYTES = 128L << 20;
    private static final int MAX_FILES = 256;
    private final SafeWorkspace workspace;
    private final ProjectService projects;
    private final Path root;

    ProjectHistory(ProjectService projects, SafeWorkspace workspace) {
        this.projects = projects;
        this.workspace = workspace;
        this.root = workspace.root().toPath().resolveSibling(workspace.root().getName() + "-history");
    }

    record Point(String id, String label, String state, long created, int files) {}
    record Edit(String before, String after) {}
    static final class InterruptedChange extends IOException {
        InterruptedChange(String point, Exception cause) {
            super("Результат записи требует сверки. Откройте историю проекта и проверьте точку " + point, cause);
        }
    }
    record Review(Point point, String revision, String diff, boolean conflict) {}

    static String hash(String value) {
        return value == null ? ABSENT : WorkspaceZipExporter.toHex(WorkspaceZipExporter.sha256Digest()
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private Path folder(String project) throws IOException {
        if (project.isEmpty()) throw new IOException("Выберите проект");
        projects.open(project);
        Path dir = root.resolve(hash(project));
        Files.createDirectories(dir);
        return dir;
    }

    String create(String project, String task, String label) throws IOException, JSONException {
        synchronized (workspace) {
            Path dir = folder(project);
            String id = UUID.randomUUID().toString();
            JSONObject point = new JSONObject().put("id", id).put("task", task)
                    .put("label", label.substring(0, Math.min(120, label.length())))
                    .put("state", "open").put("created", System.currentTimeMillis()).put("files", new JSONObject());
            save(dir, point);
            writeAtomic(dir.resolve("active-" + hash(task)), id);
            return id;
        }
    }

    String change(String project, String task, String label, Map<String, Edit> edits) throws IOException, JSONException {
        synchronized (workspace) {
            Path dir = folder(project);
            if (edits.isEmpty() || edits.size() > MAX_FILES) throw new IOException("Недопустимое количество правок");
            for (Map.Entry<String, Edit> e : edits.entrySet()) {
                String actual = projects.currentText(project, e.getKey());
                if (!Objects.equals(actual, e.getValue().before())) throw conflict(e.getKey());
                if (e.getValue().after() != null && (e.getValue().after().indexOf('\0') >= 0 ||
                        e.getValue().after().getBytes(StandardCharsets.UTF_8).length > SafeWorkspace.MAX_PROJECT_EDIT_BYTES))
                    throw new IOException("Требуется текст UTF-8 в пределах лимита правки");
            }
            Path active = dir.resolve("active-" + hash(task));
            JSONObject point = Files.exists(active) ? readPoint(dir, read(active)) : null;
            if (point != null) reconcile(project, dir, point);
            if (point == null || !point.getString("state").equals("open")
                    || !continues(point.getJSONObject("files"), edits)) {
                point = readPoint(dir, create(project, task, label));
            }
            JSONObject pending = new JSONObject();
            for (Map.Entry<String, Edit> e : edits.entrySet()) {
                pending.put(e.getKey(), new JSONObject().put("from", blob(dir, e.getValue().before()))
                        .put("to", blob(dir, e.getValue().after())));
            }
            point.put("pending", pending);
            save(dir, point);
            try {
                for (Map.Entry<String, Edit> e : edits.entrySet()) {
                    if (!projects.applyText(project, e.getKey(), e.getValue().before(), e.getValue().after()))
                        throw conflict(e.getKey());
                }
                merge(point);
                save(dir, point);
            } catch (IOException | JSONException failure) {
                throw new InterruptedChange(point.getString("id"), failure);
            }
            return point.getString("id");
        }
    }

    private static boolean continues(JSONObject files, Map<String, Edit> edits) throws JSONException {
        int count = files.length();
        for (Map.Entry<String, Edit> e : edits.entrySet()) {
            JSONObject previous = files.optJSONObject(e.getKey());
            if (previous == null) count++;
            else if (!previous.getString("to").equals(hash(e.getValue().before()))) return false;
        }
        return count <= MAX_FILES;
    }

    private static void merge(JSONObject point) throws JSONException {
        JSONObject pending = point.getJSONObject("pending");
        JSONObject files = point.getJSONObject("files");
        for (Iterator<String> it = pending.keys(); it.hasNext();) {
            String path = it.next();
            JSONObject edit = pending.getJSONObject(path);
            if (!files.has(path)) files.put(path, new JSONObject().put("from", edit.getString("from")));
            files.getJSONObject(path).put("to", edit.getString("to"));
        }
        point.remove("pending");
    }

    private void reconcile(String project, Path dir, JSONObject point) throws IOException, JSONException {
        JSONObject pending = point.optJSONObject("pending");
        if (pending == null) return;
        boolean allBefore = true, allAfter = true;
        for (Iterator<String> it = pending.keys(); it.hasNext();) {
            String path = it.next();
            String actual = hash(projects.currentText(project, path));
            JSONObject entry = pending.getJSONObject(path);
            allBefore &= actual.equals(entry.getString("from"));
            allAfter &= actual.equals(entry.getString("to"));
        }
        if (allAfter) merge(point);
        else if (allBefore) point.remove("pending");
        else throw new IOException("Прерванная запись: проверьте файлы в истории проекта. Точка " + point.getString("id"));
        save(dir, point);
    }

    List<Point> list(String project) throws IOException, JSONException {
        synchronized (workspace) {
            Path dir = folder(project);
            List<Point> out = new ArrayList<>();
            try (Stream<Path> files = Files.list(dir)) {
                Iterator<Path> it = files.iterator();
                while (it.hasNext()) {
                    Path name = it.next();
                    if (name.getFileName().toString().endsWith(".json")) out.add(info(new JSONObject(read(name))));
                }
            }
            out.sort(Comparator.comparingLong(Point::created).reversed());
            return out;
        }
    }

    List<String> paths(String project, String id) throws IOException, JSONException {
        synchronized (workspace) {
            List<String> result = new ArrayList<>();
            affected(readPoint(folder(project), id)).keys().forEachRemaining(result::add);
            result.sort(String::compareTo);
            return result;
        }
    }

    void discard(String project, String id, String expectedVersion) throws IOException, JSONException {
        synchronized (workspace) {
            Path dir = folder(project);
            JSONObject point = readPoint(dir, id);
            if (!manifestRevision(dir, id).equals(expectedVersion)) throw new IOException("Содержимое точки изменилось");
            if (point.has("pending") || "restoring".equals(point.getString("state")))
                throw new IOException("Сначала завершите восстановление прерванной записи");
            Path active = dir.resolve("active-" + hash(point.getString("task")));
            if (Files.exists(active) && read(active).equals(id)) Files.delete(active);
            Files.delete(manifest(dir, id));
            Set<String> used = new HashSet<>();
            try (Stream<Path> entries = Files.list(dir)) {
                Iterator<Path> it = entries.iterator();
                while (it.hasNext()) {
                    Path name = it.next();
                    if (!name.getFileName().toString().endsWith(".json")) continue;
                    JSONObject other = new JSONObject(read(name));
                    for (String group : new String[]{"files", "pending"}) {
                        JSONObject changes = other.optJSONObject(group);
                        if (changes == null) continue;
                        for (Iterator<String> paths = changes.keys(); paths.hasNext();) {
                            JSONObject change = changes.getJSONObject(paths.next());
                            used.add(change.getString("from"));
                            used.add(change.getString("to"));
                        }
                    }
                }
            }
            try (Stream<Path> entries = Files.list(dir)) {
                Iterator<Path> it = entries.iterator();
                while (it.hasNext()) {
                    Path name = it.next();
                    String key = name.getFileName().toString();
                    if (key.matches("[0-9a-f]{64}") && !used.contains(key)) Files.delete(name);
                }
            }
        }
    }

    Review review(String project, String id, String file, String... credentials) throws IOException, JSONException {
        synchronized (workspace) {
            Path dir = folder(project);
            JSONObject point = readPoint(dir, id);
            JSONObject files = affected(point);
            boolean conflict = false;
            StringBuilder diff = new StringBuilder();
            for (Iterator<String> it = files.keys(); it.hasNext();) {
                String path = it.next();
                if (!file.isEmpty() && !path.equals(file)) continue;
                JSONObject entry = files.getJSONObject(path);
                String live = null;
                String actual = "недоступно";
                try {
                    live = projects.currentText(project, path);
                    actual = hash(live);
                } catch (IOException unreadable) {
                    if (Thread.currentThread().isInterrupted()) throw unreadable;
                }
                boolean changed = !canRestore(point, path, entry, actual);
                conflict |= changed;
                if (diff.length() > 30_000) continue;
                if (changed) diff.append("Конфликт · ").append(path).append(" · текущий SHA-256 ").append(actual).append('\n');
                String from = content(dir, entry.getString("from"));
                String to = content(dir, entry.getString("to"));
                if (from != null && SensitiveData.containsCredential(from, credentials) ||
                        to != null && SensitiveData.containsCredential(to, credentials)) {
                    diff.append("[Файл содержит закрытые учётные данные]\n");
                    continue;
                }
                diff.append(WorkDiff.preview(path, from, to));
                if (changed && live != null && !SensitiveData.containsCredential(live, credentials) && diff.length() < 30_000) {
                    diff.append("После правки агента → текущая версия\n")
                            .append(WorkDiff.preview(path, to, live));
                }
            }
            if (diff.length() > 30_000) diff.setLength(30_000);
            if (diff.length() == 30_000) diff.append("\n[Показана часть diff. Для подробностей выберите файл.]");
            return new Review(info(point), manifestRevision(dir, id), diff.toString(), conflict);
        }
    }

    record FileDiff(String revision, WorkDiff.Page page) {}

    FileDiff fileDiff(String project, String id, String path, boolean live, int offset, int limit,
                      String expectedRevision, String... credentials) throws IOException, JSONException {
        synchronized (workspace) {
            Path dir = folder(project);
            JSONObject point = readPoint(dir, id);
            JSONObject entry = affected(point).getJSONObject(path);
            String before = content(dir, entry.getString(live ? "to" : "from"));
            String after = live ? projects.currentText(project, path) : content(dir, entry.getString("to"));
            String revision = manifestRevision(dir, id) + (live ? "-" + hash(after) : "");
            if (!expectedRevision.isEmpty() && !expectedRevision.equals(revision)) throw conflict(path);
            if (before != null && SensitiveData.containsCredential(before, credentials) ||
                    after != null && SensitiveData.containsCredential(after, credentials))
                throw new IOException("Файл содержит закрытые учётные данные");
            return new FileDiff(revision, WorkDiff.page(path, before, after, offset, limit));
        }
    }

    void restore(String project, String id, String approvedRevision) throws IOException, JSONException {
        synchronized (workspace) {
            Path dir = folder(project);
            if (!manifestRevision(dir, id).equals(approvedRevision)) throw new IOException("Точка изменилась. Обновите diff.");
            JSONObject point = readPoint(dir, id);
            if ("restored".equals(point.getString("state"))) return;
            JSONObject files = affected(point);
            Map<String, String> changes = new LinkedHashMap<>();
            for (Iterator<String> it = files.keys(); it.hasNext();) {
                String path = it.next();
                JSONObject entry = files.getJSONObject(path);
                String current = projects.currentText(project, path);
                if (!canRestore(point, path, entry, hash(current))) throw conflict(path);
                String before = content(dir, entry.getString("from"));
                if (!Objects.equals(current, before)) changes.put(path, hash(current));
            }
            point.put("state", "restoring");
            save(dir, point);
            try {
                for (Map.Entry<String, String> e : changes.entrySet()) {
                    String path = e.getKey();
                    String current = projects.currentText(project, path);
                    String before = content(dir, files.getJSONObject(path).getString("from"));
                    if (!hash(current).equals(e.getValue()) || !projects.applyText(project, path, current, before))
                        throw conflict(path);
                }
                point.remove("pending");
                point.put("state", "restored");
                point.put("files", files);
                save(dir, point);
            } catch (IOException | JSONException failure) {
                throw new InterruptedChange(id, failure);
            }
        }
    }

    private static boolean canRestore(JSONObject point, String path, JSONObject entry, String actual) throws JSONException {
        if (actual.equals(entry.getString("to"))) return true;
        if (!"open".equals(point.getString("state")) && actual.equals(entry.getString("from"))) return true;
        JSONObject pending = point.optJSONObject("pending");
        return pending != null && pending.has(path) && actual.equals(pending.getJSONObject(path).getString("from"));
    }

    private static JSONObject affected(JSONObject point) throws JSONException {
        if (!point.has("pending")) return point.getJSONObject("files");
        JSONObject copy = new JSONObject(point.toString());
        merge(copy);
        return copy.getJSONObject("files");
    }

    private static IOException conflict(String path) {
        return new IOException("Конфликт версии: " + path + ". Обновите файл и сравните изменения.");
    }

    private static Point info(JSONObject point) throws JSONException {
        return new Point(point.getString("id"), point.getString("label"),
                point.has("pending") ? "interrupted" : point.getString("state"),
                point.getLong("created"), affected(point).length());
    }

    private static String manifestRevision(Path dir, String id) throws IOException {
        return hash(read(manifest(dir, id)));
    }

    private static Path manifest(Path dir, String id) throws IOException {
        if (!id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw new IOException("Недопустимый номер точки");
        return dir.resolve(id + ".json");
    }

    private static JSONObject readPoint(Path dir, String id) throws IOException, JSONException {
        return new JSONObject(read(manifest(dir, id)));
    }

    private static void save(Path dir, JSONObject point) throws IOException, JSONException {
        writeAtomic(manifest(dir, point.getString("id")), point.toString());
    }

    private static String read(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static String blob(Path dir, String value) throws IOException {
        String digest = hash(value);
        if (value == null || Files.exists(dir.resolve(digest))) return digest;
        long used = value.getBytes(StandardCharsets.UTF_8).length;
        try (Stream<Path> files = Files.list(dir)) {
            Iterator<Path> it = files.iterator();
            while (it.hasNext()) {
                used += Files.size(it.next());
                if (used > MAX_STORED_BYTES) throw new IOException("История проекта достигла 128 МиБ. Освободите место в истории проекта.");
            }
        }
        writeAtomic(dir.resolve(digest), value);
        return digest;
    }

    private static String content(Path dir, String digest) throws IOException {
        if (ABSENT.equals(digest)) return null;
        if (!digest.matches("[a-f0-9]{64}")) throw new IOException("Неверная ссылка истории");
        String text = read(dir.resolve(digest));
        if (!hash(text).equals(digest)) throw new IOException("Контрольная сумма версии файла не совпала");
        return text;
    }

    private static void writeAtomic(Path destination, String value) throws IOException {
        Path tmp = Files.createTempFile(destination.getParent(), ".stage-", "");
        try {
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp.toFile())) {
                out.write(value.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
