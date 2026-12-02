package ai.kent.code;

import java.io.IOException;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class GitHubScopeTest {
    private static final String SHA = "a".repeat(40);
    private final GitHubScope pinned = new GitHubScope("org/one", "feature", SHA, "grant");

    @Test public void restrictsReadsToSelectedRepositoryAndSnapshot() throws Exception {
        JSONObject read = new JSONObject().put("repository", "https://github.com/Org/one.git").put("ref", "feature");
        assertNull(pinned.bind("github_read_file", read));
        assertEquals(SHA, read.getString("ref"));
        assertThrows(IOException.class, () -> pinned.bind("github_read_file", read.put("ref", "main")));
        assertThrows(IOException.class, () -> pinned.bind("github_list_files", read.put("repository","org/two")));
        assertThrows(IOException.class, () -> pinned.bind("github_search_code", new JSONObject().put("repository","org/one")));
        assertTrue(pinned.bind("github_list_repos", new JSONObject()).text.contains("org/one"));
    }

    @Test public void deniesOutOfScopeWriteAndRunBeforeRenderingArtifacts() throws Exception {
        JSONObject args = new JSONObject().put("repository","org/one").put("branch", "topic");
        assertThrows(IOException.class, () -> pinned.bind("github_commit_changes", args));
        pinned.bind("github_commit_changes", args.put("branch","feature"));
        assertEquals(SHA,args.getString("expected_head_sha"));
        GitHubClient client = new GitHubClient("", (method,path,body,token) -> {
            assertEquals("/repos/org/one/actions/runs/7", path);
            return "{\"id\":7,\"head_sha\":\"" + "b".repeat(40) + "\"}";
        });
        assertThrows(IOException.class, () -> client.workflowStatus("org/one","","",7,1,SHA));
    }

    @Test public void scopeHasExplicitRevocationAndProjectBoundary() throws Exception {
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        MissionStore store = new MissionStore(new MissionStore.Persistence() {
            byte[] data;
            public byte[] read() { return data; }
            public void write(byte[] value) { data = value; }
        });
        MissionStore.Mission mission = store.begin("read", "ai_flex", "model", "", true, "one");
        mission.workMode = WorkPolicy.EXTENDED;
        assertThrows(IOException.class, () -> GitHubScope.forMission(keys, mission));
        pinned.save(keys,"one");
        assertEquals(SHA, GitHubScope.forMission(keys, mission).sha);
        assertNull(GitHubScope.load(keys, "two"));
        JSONObject request = new JSONObject().put("repository","org/one");
        GitHubScope.authorizeImport(keys, mission, request);
        assertEquals(SHA, request.getString("ref"));
        GitHubScope.revoke(keys,"one");
        assertThrows(IOException.class, () -> GitHubScope.ensureCurrent(keys, mission, pinned));
    }
}
