package ai.kent.code;

import java.util.Set;
import org.json.JSONObject;

/** Policy is checked both when tools are advertised and immediately before dispatch. */
final class WorkPolicy {
    static final String EXPLAIN = "explain", PROJECT = "project", EXTENDED = "extended", LEGACY = "legacy";
    private static final Set<String> READ = new java.util.HashSet<>(java.util.Arrays.asList("list_files", "read_file", "search_text", "mission_plan", "mission_checkpoint",
            "project_list", "project_tree", "project_read", "project_search", "project_inspect", "project_metadata", "project_diff"));
    private WorkPolicy() {}

    static boolean hasWorkspaceContext(String mode, String projectId, String workspaceId) {
        return !EXPLAIN.equals(mode) || !projectId.isEmpty() || !workspaceId.isEmpty();
    }

    static boolean allows(String mode, String name, JSONObject args) {
        if (LEGACY.equals(mode) || EXTENDED.equals(mode)) return true;
        if (READ.contains(name)) return true;
        if (!PROJECT.equals(mode)) return false;
        if (name.startsWith("github_") || "project_import".equals(name)) return false;
        if ("terminal_run".equals(name)) {
            if (args == null) return true;
            String fallback = "version".equals(args.optString("check")) ? "termux" : "project";
            return "project".equals(args.optString("source", fallback));
        }
        return name.startsWith("project_") || name.startsWith("terminal_") || "mission_checkpoint".equals(name)
                || "write_file".equals(name) || "edit_file".equals(name) || "delete_file".equals(name);
    }

    static String label(String mode) {
        switch (mode) {
            case PROJECT: return "Работа с проектом";
            case EXTENDED: return "Расширенная работа";
            case LEGACY: return "Режим 0.9";
            default: return "Объяснение";
        }
    }
}
