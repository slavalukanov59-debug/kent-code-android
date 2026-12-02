package ai.kent.code;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class ProjectHistoryTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private SafeWorkspace workspace;
    private File cache;
    private ProjectService projects;
    private static final String PROJECT = "Новый проект";
    private static final String FILE = "src/Main.java";

    @Before public void setup() throws Exception {
        workspace = new SafeWorkspace(folder.newFolder("workspace"));
        cache = folder.newFolder("cache");
        projects = new ProjectService(workspace, cache);
        projects.create(PROJECT);
    }

    private String change(String file, String old, String next) throws Exception {
        return projects.history.change(PROJECT, "mission-1", file,
                Collections.singletonMap(file, new ProjectHistory.Edit(old, next)));
    }

    @Test public void groupSurvivesProcessRestartAndRestoresExactBytes() throws Exception {
        String before = "\ufeffПервая\r\nСтрока";
        projects.applyText(PROJECT, FILE, null, before);
        String id = projects.history.create(PROJECT, "mission-1", "Исправление");
        assertEquals(id, change(FILE, before, "Исправлено\n"));
        assertEquals(id, change("тест 🐈.txt", null, "проверка"));
        projects = new ProjectService(workspace, cache);
        ProjectHistory.Review review = projects.history.review(PROJECT, id, FILE);
        assertFalse(review.conflict());
        assertTrue(review.diff().contains("Исправлено"));
        assertEquals(2, projects.history.paths(PROJECT, id).size());
        projects.history.restore(PROJECT, id, review.revision());
        assertEquals(before, projects.currentText(PROJECT, FILE));
        assertNull(projects.currentText(PROJECT, "тест 🐈.txt"));
        assertEquals("restored", projects.history.list(PROJECT).get(0).state());
        assertFalse(projects.list().toString().contains("history"));
    }

    @Test public void staleInputsAndManualChangesBlockTheWholeUndo() throws Exception {
        String point = change(FILE, null, "a");
        change("other", null, "b");
        assertThrows(IOException.class, () -> change(FILE, "stale", "bad"));
        var original = projects.history.review(PROJECT, point, "");
        projects.applyText(PROJECT, FILE, "a", "modified by user");
        var conflicting = projects.history.review(PROJECT, point, "");
        assertTrue(conflicting.conflict());
        assertTrue(conflicting.diff().contains("modified by user"));
        assertThrows(IOException.class, () -> projects.history.restore(PROJECT, point, original.revision()));
        assertEquals("b", projects.currentText(PROJECT, "other"));
        String next = change(FILE, "modified by user", "after explicit reread");
        assertNotEquals(point, next);
        projects.history.restore(PROJECT, next, projects.history.review(PROJECT, next, "").revision());
        assertEquals("modified by user", projects.currentText(PROJECT, FILE));
    }

    @Test public void checkpointVersionBindsApprovalAndGcKeepsSharedContent() throws Exception {
        String one = change(FILE, null, "shared");
        var review = projects.history.review(PROJECT, one, "");
        change("a", null, "added");
        assertThrows(IOException.class, () -> projects.history.restore(PROJECT, one, review.revision()));
        String two = projects.history.create(PROJECT, "mission-1", "next");
        change(FILE, "shared", "new");
        projects.history.discard(PROJECT, one, projects.history.review(PROJECT, one, "").revision());
        projects.history.restore(PROJECT, two, projects.history.review(PROJECT, two, "").revision());
        assertEquals("shared", projects.currentText(PROJECT, FILE));
    }

    @Test public void duplicateInputsCannotOverwriteDestinationAndUnsafeNamesFailClosed() throws Exception {
        projects.applyText(PROJECT, FILE, null, "main");
        projects.applyText(PROJECT, "existing", null, "user");
        Map<String, ProjectHistory.Edit> files = new LinkedHashMap<>();
        files.put(FILE, new ProjectHistory.Edit("main", null));
        files.put("existing", new ProjectHistory.Edit(null, "main"));
        assertThrows(IOException.class, () -> projects.history.change(PROJECT, "task", "move", files));
        assertEquals("main", projects.currentText(PROJECT, FILE));
        assertThrows(IOException.class, () -> change("../other", null, "bad"));
        assertThrows(IOException.class, () -> change(".env", null, "bad"));
        assertThrows(IOException.class, () -> change("binary.bin", null, "a\0b"));
        assertTrue(projects.history.list(PROJECT).isEmpty());
    }

    @Test public void pageDigestMatchesBytesAndSearchInvalidatesCachedRevision() throws Exception {
        String original = "\ufeffВажная строка\r\nбез перевода строки";
        projects.applyText(PROJECT, "s/file", null, original);
        var meta = projects.exporter().metadata(projects.filePath(PROJECT, "s/file"), true);
        assertEquals(ProjectHistory.hash(original), meta.sha256());
        assertEquals(original.getBytes(StandardCharsets.UTF_8).length, meta.bytes());
        Files.write(workspace.resolve(PROJECT + "/s/.env").toPath(), "Важная утечка".getBytes(StandardCharsets.UTF_8));
        JSONObject page = projects.search.search(PROJECT, "ВАЖН", 0, 0, () -> false);
        assertEquals(1, page.getJSONArray("matches").length());
        assertEquals(1, page.getJSONArray("matches").getJSONObject(0).getInt("line"));
        projects.applyText(PROJECT, "s/file", original, "исправлено");
        assertEquals(0, projects.search.search(PROJECT, "ВАЖН", 0, 0, () -> false).getJSONArray("matches").length());
    }

    @Test public void searchCursorSkipsAlreadyDeliveredLines() throws Exception {
        projects.applyText(PROJECT, "long", null, String.join("\n", Collections.nCopies(31, "Да")));
        var first = projects.search.search(PROJECT, "да", 0, 0, () -> false);
        assertEquals(24, first.getJSONArray("matches").length());
        var next = projects.search.search(PROJECT, "да", first.getLong("next_offset"), first.getInt("next_line"), () -> false);
        assertEquals(7, next.getJSONArray("matches").length());
        assertEquals(25, next.getJSONArray("matches").getJSONObject(0).getInt("line"));
        assertFalse(next.has("next_offset"));
    }

    @Test public void credentialsCannotBeReconstructedFromArbitraryPagesOrSearchExcerpts() throws Exception {
        String known = "opaque-fixture-credential-value";
        String contents = "a".repeat(65530) + known + " important";
        projects.applyText(PROJECT, "one.txt", null, contents);
        String full = projects.filePath(PROJECT, "one.txt");
        var page = projects.read(PROJECT, "one.txt", 65534, 3);
        assertEquals(3, page.text.length());
        assertThrows(IOException.class, () -> projects.exporter().requireDisclosable(full, page.revision, known));
        assertEquals(1, projects.search.search(PROJECT, "important", 0, 0, () -> false).getJSONArray("matches").length());
        assertEquals(0, projects.search.search(PROJECT, "important", 0, 0, () -> false, known).getJSONArray("matches").length());
        assertFalse(SensitiveData.containsCredential("<List key={row.id}/>"));
        projects.applyText(PROJECT, "two.txt", null, "ghp_" + "q".repeat(36));
        try (var zip = projects.exporter().stage(PROJECT, cache, known)) {
            assertEquals(0, zip.fileCount);
        }
    }

    @Test public void versionedToolsHonorScopeAndExplicitProjectGrant() throws Exception {
        MissionStore store = new MissionStore(new MissionStore.Persistence() {
            byte[] data;
            public byte[] read() { return data; }
            public void write(byte[] buffer) { data = buffer; }
        });
        store.begin("исправить файл", "ai-flex", "model", "", true, PROJECT);
        projects.create("other");
        projects.applyText(PROJECT, FILE, null, "before");
        class Events implements KentAgent.Events {
            boolean granted = false;
            int prompts = 0;
            public boolean allowsProjectEdits(String project) { return granted && PROJECT.equals(project); }
            public boolean approve(String title, String detail) { prompts++; return false; }
            public void log(String title, String detail) {}
            public boolean cancelled() { return false; }
            public String stopStatus() { return MissionStore.PAUSED; }
            public void usage(TokenMeter.Snapshot snapshot) {}
            public void missionChanged() {}
        }
        Events events = new Events();
        ProjectTools tools = new ProjectTools(projects, store, events, () -> null, cache, () -> new String[0]);
        JSONObject args = new JSONObject().put("path", FILE);
        JSONObject read = new JSONObject(tools.execute("project_read", args, "key-for-test").text);
        JSONObject edit = new JSONObject().put("path", FILE).put("content", "after").put("reason", "fix")
                .put("expected_sha256", read.getString("sha256"));
        assertTrue(tools.execute("project_write", edit, "key-for-test").review);
        assertEquals(1, events.prompts);
        events.granted = true;
        assertFalse(tools.execute("project_write", edit, "key-for-test").failed);
        assertEquals(1, events.prompts);
        assertEquals("after", projects.currentText(PROJECT, FILE));
        assertTrue(tools.execute("project_write", edit, "key-for-test").failed);
        assertTrue(tools.execute("project_write", edit.put("project", "other"), "key-for-test").failed);
        assertNull(projects.currentText("other", FILE));
        assertTrue(tools.execute("project_open", new JSONObject().put("project", "other"), "key-for-test").review);
        assertEquals(PROJECT, store.active().projectId);
        assertTrue(tools.execute("project_read", args.put("max_chars", "100"), "key-for-test").failed);
    }

    @Test public void wideDiffCanBeReadInFullWithoutExposingLaterManualCredentials() throws Exception {
        String before = "a".repeat(90_000), after = "b".repeat(90_000);
        projects.applyText(PROJECT, FILE, null, before);
        String id = change(FILE, before, after);
        int start = 0;
        String version = "";
        StringBuilder all = new StringBuilder();
        while (true) {
            var diff = projects.history.fileDiff(PROJECT, id, FILE, false, start, 4087, version);
            version = diff.revision();
            all.append(diff.page().text());
            if (!diff.page().more()) break;
            start = diff.page().nextOffset();
        }
        assertTrue(all.toString().contains("-" + before + "\n"));
        assertTrue(all.toString().contains("+" + after + "\n"));
        String privateValue = "private-fixture-token";
        projects.applyText(PROJECT, FILE, after, privateValue);
        assertThrows(IOException.class, () -> projects.history.fileDiff(PROJECT, id, FILE, true, 0, 100, "", privateValue));
        assertFalse(projects.history.review(PROJECT, id, FILE, privateValue).diff().contains(privateValue));
    }

    @Test public void interruptedMoveIsReconciledWithoutRepeatingTheMutation() throws Exception {
        projects.applyText(PROJECT, "old", null, "original");
        String id = projects.history.create(PROJECT, "mission-1", "move");
        Map<String, ProjectHistory.Edit> files = new LinkedHashMap<>();
        files.put("new", new ProjectHistory.Edit(null, "original"));
        files.put("old", new ProjectHistory.Edit("original", null));
        projects.history.change(PROJECT, "mission-1", "move", files);
        // Durable on-disk fixture: the process was killed after the first path was written.
        java.nio.file.Path manifest = workspace.root().toPath().resolveSibling("workspace-history")
                .resolve(ProjectHistory.hash(PROJECT)).resolve(id + ".json");
        JSONObject point = new JSONObject(new String(Files.readAllBytes(manifest), StandardCharsets.UTF_8));
        point.put("pending", point.getJSONObject("files")).put("files", new JSONObject());
        Files.write(manifest, point.toString().getBytes(StandardCharsets.UTF_8));
        projects.applyText(PROJECT, "old", null, "original");
        ProjectService reloaded = new ProjectService(workspace, cache);
        var review = reloaded.history.review(PROJECT, id, "");
        assertEquals("interrupted", review.point().state());
        assertFalse(review.conflict());
        reloaded.history.restore(PROJECT, id, review.revision());
        assertNull(reloaded.currentText(PROJECT, "new"));
        assertEquals("original", reloaded.currentText(PROJECT, "old"));
    }

    @Test public void safDocumentBatchStagesRealBytesAndRejectsRenamesOrPartialCopies() throws Exception {
        byte[] binary = {0, 1, (byte) 0xff};
        var a = new ProjectImporter.Document("имя.bin", () -> new java.io.ByteArrayInputStream(binary));
        var blocked = new ProjectImporter.Document("secrets.json", () -> { throw new AssertionError("private file opened"); });
        try (var prepared = projects.prepareDocuments(java.util.List.of(a, blocked))) {
            assertEquals(1, prepared.fileCount);
            assertEquals(1, prepared.skippedCount);
            assertFalse(projects.list().contains("copies"));
            projects.publish(prepared, projects.prepareTarget("copies"), false);
        }
        assertArrayEquals(binary, Files.readAllBytes(workspace.resolve("copies/имя.bin").toPath()));
        assertThrows(IOException.class, () -> projects.prepareDocuments(java.util.List.of(a, a)));
        var denied = new ProjectImporter.Document("later", () -> { throw new IOException("revoked"); });
        assertThrows(IOException.class, () -> projects.prepareDocuments(java.util.List.of(a, denied)));
        var traversal = new ProjectImporter.Document("../no", () -> { throw new AssertionError("bad path opened"); });
        assertThrows(IOException.class, () -> projects.prepareDocuments(java.util.List.of(traversal)));
        try (var temporary = Files.list(cache.toPath().resolve("project-imports"))) {
            assertEquals(0, temporary.count());
        }
    }
}
