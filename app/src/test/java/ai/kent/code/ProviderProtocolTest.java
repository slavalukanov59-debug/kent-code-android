package ai.kent.code;

import static org.junit.Assert.*;
import org.junit.Test;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class ProviderProtocolTest {
    private static ProviderWire wire(String kind) throws Exception {
        return new ProviderWire(ConnectionProfile.builtin(kind), "model-1");
    }
    private static JSONArray tools() throws Exception {
        return new JSONArray("[{\"type\":\"function\",\"function\":{\"name\":\"echo\",\"parameters\":{\"type\":\"object\"}}}]");
    }
    private static JSONArray history() throws Exception {
        return new JSONArray("[{\"role\":\"system\",\"content\":\"rules\"},{\"role\":\"user\",\"content\":\"inspect\"}]");
    }
    private static JSONObject follow(ProviderWire wire, JSONObject response) throws Exception {
        JSONObject message = wire.normalize(response).getJSONArray("choices").getJSONObject(0).getJSONObject("message");
        JSONArray history = history().put(message);
        JSONArray calls = message.getJSONArray("tool_calls");
        for (int i = 0; i < calls.length(); i++) {
            history.put(new JSONObject().put("role", "tool").put("tool_call_id", calls.getJSONObject(i).getString("id"))
                    .put("content", "fixture-" + i).put("_kentError", i != 0));
        }
        return wire.payload(history, tools(), false, 256);
    }
    private static String sse(String... payloads) {
        StringBuilder text = new StringBuilder(": keepalive\r\n\r\n");
        for (String p : payloads) text.append("data: ").append(p).append("\r\n\r\n");
        return text.toString();
    }
    private static InputStream bytes(String value) {
        // Force one byte per read, even across a multibyte character.
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)) {
            @Override public int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(1, len)); }
        };
    }
    private static JSONObject decode(String dialect, String data, StringBuilder preview) throws Exception {
        return new ProviderStream(dialect, preview::append).read(bytes(data), dialect.equals("ollama"), () -> false);
    }
    @Test public void allProfilesUseTheirOwnRequestsAndAllowPlainChat() throws Exception {
        for (String kind : new String[]{"ai_flex","openrouter","openai","anthropic","gemini","ollama","lmstudio"}) {
            ProviderWire adapter = wire(kind);
            JSONObject body = adapter.payload(history(), new JSONArray(), false, 128);
            assertFalse(body.has("tools"));
            switch (kind) {
                case "openai":
                    assertEquals("/responses", adapter.path(false)); assertTrue(body.has("input"));
                    assertEquals(false, body.getBoolean("store")); break;
                case "anthropic":
                    assertEquals("/messages", adapter.path(false)); assertEquals("rules", body.getString("system")); break;
                case "gemini":
                    assertEquals("/models/model-1:streamGenerateContent?alt=sse", adapter.path(true));
                    assertTrue(body.has("systemInstruction")); break;
                case "ollama":
                    assertEquals("/api/chat", adapter.path(false));
                    assertEquals(128, body.getJSONObject("options").getInt("num_predict")); break;
                default: assertEquals("/chat/completions", adapter.path(false));
            }
        }
        assertThrows(IOException.class, () -> new ProviderWire(ConnectionProfile.builtin("gemini"), "../evil").path(false));
    }
    @Test public void chatFragmentedArgumentsParallelCallsUsageAndEndMarker() throws Exception {
        String first = "{\"model\":\"actual\",\"choices\":[{\"delta\":{\"content\":\"привет 🌳\",\"reasoning_content\":\"opaque\","
                + "\"tool_calls\":[{\"index\":0,\"id\":\"A\",\"type\":\"function\",\"function\":{\"name\":\"echo\",\"arguments\":\"{\",\"ignored\":true}},"
                + "{\"index\":1,\"id\":\"B\",\"function\":{\"name\":\"echo\",\"arguments\":\"{}\"}}]}}]}";
        String last = "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}";
        StringBuilder preview = new StringBuilder();
        JSONObject response = decode("chat", sse(first, last, "{\"choices\":[],\"usage\":{\"total_tokens\":31}}", "[DONE]"), preview);
        assertEquals(31, response.getJSONObject("usage").getInt("total_tokens"));
        assertEquals("привет 🌳", preview.toString());
        JSONArray sent = follow(wire("ai_flex"), response).getJSONArray("messages");
        assertEquals("opaque", sent.getJSONObject(2).getString("reasoning_content"));
        assertEquals("B", sent.getJSONObject(4).getString("tool_call_id"));
        assertFalse(sent.toString().contains("_kent"));
        assertThrows(IOException.class, () -> decode("chat", sse(first,last),new StringBuilder()));
        assertThrows(IOException.class, () -> decode("chat", sse(first,"[DONE]"),new StringBuilder()));
        assertThrows(IOException.class, () -> decode("chat", sse(first,"{\"error\":{\"code\":503}}"),new StringBuilder()));
        assertThrows(Exception.class, () -> wire("ai_flex").normalize(decode("chat",
                sse(first,"{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}","[DONE]"),new StringBuilder())));
    }
    @Test public void responsesReplaysReasoningAndUsesCallId() throws Exception {
        String result = "{\"model\":\"actual\",\"id\":\"resp-1\",\"status\":\"completed\",\"output\":["
                + "{\"type\":\"reasoning\",\"id\":\"rs-1\",\"summary\":[],\"encrypted_content\":\"sealed\"},"
                + "{\"type\":\"function_call\",\"id\":\"fc-1\",\"call_id\":\"call-1\",\"name\":\"echo\",\"arguments\":\"{}\"}]}";
        JSONObject data = decode("responses", sse("{\"type\":\"response.output_text.delta\",\"delta\":\"x\"}",
                "{\"type\":\"response.completed\",\"response\":" + result + "}"), new StringBuilder());
        JSONArray input = follow(wire("openai"),data).getJSONArray("input");
        assertEquals("sealed", input.getJSONObject(1).getString("encrypted_content"));
        assertEquals("function_call_output", input.getJSONObject(3).getString("type"));
        assertEquals("call-1", input.getJSONObject(3).getString("call_id"));
        assertThrows(IOException.class, () -> decode("responses", sse("{\"type\":\"response.failed\"}"),new StringBuilder()));
    }
    @Test public void anthropicRequiresClosedBlocksAndPreservesSignatureAndAccounting() throws Exception {
        String first = "{\"type\":\"message_start\",\"message\":{\"role\":\"assistant\",\"model\":\"actual\",\"usage\":{\"input_tokens\":9}}}";
        String startTool = "{\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"tool-1\",\"name\":\"echo\",\"input\":{}}}";
        String delta = "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":4}}";
        StringBuilder preview = new StringBuilder();
        JSONObject response = decode("anthropic",sse(first,
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"signed\"}}",
                "{\"type\":\"content_block_stop\",\"index\":0}", startTool,
                "{\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"n\\\":2}\"}}",
                "{\"type\":\"content_block_stop\",\"index\":1}", delta, "{\"type\":\"message_stop\"}"), preview);
        assertEquals("", preview.toString());
        assertEquals(9,response.getJSONObject("usage").getInt("input_tokens"));
        assertEquals(4,response.getJSONObject("usage").getInt("output_tokens"));
        JSONArray sent = follow(wire("anthropic"), response).getJSONArray("messages");
        assertEquals("signed",sent.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("signature"));
        assertEquals(2,sent.getJSONObject(1).getJSONArray("content").getJSONObject(1).getJSONObject("input").getInt("n"));
        assertEquals("tool-1",sent.getJSONObject(2).getJSONArray("content").getJSONObject(0).getString("tool_use_id"));
        assertThrows(IOException.class, () -> decode("anthropic", sse(first,delta),new StringBuilder()));
    }
    @Test public void geminiKeepsParallelPartsSignaturesAndResponseNames() throws Exception {
        String first = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"thought\":true,\"text\":\"hidden\"},"
                + "{\"functionCall\":{\"name\":\"echo\",\"args\":{}},\"thoughtSignature\":\"opaque\"}]}}]}";
        String last = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":{\"id\":\"b\",\"name\":\"echo\",\"args\":{}}}]},\"finishReason\":\"STOP\"}],"
                + "\"usageMetadata\":{\"totalTokenCount\":12}}";
        StringBuilder preview = new StringBuilder();
        JSONObject response = decode("gemini", sse(first,last),preview);
        assertEquals("",preview.toString());
        JSONArray content = follow(wire("gemini"),response).getJSONArray("contents");
        assertEquals("opaque", content.getJSONObject(1).getJSONArray("parts").getJSONObject(1).getString("thoughtSignature"));
        JSONArray replies = content.getJSONObject(2).getJSONArray("parts");
        assertFalse(replies.getJSONObject(0).getJSONObject("functionResponse").has("id"));
        assertEquals("b",replies.getJSONObject(1).getJSONObject("functionResponse").getString("id"));
        assertEquals("fixture-1",replies.getJSONObject(1).getJSONObject("functionResponse").getJSONObject("response").getString("error"));
        assertThrows(IOException.class, () -> decode("gemini", sse(first),new StringBuilder()));
    }
    @Test public void ollamaNdjsonRequiresDoneAndKeepsStructuredCalls() throws Exception {
        String chunk = "{\"model\":\"actual\",\"message\":{\"role\":\"assistant\",\"content\":\"a\","
                + "\"tool_calls\":[{\"function\":{\"name\":\"echo\",\"arguments\":{}}}]},\"done\":false}\n";
        String end = "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"done_reason\":\"stop\",\"eval_count\":8}\n";
        JSONObject response = decode("ollama",chunk+end,new StringBuilder());
        JSONArray messages = follow(wire("ollama"),response).getJSONArray("messages");
        assertEquals("echo",messages.getJSONObject(3).getString("tool_name"));
        assertFalse(messages.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0).has("id"));
        assertThrows(IOException.class, () -> decode("ollama",chunk,new StringBuilder()));
    }
    @Test public void incompleteResponsesKeepUsageAndExposeNoCalls() throws Exception {
        JSONObject incomplete = new JSONObject().put("status","incomplete")
                .put("incomplete_details",new JSONObject().put("reason","max_output_tokens"))
                .put("usage",new JSONObject().put("input_tokens",10).put("output_tokens",20))
                .put("output",new JSONArray().put(new JSONObject().put("type","function_call").put("arguments","{")));
        JSONObject event = new JSONObject().put("type","response.incomplete").put("response",incomplete);
        JSONObject normalized = wire("openai").normalize(decode("responses",sse(event.toString()),new StringBuilder()));
        JSONObject choice = normalized.getJSONArray("choices").getJSONObject(0);
        assertEquals("length",choice.getString("finish_reason"));
        assertFalse(choice.getJSONObject("message").has("tool_calls"));
        assertEquals(20,normalized.getJSONObject("usage").getInt("output_tokens"));
    }
    @Test public void rejectsLenientDuplicateDeepAndWrongTypeArguments() throws Exception {
        for (String invalid : new String[]{"{path:'a'}","{\"n\":1,\"n\":2}","{} ignored",
                "{\"n\":"+"[".repeat(65)+"0"+"]".repeat(65)+"}"})
            assertThrows(IOException.class, () -> ProviderJson.object(invalid));
        JSONObject props = new JSONObject().put("path",new JSONObject().put("type","string"))
                .put("inputs",new JSONObject().put("type","array").put("items",new JSONObject().put("type","string")));
        JSONArray allowed = new JSONArray().put(new JSONObject().put("function",new JSONObject()
                .put("name","write_file").put("parameters",new JSONObject().put("type","object")
                        .put("properties",props).put("required",new JSONArray().put("path")).put("additionalProperties",false))));
        ToolArguments check = new ToolArguments(allowed);
        assertFalse(check.accepts("write_file",new JSONObject().put("path",1)));
        assertFalse(check.accepts("write_file",new JSONObject().put("path","a").put("inputs",new JSONArray().put(1))));
        assertFalse(check.accepts("write_file",new JSONObject().put("path","a").put("unknown",true)));
        assertFalse(check.accepts("other",new JSONObject().put("path","a")));
        assertTrue(check.accepts("write_file",new JSONObject().put("path","a").put("inputs",new JSONArray().put("x"))));
    }
    @Test public void nativeHistoryCannotCrossModelsOrConnections() throws Exception {
        JSONObject r = new JSONObject("{\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\","
                + "\"tool_calls\":[{\"id\":\"a\",\"type\":\"function\",\"function\":{\"name\":\"echo\",\"arguments\":\"{}\"}}]}}]}");
        JSONObject m = wire("ai_flex").normalize(r).getJSONArray("choices").getJSONObject(0).getJSONObject("message");
        JSONArray h = history().put(m).put(new JSONObject().put("role","tool").put("tool_call_id","a").put("content","ok"));
        assertThrows(IOException.class, () -> wire("openrouter").payload(h,tools(),false,0));
        assertThrows(IOException.class, () -> new ProviderWire(ConnectionProfile.builtin("ai_flex"),"other").payload(h,tools(),false,0));
        assertThrows(InterruptedException.class, () -> new ProviderStream("chat", t -> {}).read(bytes(sse("[DONE]")),false,()->true));
    }
}
