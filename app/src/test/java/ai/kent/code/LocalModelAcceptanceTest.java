package ai.kent.code;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** Opt-in with KENT_LIVE_MODEL and KENT_LIVE_PORT. Only a loopback server and a disposable project are used. */
public class LocalModelAcceptanceTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void actualModelReadsAndEditsPythonThenUnchangedFixturePasses() throws Exception {
        String model = System.getenv("KENT_LIVE_MODEL");
        Assume.assumeTrue("A local inference server was not requested", model != null && !model.isEmpty());
        int port = Integer.parseInt(System.getenv("KENT_LIVE_PORT"));
        ConnectionProfile profile = ConnectionProfile.create("Local QA", "custom", "chat", "http://127.0.0.1:" + port + "/v1");
        SecureKeyStore settings = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        settings.configure(profile, model, "", 10, 12, 768, "", true);
        settings.setReadTimeoutSeconds(profile.id, 420);
        ModelCatalog.Result catalog = new ModelCatalog(settings).fetch(profile, "", () -> false);
        assertNotNull("Model missing from live catalog", catalog.find(model));
        catalog.save(settings, profile.id);
        String verification = new ModelProbe(settings).test(profile, model, () -> false);
        System.out.println(verification);
        assertTrue(verification, settings.toolsVerified(profile.id, model));
        assertTrue(verification, settings.streamEnabled(profile.id, model));
        File project = temp.newFolder("fixture");
        SafeWorkspace files = new SafeWorkspace(project);
        files.write("counter.py", "def count(items):\n    return len(items) + 1\n");
        String test = "from counter import count\nassert count([]) == 0\nassert count([3, 5]) == 2\n";
        files.write("check.py", test);
        assertEquals(1, check(project));
        String goal = "Fix count(items) in counter.py. count([]) must return 0 and count([3,5]) must return 2. "
                + "First call read_file for counter.py and wait for its contents. In your next request use edit_file, "
                + "copying the exact current return expression into old_text. Keep check.py unchanged. "
                + "Re-read counter.py after the write to verify the result. Give a brief final answer.";
        File durable = temp.newFile("mission.json");
        durable.delete();
        MissionStore store = new MissionStore(new MissionStore.Persistence() {
            @Override public byte[] read() throws java.io.IOException {
                return durable.exists() ? Files.readAllBytes(durable.toPath()) : null;
            }
            @Override public void write(byte[] data) throws java.io.IOException { Files.write(durable.toPath(), data); }
        });
        MissionStore.Mission task = store.begin(goal, profile.id, model, "", false, "");
        AtomicInteger streamed = new AtomicInteger();
        KentAgent.Events ui = new KentAgent.Events() {
            @Override public SecureKeyStore settings() { return settings; }
            @Override public boolean streamEnabled(String id, String modelId) { return settings.streamEnabled(id, modelId); }
            @Override public boolean allowTools() { return settings.toolsVerified(profile.id, model); }
            @Override public void streamText(String text) { if (!text.isEmpty()) streamed.incrementAndGet(); }
            @Override public void log(String title, String detail) { System.out.println(title + " · " + detail); }
            @Override public boolean approve(String title, String detail) { return false; }
            @Override public boolean cancelled() { return false; }
            @Override public String stopStatus() { return MissionStore.PAUSED; }
            @Override public int maxCalls(String id) { return 10; }
            @Override public void usage(TokenMeter.Snapshot snapshot) { }
            @Override public void missionChanged() { }
        };
        TokenMeter meter = new TokenMeter(ProviderAccountingTest.inMemoryPreferences());
        new KentAgent(files, meter, store, ui).task(task, goal, true, "");
        MissionStore.Mission saved = store.find(task.id);
        System.out.println("state=" + saved.status + " calls=" + saved.calls + " tools=" + saved.tools
                + " streamUpdates=" + streamed.get() + " changed=" + saved.changedFiles);
        assertTrue(saved.error, MissionStore.DONE.equals(saved.status) || MissionStore.REVIEW.equals(saved.status));
        assertTrue(saved.events.stream().anyMatch(e -> e.name.equals("read_file")));
        assertTrue(saved.changedFiles.contains("counter.py"));
        assertEquals(test, files.read("check.py"));
        // Only execute the small, known fixture after checking the exact Python statements.
        assertEquals("def count(items):\n    return len(items)", files.read("counter.py").trim());
        assertEquals(0, check(project));
    }

    private static int check(File directory) throws Exception {
        Process python = new ProcessBuilder("python3", "-E", "-s", "-S", "-B", "check.py")
                .directory(directory).redirectErrorStream(true).start();
        try {
            assertTrue(python.waitFor(10, TimeUnit.SECONDS));
            System.out.print(new String(python.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            return python.exitValue();
        } finally { python.destroyForcibly(); }
    }
}
