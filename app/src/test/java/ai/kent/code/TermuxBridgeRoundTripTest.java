package ai.kent.code;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Collections;
import java.util.UUID;
import static org.junit.Assert.*;

/** Actual Android-side protocol client, signed Python helper and Python unittest process on Linux. */
public class TermuxBridgeRoundTripTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test(timeout = 30_000) public void submitsSnapshotAndRecoversSignedDiff() throws Exception {
        try (PythonTestBridge helper = new PythonTestBridge(temporary.newFolder())) {
            LocalTermuxBridge client = helper.client;
            assertEquals(2, client.inspect(new JSONObject().put("mode","capabilities"), () -> false).getInt("protocolVersion"));
            SafeWorkspace project = new SafeWorkspace(temporary.newFolder());
            project.write("test_emit.py", "import unittest\nfrom pathlib import Path\n"
                    + "class Emit(unittest.TestCase):\n def test_report(self):\n"
                    + "  Path('result.txt').write_text('after\\n')\n");
            project.write("result.txt", "before\n");
            try (WorkspaceZipExporter.Archive zip = new WorkspaceZipExporter(project).stage("", temporary.newFolder())) {
                String id = UUID.randomUUID().toString();
                TerminalCommand tests = new TerminalCommand("python3", "tests", Collections.emptyList());
                CommandResult status = client.runAllowed(tests, ".", 10, zip, id, new JSONArray().put("result.txt"), () -> false);
                assertTrue(status.display(), status.succeeded());
                assertEquals("before\n", project.read("result.txt"));
                JSONObject receipt = client.inspect(new JSONObject().put("mode", "job").put("action", "status")
                        .put("executionId", id), () -> false);
                assertEquals(0, receipt.getInt("exitCode"));
                assertEquals(zip.sha256, receipt.getString("archiveSha256"));
                JSONObject diff = client.inspect(new JSONObject().put("mode","outputs").put("executionId", id)
                        .put("path","result.txt").put("view","diff").put("offset",0), () -> false);
                assertTrue(diff.getString("text").contains("+after"));
            }
        }
    }
}
