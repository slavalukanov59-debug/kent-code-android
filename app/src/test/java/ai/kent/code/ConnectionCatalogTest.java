package ai.kent.code;

import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ConnectionCatalogTest {
    @Test public void probeRequiresItsCompleteNonceAfterEcho() throws Exception {
        String nonce = "KENT-842de256-56c4-48b0-871a-570e790bfcd3";
        JSONObject answer = new JSONObject();
        assertTrue(ModelProbe.confirmsEcho(answer.put("content","The code is `" + nonce + "`."),nonce));
        for (String invalid : new String[] {"other","prefix" + nonce, nonce + "_suffix", "KENT-dead",
                nonce + " or KENT-00000000-0000-0000-0000-000000000000"})
            assertFalse(invalid, ModelProbe.confirmsEcho(answer.put("content",invalid),nonce));
        assertFalse(ModelProbe.confirmsEcho(answer.put("content",nonce).put("tool_calls",new JSONArray().put(new JSONObject())),nonce));
    }

    @Test public void keepsLegacyCredentialSlotAndModelWithoutRewritingSecrets() {
        SharedPreferences prefs = ProviderAccountingTest.inMemoryPreferences();
        prefs.edit().putString("ai_provider","ai_flex").putString("api_key","old:ciphertext").putString("model","paid/exact").commit();
        SecureKeyStore keys = new SecureKeyStore(prefs);
        assertEquals("ai_flex",keys.provider());
        assertEquals("paid/exact",keys.model());
        assertEquals("https://ai-flex.online/v1",keys.profile(keys.provider()).baseUrl);
        assertEquals("old:ciphertext",prefs.getString("api_key",null));
    }

    @Test public void preservesImplicitLegacyOpenRouterAndFreshInstallDefaults() {
        SharedPreferences prefs = ProviderAccountingTest.inMemoryPreferences();
        SecureKeyStore keys = new SecureKeyStore(prefs);
        assertEquals("ai_flex",keys.provider());
        prefs.edit().putString("openrouter_model","saved/model").commit();
        assertEquals("openrouter",keys.provider()); assertEquals("saved/model",keys.model());
        prefs.edit().remove("openrouter_model").putString("openrouter_key","old:ciphertext").commit();
        assertEquals("openrouter",keys.provider());
        prefs.edit().putString("api_key","old:primary").commit();
        assertEquals("ai_flex",keys.provider());
        prefs.edit().putString("ai_provider","openrouter").commit();
        assertEquals("openrouter",keys.provider());
    }

    @Test public void scopeAndHeaderValidation() throws Exception {
        assertEquals("https://host.example/gateway/v1",ConnectionProfile.normalize("https://host.example/gateway/v1/","chat","custom"));
        assertEquals("https://host.example/v1",ConnectionProfile.normalize("https://host.example","chat","custom"));
        for(String url : new String[]{"https://host.example/v1/../secret","https://u@host.example","https://host.example/?key=s",
                "http://192.168.1.2:8080/v1","http://127.0.0.1.evil.example/v1","ftp://127.0.0.1"}) {
            assertThrows(IllegalArgumentException.class, () -> ConnectionProfile.normalize(url,"chat","custom"));
        }
        assertEquals("safe",SecureKeyStore.parseHeaders("X-Tenant: safe\nOpenAI-Project: my-project").getString("x-tenant"));
        for(String input : new String[]{"Host: other","X-Forwarded-Host: evil","Authorization: Bearer b","x-a: a\r\nAuthorization: h","x-a: 1\nx-a: 2"})
            assertThrows(IllegalArgumentException.class, () -> SecureKeyStore.parseHeaders(input));
    }

    @Test public void storesBoundedMetadataWithoutGuessingCapabilities() throws Exception {
        JSONObject row = ModelCatalog.parse(ConnectionProfile.builtin("openrouter"), new JSONObject(
                "{\"id\":\"org/model\",\"name\":\"Example\",\"context_length\":5000,\"supported_parameters\":[\"tools\"],"
                + "\"pricing\":{\"prompt\":\"0.000002\",\"completion\":\"0.000008\"},\"architecture\":{\"input_modalities\":[\"text\",\"image\"]}}"));
        ModelCatalog.Entry e = new ModelCatalog.Entry(row);
        assertTrue(e.caps.getBoolean("tools")); assertFalse(e.caps.optBoolean("reasoning"));
        assertEquals("combined",e.semantics); assertEquals(5000, e.context); assertEquals(-1,e.input);
        ModelCatalog.Entry openai = new ModelCatalog.Entry(ModelCatalog.parse(ConnectionProfile.builtin("openai"),new JSONObject("{\"id\":\"powerful-tool-model\"}")));
        assertFalse(openai.caps.has("tools")); assertEquals(-1,openai.context); assertNull(openai.inputPrice);
        ModelCatalog.Entry local = new ModelCatalog.Entry(ModelCatalog.lmEntry(new JSONObject(
                "{\"key\":\"local\",\"type\":\"llm\",\"max_context_length\":32768,\"loaded_instances\":[{\"config\":{\"context_length\":4096}}]}")));
        assertEquals(32768,local.context);assertEquals(4096,local.runtimeContext);
    }

    @Test public void pagesDeduplicatesAndStopsRepeatedCursor() throws Exception {
        try (Fixture f = new Fixture(
                ok("{\"models\":[{\"name\":\"models/test\"}],\"nextPageToken\":\"abc+/=\"}"),
                ok("{\"models\":[{\"name\":\"models/test\"},{\"name\":\"models/new\"}],\"nextPageToken\":\"abc+/=\"}"))) {
            ModelCatalog.Result r = new ModelCatalog().fetch(ConnectionProfile.create("My account","custom","gemini", f.url()),"test-key",()->false);
            assertTrue(r.partial); assertEquals(2,r.entries.size()); f.check();
            assertTrue(f.requests.get(0).toLowerCase().contains("x-goog-api-key: test-key"));
            assertTrue(f.requests.get(1).contains("pageToken=abc%2B%2F%3D"));
        }
    }

    @Test public void selectedOllamaModelSeparatesArchitecturalAndAllocatedContext() throws Exception {
        try (Fixture f = new Fixture(ok("{\"model_info\":{\"general.architecture\":\"q\",\"q.context_length\":65536},"
                + "\"capabilities\":[\"tools\",\"vision\"]}"),ok("{\"models\":[{\"name\":\"mine\",\"context_length\":2048}]}"))) {
            ConnectionProfile profile = ConnectionProfile.create("local", "ollama","ollama",f.url());
            ModelCatalog.Result cached = new ModelCatalog.Result(new JSONArray("[{\"id\":\"mine\"}]"),false,5);
            ModelCatalog.Result result = new ModelCatalog().modelDetails(profile,"mine","",cached,()->false);
            ModelCatalog.Entry model = result.find("mine");
            assertEquals(65536,model.context); assertEquals(2048,model.runtimeContext);
            assertTrue(model.caps.getBoolean("tools")); assertEquals(5,result.updatedAt);
            f.check(); assertTrue(f.requests.get(0).startsWith("POST /prefix/v1/api/show "));
        }
    }

    @Test public void malformedLaterPagePreservesPartialValidResult() throws Exception {
        try(Fixture f = new Fixture(ok("{\"models\":[{\"name\":\"models/first\"}],\"nextPageToken\":\"next\"}"),ok("{}"))) {
            ModelCatalog.Result r = new ModelCatalog().fetch(ConnectionProfile.create("p","custom","gemini",f.url()),"",()->false);
            assertTrue(r.partial); assertEquals("first",r.entries.get(0).id); f.check();
        }
    }

    @Test public void redirectNeverReceivesCredentials() throws Exception {
        try (ServerSocket receiver = new ServerSocket(0); Fixture f = new Fixture(
                "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:" + receiver.getLocalPort() + "/new\r\nContent-Length: 0\r\n\r\n")) {
            assertThrows(java.io.IOException.class,()->new ModelCatalog().fetch(ConnectionProfile.create("p","custom","chat",f.url()),"synthetic-token",()->false));
            f.check(); receiver.setSoTimeout(200);
            assertThrows(java.net.SocketTimeoutException.class,receiver::accept);
        }
    }

    @Test public void blockedOrCancelledDiscoveryKeepsPriorCacheAndCredentialChangesExpireProbe() throws Exception {
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        ModelCatalog.Result old = new ModelCatalog.Result(new JSONArray("[{\"id\":\"old\"}]"),false,1);
        old.save(keys,"ai_flex");
        assertThrows(InterruptedException.class,()->new ModelCatalog().fetch(ConnectionProfile.builtin("ai_flex"),"test",()->true));
        assertTrue(ModelCatalog.cached(keys,"ai_flex").stale()); assertNotNull(ModelCatalog.cached(keys,"ai_flex").find("old"));
        keys.markVerified("ai_flex","old","tools"); assertTrue(keys.toolsVerified("ai_flex","old"));
        keys.saveProviderKey("ai_flex",""); assertFalse(keys.toolsVerified("ai_flex","old"));
    }

    @Test public void manualRestrictionsSurviveCatalogRefreshAndCannotGrantToolAccess() throws Exception {
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        String id = "ai_flex", model = "chosen";
        keys.markVerified(id, model, "tools");
        keys.restrictModel(id, model, true, true);
        new ModelCatalog.Result(new JSONArray("[{\"id\":\"new\"}]"),false,System.currentTimeMillis()).save(keys,id);
        assertFalse(keys.toolsVerified(id,model)); assertTrue(keys.disabledForModel(id,model,"tools"));
        keys.restrictModel(id,model,false,false); assertTrue(keys.toolsVerified(id,model));
        assertFalse(keys.streamEnabled(id,model));
    }

    @Test public void estimatesReserveAndDeduplicateReportedCosts() throws Exception {
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        ConnectionProfile p = ConnectionProfile.builtin("openrouter");
        keys.configure(p,"m","",5,15,32,"0.003",true);
        new ModelCatalog.Result(new JSONArray("[{\"id\":\"m\",\"context\":1000,\"inputPrice\":\"0.000002\",\"outputPrice\":\"0.00001\"}]"),
                false,System.currentTimeMillis()).save(keys,p.id);
        try(BudgetController.Reservation first = reserve(keys)) {
            assertThrows(BudgetController.Limit.class,()->reserve(keys)); // both requests could exceed the cap
            first.complete(new JSONObject("{\"id\":\"server1\",\"usage\":{\"cost\":0.0002}}"));
        }
        try(BudgetController.Reservation replay = reserve(keys)) {
            replay.complete(new JSONObject("{\"id\":\"server1\",\"usage\":{\"cost\":0.0002}}"));
        }
        assertTrue(new JSONArray(keys.ledger.getString("task.run","")).getJSONObject(1).getBoolean("duplicate"));
        try(BudgetController.Reservation unknown = reserve(keys)) { /* lost response */ }
        assertThrows(BudgetController.Limit.class,()->reserve(keys));
        assertEquals("unknown",new JSONArray(keys.ledger.getString("task.run","")).getJSONObject(2).getString("state"));
        assertEquals("Остаток лимита ключа: 4 USD",CreditBalance.parse("openrouter_key",new JSONObject("{\"data\":{\"limit_remaining\":4}}")).label);
    }
    @Test public void brokenLedgerDoesNotPreventRecoveryOfOtherTasks() throws Exception {
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        keys.ledger.edit().putString("task.bad","{broken").putString("task.good","[{\"state\":\"pending\"}]").commit();
        BudgetController.recoverInterrupted(keys);
        assertEquals("{broken",keys.ledger.getString("task.bad",""));
        assertEquals("unknown",new JSONArray(keys.ledger.getString("task.good","")).getJSONObject(0).getString("state"));
        assertThrows(BudgetController.Limit.class,()->BudgetController.reserve(keys,"bad","ai_flex","m",new JSONArray(),new JSONArray(),32));
    }

    private static BudgetController.Reservation reserve(SecureKeyStore keys) throws Exception {
        return BudgetController.reserve(keys,"run","openrouter","m",new JSONArray(),new JSONArray(),32);
    }

    private static String ok(String body) {return "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: "
            +body.getBytes(StandardCharsets.UTF_8).length+"\r\n\r\n"+body;}
    private static final class Fixture implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0); final List<String> requests = new ArrayList<>();
        final AtomicReference<Throwable> error = new AtomicReference<>(); final Thread thread;
        Fixture(String... replies) throws Exception {
            server.setSoTimeout(3000);
            thread = new Thread(()->{
                try { for(String reply:replies) try(Socket s=server.accept()) {
                    BufferedReader r=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.US_ASCII));
                    String line; StringBuilder request=new StringBuilder(); while((line=r.readLine())!=null&&!line.isEmpty())request.append(line).append('\n');
                    requests.add(request.toString()); OutputStream out=s.getOutputStream();out.write(reply.getBytes(StandardCharsets.UTF_8));out.flush();
                }} catch(Exception e){error.set(e);}
            }); thread.start();
        }
        String url(){return "http://127.0.0.1:"+server.getLocalPort()+"/prefix/v1";}
        void check() throws Exception {thread.join(TimeUnit.SECONDS.toMillis(4));assertFalse(thread.isAlive()); assertNull(error.get());}
        public void close() throws Exception {server.close();thread.join(3000);}
    }
}
