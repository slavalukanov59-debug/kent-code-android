package ai.kent.code;

import static org.junit.Assert.*;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetAddress;
import java.util.Map;
import java.util.TreeMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Real loopback HTTP with fixture responses checks the production transport and both turns. */
public class ProviderTransportTest {
    interface Handler { void handle(Exchange ex) throws Exception; }
    private final Map<String, Handler> handlers = new java.util.concurrent.ConcurrentHashMap<>();
    private ServerSocket server;
    private Thread worker;
    private String base;
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return out.toString("US-ASCII");
            if (b != '\r') out.write(b);
            if (out.size() > 8192) throw new IOException("fixture header too large");
        }
        throw new IOException("fixture request incomplete");
    }
    private static final class Exchange {
        final String method, path, body;
        final Map<String,String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final OutputStream out;
        String location = "", retryAfter = "", requestId = "";
        Exchange(Socket socket) throws IOException {
            InputStream in = socket.getInputStream();
            String[] request = line(in).split(" ");
            method = request[0]; path = request[1]; out = socket.getOutputStream();
            String header;
            while (!(header = line(in)).isEmpty()) {
                int i = header.indexOf(':'); headers.put(header.substring(0,i),header.substring(i+1).trim());
            }
            int length = Integer.parseInt(headers.getOrDefault("Content-Length","0"));
            if (length < 0 || length > 65536) throw new IOException("fixture payload too large");
            byte[] data = new byte[length]; new java.io.DataInputStream(in).readFully(data);
            body = new String(data,StandardCharsets.UTF_8);
        }
    }
    @Before public void start() throws Exception {
        server = new ServerSocket(0,8,InetAddress.getByName("127.0.0.1"));
        base = "http://127.0.0.1:" + server.getLocalPort() + "/v1";
        worker = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3000);
                    Exchange ex = new Exchange(socket);
                    Handler handler = handlers.get(ex.path);
                    if (handler == null) send(ex,"application/json",404,"{}");
                    else handler.handle(ex);
                } catch (Throwable problem) {
                    if (!server.isClosed()) serverFailure.set(problem);
                }
            }
        });
        worker.start();
    }
    @After public void stop() throws Exception {
        server.close(); worker.join(3500);
        assertFalse(worker.isAlive()); assertNull(serverFailure.get());
    }
    private static void send(Exchange ex, String mime, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + status + " Fixture\r\nContent-Type: " + mime + "\r\nContent-Length: "
                + bytes.length + "\r\nConnection: close\r\n";
        if (!ex.requestId.isEmpty()) headers += "X-Request-ID: " + ex.requestId + "\r\n";
        if (!ex.location.isEmpty()) headers += "Location: " + ex.location + "\r\n";
        if (!ex.retryAfter.isEmpty()) headers += "Retry-After: " + ex.retryAfter + "\r\n";
        ex.out.write((headers + "\r\n").getBytes(StandardCharsets.US_ASCII));
        ex.out.write(bytes); ex.out.flush();
    }
    private JSONArray messages() throws Exception {
        return new JSONArray().put(new JSONObject().put("role","user").put("content","check"));
    }
    @Test public void httpToolRoundTripKeepsIdsAndReturnsReportedModel() throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger attempts = new AtomicInteger();
        handlers.put("/v1/chat/completions", exchange -> {
            try {
                assertEquals("POST",exchange.method);
                assertEquals("Bearer fixture-token",exchange.headers.get("Authorization"));
                JSONObject body = new JSONObject(exchange.body);
                assertEquals("configured",body.getString("model"));
                assertFalse(body.toString().contains("_kent"));
                if (attempts.getAndIncrement() == 0) {
                    assertTrue(body.getBoolean("stream"));
                    send(exchange,"text/event-stream; charset=utf-8",200,
                            "data: {\"id\":\"r-1\",\"model\":\"served\",\"choices\":[{\"delta\":{\"content\":\"Ищу…\","
                                    + "\"tool_calls\":[{\"index\":0,\"id\":\"abc\",\"type\":\"function\",\"function\":{\"name\":\"echo\",\"arguments\":\"{}\"}}]},"
                                    + "\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n");
                } else {
                    JSONArray turns = body.getJSONArray("messages");
                    assertEquals("abc",turns.getJSONObject(2).getString("tool_call_id"));
                    assertEquals("proof",turns.getJSONObject(2).getString("content"));
                    send(exchange,"application/json",200,"{\"model\":\"served\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"verified\"}}]}");
                }
            } catch (Throwable ex) {
                failure.set(ex);
                send(exchange,"text/plain",500,"fixture error");
            }
        });
        ConnectionProfile p = ConnectionProfile.create("fixture","custom","chat",base);
        JSONArray history = messages();
        JSONArray tools = new JSONArray("[{\"type\":\"function\",\"function\":{\"name\":\"echo\",\"parameters\":{\"type\":\"object\"}}}]");
        StringBuilder preview = new StringBuilder();
        ProviderInference client = new ProviderInference();
        JSONObject first = client.exchange(p,"configured","fixture-token",history,tools,true,()->false,preview::append);
        assertEquals("Ищу…",preview.toString()); assertTrue(first.getBoolean("_kentStreamed"));
        history.put(first.getJSONArray("choices").getJSONObject(0).getJSONObject("message"))
                .put(new JSONObject().put("role","tool").put("tool_call_id","abc").put("content","proof"));
        JSONObject second = client.exchange(p,"configured","fixture-token",history,tools,true,()->false,preview::append);
        assertFalse(second.getBoolean("_kentStreamed")); assertEquals("served",second.getString("model"));
        assertEquals("verified",second.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"));
        assertNull(failure.get()); assertEquals(2,attempts.get());
    }
    @Test public void redirectNeverReceivesCredentials() throws Exception {
        AtomicInteger redirected = new AtomicInteger();
        handlers.put("/v1/chat/completions", ex -> {
            ex.location = base+"/elsewhere";
            send(ex,"application/json",307,"{}");
        });
        handlers.put("/v1/elsewhere", ex -> { redirected.incrementAndGet(); send(ex,"application/json",200,"{}"); });
        ConnectionProfile p = ConnectionProfile.create("test","custom","chat",base);
        ProviderInference.HttpError err = assertThrows(ProviderInference.HttpError.class,()->new ProviderInference().exchange(
                p,"model","fixture-token",messages(),new JSONArray(),false,()->false,t->{}));
        assertEquals(307,err.status); assertFalse(err.retryable); assertEquals(0,redirected.get());
    }
    @Test public void structuredQuotaErrorsAt429HaveNoAutomaticRetry() throws Exception {
        handlers.put("/v1/messages",ex -> {
            ex.retryAfter = "3";
            send(ex,"application/json",429,"{\"error\":{\"code\":\"insufficient_quota\"}}");
        });
        ConnectionProfile p = ConnectionProfile.create("test","custom","anthropic",base);
        ProviderInference.HttpError err = assertThrows(ProviderInference.HttpError.class,()->new ProviderInference().exchange(
                p,"model","fixture-token",messages(),new JSONArray(),false,()->false,t->{}));
        assertEquals(429,err.status); assertEquals(3000,err.retryAfterMillis); assertFalse(err.retryable);
    }
    @Test public void modelAndParameterErrorsAreSanitizedAndNeverRetry() throws Exception {
        String reference = "req_abcdef1234567890abcdef1234567890";
        AtomicInteger n = new AtomicInteger();
        handlers.put("/v1/chat/completions",ex -> {
            ex.requestId = reference;
            if (n.getAndIncrement() == 0) send(ex,"application/json",404,
                    "{\"error\":{\"code\":\"model_not_found\",\"message\":\"private request body\"}}");
            else send(ex,"application/json",400,
                    "{\"error\":{\"code\":\"unsupported_parameter\",\"param\":\"tools\",\"message\":\"private request body\"}}");
        });
        ConnectionProfile p = ConnectionProfile.create("test","custom","chat",base);
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        keys.configure(p,"m","",40,30,4096,"",true);
        ProviderInference client = new ProviderInference(keys);
        ProviderInference.HttpError missing = assertThrows(ProviderInference.HttpError.class,()->client.exchange(
                p,"m","",messages(),new JSONArray(),false,()->false,t->{}));
        assertEquals(reference,missing.requestId);assertEquals("model_not_found",missing.providerCode);
        assertTrue(missing.getMessage().contains(reference));assertFalse(missing.getMessage().contains("private"));assertFalse(missing.retryable);
        keys.markVerified(p.id,"m","tools");
        keys.markVerified(p.id,"m","stream");
        JSONArray functions = new JSONArray("[{\"type\":\"function\",\"function\":{\"name\":\"echo\",\"parameters\":{\"type\":\"object\"}}}]");
        ProviderInference.HttpError option = assertThrows(ProviderInference.HttpError.class,()->client.exchange(
                p,"m","",messages(),functions,false,()->false,t->{}));
        assertEquals("tools",option.parameter); assertFalse(keys.toolsVerified(p.id,"m")); assertTrue(keys.streamEnabled(p.id,"m"));
        assertFalse(keys.unsupportedStreamOptions(p.id,"m"));
        assertEquals("",ProviderInference.safeRequestId("synthetic-secret","synthetic-secret"));
        assertEquals("",ProviderInference.safeRequestId("bad header",""));
        assertTrue(ProviderInference.safeRequestId("opaque-private-source","").startsWith("sha256-"));
    }

    @Test public void repeatedServerFailureStopsBeforePostAndBudgetReservation() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        handlers.put("/v1/chat/completions",ex -> {requests.incrementAndGet();send(ex,"application/json",503,"{}");});
        ConnectionProfile p = ConnectionProfile.create("test","custom","chat",base);
        SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        keys.configure(p,"m","",40,30,4096,"",true);
        ModelProbe probe = new ModelProbe(keys);
        for (int i=0;i<2;i++) assertThrows(ProviderInference.HttpError.class,()->probe.test(p,"m",()->false));
        assertEquals(2,requests.get());
        assertThrows(ProviderCircuit.Paused.class,()->probe.test(p,"m",()->false));
        assertEquals(2,requests.get());
        assertEquals(2,keys.ledger.getAll().keySet().stream().filter(k -> k.startsWith("task.")).count());
    }

    @Test public void breakerRecoversAutomaticallyAndJitterHonorsRetryAfter() throws Exception {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
        ProviderCircuit circuit = new ProviderCircuit(clock::get);
        ConnectionProfile p = ConnectionProfile.create("p","custom","chat",base);
        for (int i=0;i<2;i++) {circuit.before(p,"m"); circuit.observed(p,"m",503,true);}
        assertThrows(ProviderCircuit.Paused.class,()->circuit.before(p,"m"));circuit.before(p,"another");
        clock.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(31));circuit.before(p,"m");
        circuit.observed(p,"m",429,true);circuit.before(p,"m");
        long retryAfter = ApiRetryPolicy.retryAfterMillis("8",0);
        for(int i=0;i<20;i++) {
            long wait = ApiRetryPolicy.waitMillis(1);
            assertTrue(wait>=1250 && wait<=2500);assertEquals(8000,Math.max(wait,retryAfter));
        }
        assertTrue(ApiRetryPolicy.description(413,"").contains("контекст"));
        assertTrue(ApiRetryPolicy.networkDescription(new java.net.UnknownHostException()).contains("DNS"));
        assertTrue(ApiRetryPolicy.networkDescription(new javax.net.ssl.SSLHandshakeException("secret metadata")).contains("TLS"));
    }

    @Test public void streamedToolWithoutTerminalIsDiscarded() throws Exception {
        handlers.put("/v1/chat/completions",ex -> send(ex,"text/event-stream",200,
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"abc\",\"type\":\"function\",\"function\":{\"name\":\"write_file\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"));
        ConnectionProfile p = ConnectionProfile.create("test","custom","chat",base);
        assertThrows(IOException.class,()->new ProviderInference().exchange(p,"model","",messages(),new JSONArray(),true,()->false,t->{}));
    }
}
