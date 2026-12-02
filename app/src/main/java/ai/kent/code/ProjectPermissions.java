package ai.kent.code;

import android.content.Context;
import android.content.SharedPreferences;

/** Project IDs come from ProjectService. Legacy projects begin without a persistent write grant. */
final class ProjectPermissions {
    private final SharedPreferences grants;
    private final Context context;

    ProjectPermissions(Context context) {
        this.context = context.getApplicationContext();
        grants = context.getSharedPreferences("kent_project_permissions", Context.MODE_PRIVATE);
    }

    void migrate(SecureKeyStore keys) {
        if (grants.contains("original_developer")) return;
        if (!grants.edit().putBoolean("original_developer", keys.developerMode()).commit())
            throw new IllegalStateException("Не удалось сохранить исходный профиль работы");
    }

    String mode(SecureKeyStore keys, boolean developer) {
        if (!developer) return grants.contains("mode") || !keys.autopilotEnabled() ? WorkPolicy.EXPLAIN : WorkPolicy.LEGACY;
        // An existing 0.9 developer session retains a separate approval for every remote operation.
        String mode = grants.getString("mode", "");
        if (mode.isEmpty()) return grants.getBoolean("original_developer", false) ? WorkPolicy.LEGACY : WorkPolicy.PROJECT;
        return WorkPolicy.EXTENDED.equals(mode) ? WorkPolicy.EXTENDED : WorkPolicy.EXPLAIN.equals(mode) ? WorkPolicy.EXPLAIN : WorkPolicy.PROJECT;
    }

    void mode(String selected) {
        if (!grants.edit().putString("mode", selected).commit()) throw new IllegalStateException("Не удалось сохранить режим");
    }

    boolean checkAllowed(String project, String fingerprint) {
        String binding = directoryIdentity(context, project);
        return !binding.isEmpty() && !fingerprint.isEmpty()
                && binding.equals(grants.getString(checkKey(project, fingerprint), ""));
    }

    void grantCheck(String project, String fingerprint) {
        String identity = directoryIdentity(context, project);
        if (identity.isEmpty()) throw new IllegalStateException("Рабочая копия проекта недоступна");
        if (!grants.edit().putString(checkKey(project, fingerprint), identity).commit())
            throw new IllegalStateException("Не удалось сохранить разрешение");
    }

    void revokeChecks(String project) {
        SharedPreferences.Editor change = grants.edit();
        String prefix = checkKey(project, "");
        for (String key : grants.getAll().keySet()) if (key.startsWith(prefix)) change.remove(key);
        if (!change.commit()) throw new IllegalStateException("Не удалось отозвать разрешения");
    }

    private static String checkKey(String project, String fingerprint) {
        return "check:" + project.length() + ":" + project + ":" + fingerprint;
    }

    static String directoryIdentity(Context context, String project) {
        if (project == null || project.isEmpty()) return "";
        try {
            java.io.File directory = KentLocalData.get(context).projects.projectWorkspace(project).root();
            android.system.StructStat stat = android.system.Os.lstat(directory.getPath());
            return android.system.OsConstants.S_ISDIR(stat.st_mode) ? stat.st_dev + ":" + stat.st_ino : "";
        } catch (java.io.IOException | android.system.ErrnoException invalid) {
            return "";
        }
    }

    boolean editsAllowed(String projectId) {
        String binding = directoryIdentity(context, projectId);
        return !binding.isEmpty() && binding.equals(grants.getString("edit-directory:" + projectId, ""));
    }

    void setEditsAllowed(String projectId, boolean allowed) {
        if (projectId == null || projectId.isEmpty()) throw new IllegalArgumentException("Выберите проект");
        SharedPreferences.Editor change = grants.edit();
        if (allowed) {
            String binding = directoryIdentity(context, projectId);
            if (binding.isEmpty()) throw new IllegalStateException("Рабочая копия проекта недоступна");
            change.putString("edit-directory:" + projectId, binding);
        } else change.remove("edit-directory:" + projectId);
        if (!change.commit()) throw new IllegalStateException("Не удалось сохранить разрешение");
    }
}
