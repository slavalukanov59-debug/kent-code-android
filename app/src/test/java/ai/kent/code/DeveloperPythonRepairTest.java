package ai.kent.code;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** Deterministic model transcript, real agent, project writes, signed bridge and Python unittest subprocesses. */
public class DeveloperPythonRepairTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final String ORIGINAL = "def count(items):\n    return len(items) + 1\n";
    private static final String TEST = "import unittest\nfrom counter import count\n\n"
            + "class CountTest(unittest.TestCase):\n    def test_empty(self):\n        self.assertEqual(count([]), 0)\n";

    @Test(timeout = 60_000) public void repairsAfterObservedFailureAndChecksTheUpdatedSnapshot() throws Exception {
        SafeWorkspace root = new SafeWorkspace(temporary.newFolder());
        ProjectService projects = new ProjectService(root,temporary.newFolder());
        String project = projects.create("counter");
        SafeWorkspace files = projects.projectWorkspace(project);
        files.write("counter.py",ORIGINAL);
        files.write("test_counter.py",TEST);
        MissionStore store = new MissionStore(new MissionStore.Persistence() {
            byte[] data;
            public byte[] read() { return data; }
            public void write(byte[] bytes) { data = bytes; }
        });
        MissionStore.Mission run = store.begin("Исправить подсчёт элементов и проверить существующий тест",
                "ai_flex","fixture-model","",true,project);
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        keys.bridgeEnabled(true);
        AtomicInteger confirmedChecks = new AtomicInteger();
        KentAgent.Events events = new KentAgent.Events() {
            public boolean approve(String title,String details) { return true; }
            public boolean approveProjectCheck(String name,String fingerprint,String title,String detail) {
                assertEquals(project,name); assertFalse(fingerprint.isEmpty()); confirmedChecks.incrementAndGet();return true;
            }
            public void log(String title,String message) { }
            public boolean cancelled() {return false;}
            public String stopStatus() {return MissionStore.PAUSED;}
            public void usage(TokenMeter.Snapshot snapshot) { }
            public void missionChanged() { }
        };
        DiagnosticsStore diagnostics = new DiagnosticsStore(temporary.newFolder());
        try (PythonTestBridge helper = new PythonTestBridge(temporary.newFolder())) {
            TerminalTools terminal = new TerminalTools(keys,null,helper.client,helper.headless(),diagnostics,temporary.newFolder());
            ToolDispatcher tools = new ToolDispatcher(projects,terminal,store,events,run.id,
                    () -> {throw new AssertionError("Unexpected GitHub request");},temporary.newFolder(),keys::exportSecrets);
            AtomicInteger step = new AtomicInteger();
            AtomicReference<String> sha = new AtomicReference<>();
            KentAgent.Responses script = (mission,key,context) -> {
                int n = step.getAndIncrement();
                switch (n) {
                    case 0: return call(n,"project_tree",new JSONObject());
                    case 1:
                        assertTrue(latest(context).contains("counter.py"));
                        return call(n,"project_read",new JSONObject().put("path","counter.py"));
                    case 2:
                        JSONObject source = new JSONObject(latest(context));
                        assertEquals(ORIGINAL,source.getString("text")); sha.set(source.getString("sha256"));
                        return call(n,"project_read",new JSONObject().put("path","test_counter.py"));
                    case 3:
                        assertEquals(TEST,new JSONObject(latest(context)).getString("text"));
                        return call(n,"mission_plan",new JSONObject().put("analysis","Проверить лишнее слагаемое")
                                .put("plan","Запустить тест, исправить исходник, повторить тест").put("deliverable","project"));
                    case 4: return call(n,"terminal_run",tests());
                    case 5: {
                        JSONObject failed = new JSONObject(latest(context));
                        assertEquals("EXITED",failed.getString("status"));assertEquals(1,failed.getInt("exit_code"));
                        assertTrue(failed.getString("stderr").contains("1 != 0"));
                        return response("stop",new JSONObject().put("content","Проверка завершилась ошибкой."));
                    }
                    case 6: {
                        JSONObject followUp = context.getJSONObject(context.length()-1);
                        assertEquals("user",followUp.getString("role"));
                        assertTrue(followUp.getString("content").contains("ненулевым кодом"));
                        return call(n,"project_edit",new JSONObject().put("path","counter.py")
                                .put("expected_sha256",sha.get()).put("old_text","len(items) + 1")
                                .put("new_text","len(items)").put("reason","Исправить подтверждённое смещение результата"));
                    }
                    case 7: return call(n,"terminal_run",tests());
                    case 8: {
                        JSONObject passed = new JSONObject(latest(context));
                        assertEquals("EXITED",passed.getString("status"));assertEquals(0,passed.getInt("exit_code"));
                        assertTrue(passed.getString("stderr").contains("OK"));
                        return response("stop",new JSONObject().put("content","Исходник исправлен. Повторный запуск unittest успешен."));
                    }
                    default: throw new AssertionError("Unexpected provider call " + n);
                }
            };
            new KentAgent(root,new TokenMeter(keys.prefs),store,events,script,tools).task(run,run.goal,false,"fixture-key");
            MissionStore.Mission saved = store.find(run.id);
            assertEquals(saved.result,MissionStore.DONE,saved.status);assertEquals(9,step.get());
            assertEquals(2,confirmedChecks.get());assertEquals(TEST,files.read("test_counter.py"));
            assertEquals(ORIGINAL.replace("len(items) + 1","len(items)"),files.read("counter.py"));
            assertEquals(1,saved.changedFiles.size());assertTrue(saved.changedFiles.get(0).endsWith("counter.py"));
            assertTrue(saved.events.stream().anyMatch(event -> event.name.equals("project_edit")
                    && event.patch.contains("-    return len(items) + 1") && event.patch.contains("+    return len(items)")));
            List<DiagnosticsStore.Record> records = diagnostics.records();
            assertEquals(2,records.size());
            for (DiagnosticsStore.Record record:records) {
                assertEquals(run.id,record.missionId);assertEquals("EXITED",record.status);
                assertTrue(record.command.contains("unittest"));assertTrue(record.snapshotSha.matches("[a-f0-9]{64}"));
            }
            assertNotEquals(records.get(0).snapshotSha,records.get(1).snapshotSha);
        }
    }

    private static JSONObject tests() throws Exception {return new JSONObject().put("source","project").put("check","tests")
            .put("program","python3").put("timeout_seconds",10);}
    private static String latest(JSONArray context) throws Exception {
        for(int i=context.length()-1;i>=0;i--) {
            JSONObject m=context.getJSONObject(i);
            if ("tool".equals(m.optString("role"))) return m.getString("content");
        }
        throw new AssertionError("The provider received no tool result");
    }
    private static JSONObject call(int n,String name,JSONObject args) throws Exception {
        JSONObject fn=new JSONObject().put("name",name).put("arguments",args.toString());
        JSONObject call=new JSONObject().put("type","function").put("id","call-"+n).put("function",fn);
        return response("tool_calls",new JSONObject().put("tool_calls",new JSONArray().put(call)));
    }
    private static JSONObject response(String reason,JSONObject message) throws Exception {
        return new JSONObject().put("choices",new JSONArray().put(new JSONObject().put("finish_reason",reason).put("message",message)));
    }
}
