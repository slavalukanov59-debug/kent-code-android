package ai.kent.code;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class KentAgentTest {
    private static final String KEY = "opaque-key-for-agent-test";
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void executesAPlanAndRecordsAReviewedWrite() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        MissionStore missions = newStore();
        MissionStore.Mission mission = missions.begin("Подготовить документ", "openrouter", "model");
        ArrayDeque<JSONObject> responses = new ArrayDeque<>();
        responses.add(calls(tool("checkpoint", "mission_checkpoint", new JSONObject()
                .put("stage", "Документация").put("summary", "Прочитано задание").put("next", "Создать файл")
                .put("completed", 0).put("total", 1))));
        responses.add(calls(tool("write", "write_file", new JSONObject()
                .put("path", "README.md").put("content", "Результат\n"))));
        responses.add(response("stop", new JSONObject().put("content", "README.md сохранён")));
        TestEvents events = new TestEvents(true);
        new KentAgent(workspace, tokenMeter(), missions, events, (active, key, context) -> {
            assertEquals(mission.id, active.id);
            assertEquals(KEY, key);
            if (responses.size() == 1) {
                assertTrue(context.toString().contains("\"tool_call_id\":\"write\""));
                assertEquals("Результат\n", workspace.currentText("README.md"));
            }
            return responses.removeFirst();
        }).task(mission, mission.goal, false, KEY);

        assertEquals(1, events.approvals);
        assertTrue(events.preview.contains("+Результат"));
        MissionStore.Mission saved = missions.find(mission.id);
        assertEquals(MissionStore.REVIEW, saved.status);
        assertEquals("Документация", saved.stage);
        assertEquals(3, saved.calls);
        assertEquals("README.md сохранён", saved.result);
        assertTrue(saved.changedFiles.contains("README.md"));
        assertTrue(saved.canMarkVerified());
        missions.markVerified(mission.id);
        assertEquals(MissionStore.DONE, missions.find(mission.id).status);
    }

    @Test public void deletionAlwaysRequiresConsentAndShellIsUnavailable() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        workspace.write("main.txt", "present");
        MissionStore missions = newStore();
        MissionStore.Mission mission = missions.begin("Сохранить проект", "ai_flex", "model");
        ArrayDeque<JSONObject> responses = new ArrayDeque<>();
        responses.add(calls(tool("delete", "delete_file", new JSONObject().put("path", "main.txt")),
                tool("shell", "run_command", new JSONObject().put("command", "echo ignored"))));
        responses.add(response("stop", new JSONObject().put("content", "Действия проверены")));
        TestEvents events = new TestEvents(false);
        new KentAgent(workspace, tokenMeter(), missions, events,
                (active, key, context) -> responses.removeFirst()).task(mission, mission.goal, true, KEY);
        assertEquals(1, events.approvals);
        assertEquals("present", workspace.read("main.txt"));
        MissionStore.Mission saved = missions.find(mission.id);
        assertEquals(MissionStore.REVIEW, saved.status);
        assertTrue(saved.events.stream().anyMatch(event ->
                "delete_file".equals(event.name) && MissionStore.DENIED.equals(event.outcome)));
        assertTrue(saved.events.stream().anyMatch(event ->
                "run_command".equals(event.name) && MissionStore.FAILED.equals(event.outcome)));
    }

    @Test public void incompleteProviderResponseCannotTriggerAnOperation() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        MissionStore missions = newStore();
        MissionStore.Mission mission = missions.begin("Изменить проект", "ai_flex", "model");
        JSONObject truncated = response("length", new JSONObject().put("tool_calls", new JSONArray()
                .put(tool("write", "write_file", new JSONObject().put("path", "file.txt").put("content", "new")))));
        TestEvents events = new TestEvents(true);
        new KentAgent(workspace, tokenMeter(), missions, events, (active, key, context) -> truncated)
                .task(mission, mission.goal, true, KEY);

        assertEquals(0, events.approvals);
        assertNull(workspace.currentText("file.txt"));
        assertEquals(MissionStore.REVIEW, missions.find(mission.id).status);
    }

    @Test public void developerModeDoesNotReportUndeliveredProjectAsComplete() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        workspace.write("private-workspace.txt", "Данные прежней рабочей области");
        MissionStore missions = newStore();
        MissionStore.Mission mission = missions.begin("Создать проект", "ai_flex", "model", "", true, "");
        ArrayDeque<JSONObject> responses = new ArrayDeque<>();
        responses.add(calls(tool("plan", "mission_plan", new JSONObject().put("analysis", "Новая задача")
                .put("plan", "Записать файл main.cpp").put("deliverable", "project"))));
        responses.add(calls(tool("legacy", "write_file", new JSONObject().put("path", "main.cpp")
                .put("content", "int main() {}"))));
        responses.add(response("stop", new JSONObject().put("content", "Проект полностью создан")));
        TestEvents events = new TestEvents(true);
        new KentAgent(workspace, tokenMeter(), missions, events, (active, key, context) -> {
            assertFalse(context.toString().contains("private-workspace.txt"));
            return responses.removeFirst();
        }).task(mission, mission.goal, true, KEY);

        MissionStore.Mission saved = missions.find(mission.id);
        assertEquals(0, events.approvals);
        assertNull(workspace.currentText("main.cpp"));
        assertEquals(MissionStore.REVIEW, saved.status);
        assertEquals(MissionStore.SUCCEEDED, saved.phaseStatus.get(MissionStore.PLAN));
        assertEquals(MissionStore.FAILED, saved.phaseStatus.get(MissionStore.RESULT));
        assertFalse(saved.canMarkVerified());
        assertTrue(saved.result.contains("Подтверждённых изменений файлов проекта: 0"));
        assertFalse(events.logs.stream().anyMatch(log -> log.contains("Проект полностью создан")));
    }

    @Test public void clarificationReceivedDuringInferencePreventsStaleWrite() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        MissionStore store = newStore();
        MissionStore.Mission mission = store.begin("Исправить", "ai_flex", "m");
        int[] requests = {0};
        KentAgent agent = new KentAgent(workspace, tokenMeter(), store, new TestEvents(true), (task, key, messages) -> {
            if (++requests[0] == 1) {
                store.clarify(task.id, "Только объяснить");
                return calls(tool("stale", "write_file", new JSONObject().put("path", "danger.txt").put("content", "old")));
            }
            assertTrue(messages.toString().contains("Только объяснить"));
            return response("stop", new JSONObject().put("content", "Объяснение."));
        });
        agent.task(mission, mission.goal, true, KEY);
        assertEquals(2, requests[0]);
        assertNull(workspace.currentText("danger.txt"));
        assertEquals(0, store.find(mission.id).tools);
        assertEquals(MissionStore.DONE, store.find(mission.id).status);
    }

    @Test public void duplicateMutationIdDoesNotOverwriteInterveningEdit() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        MissionStore store = newStore();
        MissionStore.Mission mission = store.begin("Исправить", "ai_flex", "m");
        int[] requests = {0};
        JSONObject mutation = calls(tool("same", "write_file", new JSONObject().put("path", "file.txt").put("content", "agent")));
        KentAgent agent = new KentAgent(workspace, tokenMeter(), store, new TestEvents(true), (task, key, messages) -> {
            switch (++requests[0]) {
                case 1: return mutation;
                case 2:
                    workspace.write("file.txt", "human");
                    return mutation;
                default: return response("stop", new JSONObject().put("content", "Проверьте журнал."));
            }
        });
        agent.task(mission, mission.goal, true, KEY);
        assertEquals("human", workspace.currentText("file.txt"));
        assertEquals(1, store.find(mission.id).tools);
        assertEquals(MissionStore.REVIEW, store.find(mission.id).status);
    }

    @Test public void deniedToolInBatchPreventsEitherSideEffect() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        MissionStore store = newStore();
        MissionStore.Mission mission = store.begin("Проверить", "ai_flex", "m");
        TestEvents events = new TestEvents(true) {
            @Override public boolean permits(String name, JSONObject args) {
                return WorkPolicy.allows(WorkPolicy.EXPLAIN, name, args);
            }
        };
        KentAgent agent = new KentAgent(workspace, tokenMeter(), store, events, (task, key, messages) ->
                calls(tool("read","list_files",new JSONObject()), tool("write","write_file",
                        new JSONObject().put("path","file.txt").put("content","x"))));
        agent.task(mission, mission.goal, true, KEY);
        assertEquals(0, store.find(mission.id).tools);
        assertNull(workspace.currentText("file.txt"));
        assertFalse(WorkPolicy.allows(WorkPolicy.PROJECT, "github_commit_changes", null));
        assertFalse(WorkPolicy.allows(WorkPolicy.PROJECT, "terminal_run", new JSONObject().put("source","termux")));
        assertTrue(WorkPolicy.allows(WorkPolicy.PROJECT, "terminal_run", new JSONObject().put("source","project")));
    }

    @Test public void failedEditAndFalseCheckpointProduceOneRepairTurnThenReview() throws Exception {
        SafeWorkspace workspace = new SafeWorkspace(temporary.newFolder());
        workspace.write("sum.txt", "value=1");
        MissionStore store = newStore();
        MissionStore.Mission task = store.begin("Исправь сумму", "ai_flex", "m");
        int[] turns = {0};
        String claim = "Сумма исправлена и готова.";
        TestEvents events = new TestEvents(true);
        new KentAgent(workspace, tokenMeter(), store, events, (active, key, messages) -> {
            switch (++turns[0]) {
                case 1: return calls(tool("list", "list_files", new JSONObject()),
                        tool("read", "read_file", new JSONObject().put("path", "sum.txt")));
                case 2: return calls(tool("miss", "edit_file", new JSONObject().put("path","sum.txt")
                        .put("old_text","value=0").put("new_text","value=2")),
                        tool("claimed","mission_checkpoint",new JSONObject().put("stage","Готово").put("summary",claim)
                                .put("next","").put("completed",1).put("total",1)));
                case 3: return response("stop", new JSONObject().put("content", claim));
                case 4:
                    assertTrue(messages.toString().contains("Не подтверждены правки"));
                    return response("stop", new JSONObject().put("content", claim));
                default: throw new AssertionError("Неограниченный retry");
            }
        }).task(task, task.goal, true, KEY);
        MissionStore.Mission saved = store.find(task.id);
        assertEquals(4, turns[0]);
        assertEquals("value=1",workspace.currentText("sum.txt"));
        assertTrue(saved.changedFiles.isEmpty());
        assertEquals(MissionStore.REVIEW,saved.status);
        assertTrue(saved.result.contains("sum.txt"));
        assertFalse(saved.result.contains(claim));
        assertFalse(events.logs.contains(claim));
    }

    @Test public void successfulRepairOfSamePathClearsOnlyItsObservedFailure() throws Exception {
        SafeWorkspace ws = new SafeWorkspace(temporary.newFolder());
        ws.write("sum.txt","old");
        MissionStore store = newStore();
        MissionStore.Mission task = store.begin("Исправь", "ai_flex", "m");
        int[] turns = {0};
        new KentAgent(ws, tokenMeter(), store, new TestEvents(true), (m, k, ctx) -> {
            switch (++turns[0]) {
                case 1: return calls(tool("bad", "edit_file", new JSONObject().put("path","sum.txt")
                        .put("old_text","missing").put("new_text","new")));
                case 2: return response("stop", new JSONObject().put("content","Готово"));
                case 3: return calls(tool("fixed","edit_file",new JSONObject().put("path","sum.txt")
                        .put("old_text","old").put("new_text","new")));
                default: return response("stop",new JSONObject().put("content","Содержимое обновлено"));
            }
        }).task(task,task.goal,true,KEY);
        MissionStore.Mission saved = store.find(task.id);
        assertEquals("new",ws.currentText("sum.txt"));
        assertEquals(1,saved.correctedWriteFailures);
        assertTrue(saved.changedFiles.contains("sum.txt"));
        assertEquals("Содержимое обновлено",saved.result);
    }

    @Test public void unscopedExplanationDoesNotReadOrReplayWorkspaceContext() throws Exception {
        assertFalse(WorkPolicy.hasWorkspaceContext(WorkPolicy.EXPLAIN, "", ""));
        assertTrue(WorkPolicy.hasWorkspaceContext(WorkPolicy.EXPLAIN, "chosen-project", ""));
        assertTrue(WorkPolicy.hasWorkspaceContext(WorkPolicy.EXPLAIN, "", "chosen-lab"));
        assertTrue(WorkPolicy.hasWorkspaceContext(WorkPolicy.LEGACY, "", ""));

        MissionStore store = newStore();
        MissionStore.Mission task = store.begin("Объясни JSON", "ai_flex", "m");
        store.bindMode(WorkPolicy.EXPLAIN);
        store.checkpointProtocol(List.of(new JSONArray().put(new JSONObject().put("role", "user").put("content", "OLD_PRIVATE_READ"))));
        TestEvents textOnly = new TestEvents(false) {
            @Override public boolean hasWorkspaceContext() { return false; }
            @Override public boolean allowTools() { return false; }
            @Override public String projectNotes() { throw new AssertionError("unscoped notes"); }
        };
        // No filesystem handle is available, even if a future regression accidentally tries to list the tree.
        new KentAgent(null, tokenMeter(), store, textOnly, (m, k, ctx) -> {
            assertFalse(ctx.toString().contains("PRIVATE"));
            assertTrue(ctx.toString().contains(task.goal));
            return response("stop", new JSONObject().put("content", "JSON — формат данных."));
        }).task(task, "PRIVATE_OLD_RESUME_SUMMARY", false, KEY);
        MissionStore.Mission saved = store.find(task.id);
        assertEquals(MissionStore.ANSWERED, saved.status);
        assertTrue(saved.structure.isEmpty());
        assertEquals(0, saved.tools);
    }

    private static JSONObject tool(String id, String name, JSONObject arguments) throws Exception {
        return new JSONObject().put("id", id).put("type", "function").put("function",
                new JSONObject().put("name", name).put("arguments", arguments.toString()));
    }

    private static JSONObject calls(JSONObject... tools) throws Exception {
        JSONArray items = new JSONArray();
        for (JSONObject tool : tools) items.put(tool);
        return response("tool_calls", new JSONObject().put("tool_calls", items));
    }

    private static JSONObject response(String reason, JSONObject message) throws Exception {
        return new JSONObject().put("model", "model").put("choices", new JSONArray().put(
                new JSONObject().put("finish_reason", reason).put("message", message)))
                .put("usage", new JSONObject().put("prompt_tokens", 30).put("completion_tokens", 6));
    }

    private static MissionStore newStore() {
        return new MissionStore(new MissionStore.Persistence() {
            private byte[] bytes;

            @Override public byte[] read() { return bytes; }
            @Override public void write(byte[] data) { bytes = data; }
        });
    }

    private static TokenMeter tokenMeter() {
        return new TokenMeter(ProviderAccountingTest.inMemoryPreferences());
    }

    private static class TestEvents implements KentAgent.Events {
        final boolean decision;
        int approvals;
        String preview;
        final List<String> logs = new ArrayList<>();

        TestEvents(boolean decision) { this.decision = decision; }

        @Override public void log(String title, String message) { logs.add(message); }
        @Override public boolean approve(String title, String detail) {
            approvals++;
            preview = detail;
            return decision;
        }
        @Override public boolean cancelled() { return false; }
        @Override public String stopStatus() { return MissionStore.PAUSED; }
        @Override public void usage(TokenMeter.Snapshot snapshot) { }
        @Override public void missionChanged() { }
    }
}
