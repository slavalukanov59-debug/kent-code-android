package ai.kent.code;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.Assume;

import static org.junit.Assert.*;

/** Starts the production helper in a temporary home. Only Android package/service discovery is substituted. */
final class PythonTestBridge implements AutoCloseable {
    private final Process helper;
    final LocalTermuxBridge client;

    PythonTestBridge(File home) throws Exception {
        Assume.assumeTrue(System.getProperty("os.name").equals("Linux"));
        File root = new File(System.getProperty("user.dir"));
        if (!new File(root, "tools/kent_bridge_server.py").isFile()) root = root.getParentFile();
        assertTrue(new File(root, "tools/kent_bridge_server.py").isFile());
        String launcher = "import os,shutil,sys\nfrom pathlib import Path\n"
                + "from tools.kent_bridge_server import Server\n"
                + "if os.geteuid()==0:\n print('root',flush=True); sys.exit(0)\n"
                + "with Server(Path(sys.argv[1]),shutil.which('bash'),port=0) as s:\n"
                + " print(s.server_address[1],flush=True); s.serve_forever()";
        helper = new ProcessBuilder("python3","-u","-B","-c",launcher,home.getPath())
                .directory(root).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        boolean ready = false;
        try (BufferedReader out = new BufferedReader(new InputStreamReader(helper.getInputStream(),StandardCharsets.UTF_8))) {
            String port = out.readLine();
            Assume.assumeFalse("Project code execution as root is disabled by the helper","root".equals(port));
            assertNotNull("Python helper did not start",port);
            String key = new String(Files.readAllBytes(new File(home,".kent-bridge/token").toPath()),StandardCharsets.US_ASCII).trim();
            client = new LocalTermuxBridge(new InetSocketAddress("127.0.0.1",Integer.parseInt(port)),()->key);
            assertEquals(LocalTermuxBridge.Health.Status.READY,client.probe(()->false).status);
            ready = true;
        } finally {
            if (!ready) close();
        }
    }

    HeadlessTermux headless() {
        return new HeadlessTermux(new HeadlessTermux.Platform() {
            @Override public HeadlessTermux.Capabilities capabilities() {
                return new HeadlessTermux.Capabilities(true,false,false,false,true);
            }
            @Override public LocalTermuxBridge.Health probe(BooleanSupplier cancelled) { return client.probe(cancelled); }
            @Override public TermuxBridge.BackgroundStart start(BooleanSupplier cancelled) { throw new AssertionError("Unexpected RUN_COMMAND"); }
            @Override public boolean autoStartEnabled() { return false; }
            @Override public void setAutoStartEnabled(boolean enabled) { throw new AssertionError(); }
        });
    }

    @Override public void close() throws InterruptedException {
        helper.destroy();
        if (!helper.waitFor(5,TimeUnit.SECONDS)) {helper.destroyForcibly();helper.waitFor(5,TimeUnit.SECONDS);}
    }
}
