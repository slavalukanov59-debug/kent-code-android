package ai.kent.code;

import org.json.JSONObject;

import java.io.IOException;
import java.util.UUID;

/** User-selected repository and optional pinned ref for one local project. */
final class GitHubScope {
    final String repository, ref, sha, id;
    private final String prior;

    GitHubScope(String repository, String ref, String sha, String id) {
        this(repository, ref, sha, id, "");
    }

    private GitHubScope(String repository, String ref, String sha, String id, String prior) {
        this.prior = prior;
        this.repository = repository;
        this.ref = ref;
        this.sha = sha;
        this.id = id;
    }

    private static String key(String project) { return "github.scope/" + project; }

    static GitHubScope load(SecureKeyStore keys, String project) throws IOException {
        String encoded = keys.prefs.getString(key(project), "");
        if (encoded.isEmpty()) return null;
        try {
            JSONObject data = new JSONObject(encoded);
            String identity = keys.githubProjectIdentity(project);
            if (identity.isEmpty() || !identity.equals(data.optString("projectIdentity"))
                    || !keys.prefs.getString("github.scopeEpoch", "original").equals(data.optString("epoch", "original")))
                return new GitHubScope("", "", "", "revoked");
            return new GitHubScope(data.getString("repo"), data.getString("ref"), data.getString("sha"),
                    data.getString("id"), data.optString("prior"));
        } catch (Exception invalid) { throw new IOException("Сохраните область GitHub заново."); }
    }

    static GitHubScope forMission(SecureKeyStore keys, MissionStore.Mission mission) throws IOException {
        if (keys == null) return null;
        if (mission == null) throw new IOException("Для GitHub нужна активная задача.");
        GitHubScope scope = load(keys, mission.projectId);
        if (scope == null && WorkPolicy.LEGACY.equals(mission.workMode)) return null;
        if (scope == null || scope.repository.isEmpty())
            throw new IOException("В разделе GitHub разрешите репозиторий для выбранного проекта.");
        return scope;
    }

    static GitHubScope authorizeImport(SecureKeyStore keys, MissionStore.Mission mission, JSONObject args) throws Exception {
        if (args.optString("repository").isEmpty()) return null;
        GitHubScope scope = forMission(keys, mission);
        if (scope == null) return null;
        scope.checkRepo(args.getString("repository"));
        if (!scope.ref.isEmpty()) args.put("ref", scope.allowedRef(args.optString("ref")));
        return scope;
    }

    void save(SecureKeyStore keys, String project) throws Exception {
        String identity = keys.githubProjectIdentity(project);
        if (!repository.isEmpty() && identity.isEmpty()) throw new IOException("Откройте существующую рабочую копию проекта.");
        JSONObject data = new JSONObject().put("repo", repository).put("ref", ref).put("sha", sha).put("id", id)
                .put("projectIdentity", identity)
                .put("prior", prior).put("epoch", keys.prefs.getString("github.scopeEpoch", "original"));
        synchronized (GitHubScope.class) {
            if (!keys.prefs.edit().putString(key(project), data.toString()).commit())
                throw new IOException("Не удалось сохранить область GitHub.");
        }
    }

    static void revoke(SecureKeyStore keys, String project) throws Exception {
        new GitHubScope("", "", "", UUID.randomUUID().toString()).save(keys, project);
    }

    String describe() { return repository.isEmpty() ? "Доступ отозван" : repository
            + (ref.isEmpty() ? " · все ветки" : " · " + ref + " @ " + sha); }

    private void checkRepo(String value) throws IOException {
        if (!repository.equalsIgnoreCase(GitHubClient.repository(value)))
            throw new IOException("Репозиторий находится вне разрешённой области задачи.");
    }

    boolean advertises(String name) {
        return ref.isEmpty() || !("github_search_code".equals(name) || "github_create_branch".equals(name)
                || "github_create_pull_request".equals(name) || ("github_get_diff".equals(name) && prior.isEmpty()));
    }

    static synchronized void observedCommit(SecureKeyStore keys, MissionStore.Mission mission, GitHubScope scope,
                                           GitHubClient.Result receipt) throws Exception {
        if (scope == null || scope.ref.isEmpty() || keys == null) return;
        String prefix = "https://github.com/" + scope.repository + "/commit/";
        if (!receipt.link.startsWith(prefix)) return;
        String next = receipt.link.substring(prefix.length());
        if (!next.matches("[0-9a-f]{40}")) return;
        ensureCurrent(keys, mission, scope);
        new GitHubScope(scope.repository, scope.ref, next, UUID.randomUUID().toString(), scope.sha)
                .save(keys, mission.projectId);
    }

    private String allowedRef(String requested) throws IOException {
        if (requested.isEmpty() || requested.equals(ref) || requested.equals(sha)) return sha;
        throw new IOException("Версия находится вне разрешённой области GitHub. Проверьте ветку или SHA.");
    }

    GitHubClient.Result bind(String name, JSONObject args) throws Exception {
        if ("github_list_repos".equals(name))
            return new GitHubClient.Result("Разрешённый репозиторий", describe(), "https://github.com/" + repository);
        checkRepo(args.getString("repository"));
        if (ref.isEmpty()) return null;
        String link = "https://github.com/" + repository + "/tree/" + sha;
        switch (name) {
            case "github_list_branches":
                return new GitHubClient.Result("Разрешённая версия", describe(), link);
            case "github_read_file":
            case "github_list_files":
            case "github_get_commit":
                if (args.optBoolean("history")) throw new IOException("Область ограничена одним снимком коммита.");
                args.put("ref", allowedRef(args.optString("ref")));
                break;
            case "github_get_workflow_status":
                if (args.optLong("run_id") > 0) break; // caller verifies the run SHA before reading its artifacts
                allowedRef(args.optString("branch"));
                allowedRef(args.optString("head_sha"));
                args.remove("branch");
                args.put("head_sha", sha);
                break;
            case "github_commit_changes":
                if (!ref.equals(args.optString("branch"))) throw new IOException("Ветка не входит в область записи.");
                allowedRef(args.optString("expected_head_sha"));
                args.put("expected_head_sha", sha);
                break;
            case "github_get_diff":
                args.put("head", allowedRef(args.optString("head")));
                String requestedBase = args.optString("base");
                args.put("base", !prior.isEmpty() && (requestedBase.isEmpty() || prior.equals(requestedBase))
                        ? prior : allowedRef(requestedBase));
                break;
            default:
                throw new IOException("Действие затрагивает другие ссылки GitHub. Измените область в разделе GitHub.");
        }
        return null;
    }

    static void ensureCurrent(SecureKeyStore keys, MissionStore.Mission mission, GitHubScope expected) throws IOException {
        if (keys == null) return;
        GitHubScope current = forMission(keys, mission);
        if (current == null ? expected != null : expected == null || !current.id.equals(expected.id))
            throw new IOException("Права GitHub изменились во время запроса. Обновите просмотр.");
    }
}
