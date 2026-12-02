package ai.kent.code;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounded local line index, invalidated by the same revision token used for paged reads. */
final class ProjectSearch {
    private static final int PAGE_ENTRIES = 24;
    private static final int MAX_MATCHES = 24;
    private static final int MAX_INDEXED_BYTES = 192 * 1024;
    private record Indexed(String revision, String credentialSet, String text, int[] starts) {}
    private final Map<String, Indexed> index = new LinkedHashMap<>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Indexed> eldest) { return size() > 8; }
    };
    private final ProjectService projects;

    ProjectSearch(ProjectService projects) { this.projects = projects; }

    JSONObject search(String project, String query, long offset, int firstLine, BooleanSupplier cancelled, String... credentials)
            throws IOException, JSONException {
        if (query.isEmpty() || query.length() > 512 || query.indexOf('\n') >= 0)
            throw new IOException("Укажите строку поиска длиной до 512 символов");
        ProjectService.TreePage tree = projects.tree(project, "", offset, PAGE_ENTRIES, true);
        String needle = query.toLowerCase(Locale.ROOT);
        JSONArray matches = new JSONArray();
        JSONObject result = new JSONObject().put("matches", matches);
        StringBuilder hashes = new StringBuilder();
        for (String credential : credentials) hashes.append(ProjectHistory.hash(credential));
        String credentialSet = ProjectHistory.hash(hashes.toString());
        int skipped = 0;
        for (String path : tree.paths) {
            if (cancelled.getAsBoolean()) throw new IOException("Поиск остановлен");
            if (!path.endsWith("/")) {
                String fullPath = projects.filePath(project, path);
                WorkspaceZipExporter.Metadata meta = projects.exporter().metadata(fullPath, false);
                if (meta.bytes() <= MAX_INDEXED_BYTES) {
                    Indexed source = lines(project, path, meta.revision(), credentialSet, credentials);
                    if (source != null) {
                        for (int line = firstLine; line < source.starts().length; line++) {
                            int begin = source.starts()[line];
                            int stop = line + 1 == source.starts().length ? source.text().length() : source.starts()[line + 1] - 1;
                            String value = source.text().substring(begin, stop);
                            int at = value.toLowerCase(Locale.ROOT).indexOf(needle);
                            if (at < 0) continue;
                            if (matches.length() == MAX_MATCHES) return result.put("next_offset", offset)
                                    .put("next_line", line).put("skipped_unindexed_files", skipped);
                            // Unicode case folding can change length; clamp the excerpt to the original line.
                            int start = Math.min(value.length(), Math.max(0, at - 40));
                            matches.put(new JSONObject().put("path", path).put("line", line + 1)
                                    .put("text", value.substring(start, Math.min(value.length(), start + 180))));
                        }
                    } else skipped++;
                } else skipped++;
            }
            firstLine = 0;
            offset++;
        }
        if (tree.hasMore) result.put("next_offset", tree.nextOffset).put("next_line", 0);
        return result.put("skipped_unindexed_files", skipped);
    }

    private synchronized Indexed lines(String project, String path, String revision, String credentialSet, String[] credentials) throws IOException {
        String key = projects.filePath(project, path);
        Indexed cached = index.get(key);
        if (cached != null && cached.revision().equals(revision) && cached.credentialSet().equals(credentialSet)) return cached.text() == null ? null : cached;
        String body;
        try {
            body = projects.currentText(project, path);
        } catch (IOException e) {
            String detail = e.getMessage();
            if (detail == null || !detail.contains("двоичные") && !detail.contains("UTF-8")) throw e;
            index.put(key, new Indexed(revision, credentialSet, null, null));
            return null;
        }
        if (body == null || !projects.exporter().metadata(key, false).revision().equals(revision))
            throw new IOException("Файл изменился во время поиска. Повторите поиск.");
        if (SensitiveData.containsCredential(body, credentials)) {
            index.put(key, new Indexed(revision, credentialSet, null, null));
            return null;
        }
        int count = 1;
        for (int i = 0; i < body.length(); i++) if (body.charAt(i) == '\n') count++;
        int[] starts = new int[count];
        for (int i = 0, line = 1; i < body.length(); i++) if (body.charAt(i) == '\n') starts[line++] = i + 1;
        Indexed current = new Indexed(revision, credentialSet, body, starts);
        index.put(key, current);
        return current;
    }
}
