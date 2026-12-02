package ai.kent.code;

import java.io.IOException;
import java.util.ArrayDeque;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class ContextBudgetTest {
    @Test public void combinedRuntimeAndSeparateLimitsReserveCorrectOutput() throws Exception {
        ModelCatalog.Entry combined = new ModelCatalog.Entry(new JSONObject().put("id","a")
                .put("context",64000).put("runtimeContext",8192).put("output",1024));
        ContextBudget c = new ContextBudget(combined,4096,32768);
        assertEquals(1024,c.maxOutput); assertEquals(7168,c.inputLimit); assertFalse(c.clientDefault);
        ModelCatalog.Entry split = new ModelCatalog.Entry(new JSONObject().put("id","b").put("input",2048).put("output",512));
        assertEquals(2048,new ContextBudget(split,1024,32768).inputLimit);
        ContextBudget missing = new ContextBudget(null,128,4096);
        assertEquals(3968,missing.inputLimit); assertTrue(missing.clientDefault);
        assertThrows(IOException.class,()->new ContextBudget(null,2048,1024));
    }
    private static JSONArray group(String id, String opaque) throws Exception {
        return new JSONArray().put(new JSONObject().put("role","assistant").put("_kentNative",opaque)
                .put("tool_calls",new JSONArray().put(new JSONObject().put("id",id))))
                .put(new JSONObject().put("role","tool").put("tool_call_id",id).put("content","output"));
    }
    @Test public void discardsWholeOldGroupsAndRetainsLastNativeExchangeAndGoal() throws Exception {
        JSONArray required = new JSONArray().put(new JSONObject().put("role","system").put("content","scope"))
                .put(new JSONObject().put("role","user").put("content","original goal"));
        ArrayDeque<JSONArray> groups = new ArrayDeque<>();
        groups.add(group("old","A".repeat(900))); groups.add(group("latest","signed"));
        ContextBudget b = new ContextBudget(null,100,700);
        JSONArray fit = b.fit(required,groups,m -> ContextBudget.estimate(m.toString(),m.length(),2));
        assertEquals(1,groups.size());
        assertEquals(4,fit.length()); assertEquals("scope",fit.getJSONObject(0).getString("content"));
        assertEquals("original goal",fit.getJSONObject(1).getString("content"));
        assertEquals("signed",fit.getJSONObject(2).getString("_kentNative"));
        assertEquals("latest",fit.getJSONObject(3).getString("tool_call_id"));
        assertThrows(IOException.class,()->b.fit(required,groups,m->ContextBudget.estimate(m.toString(),m.length(),100)));
        assertSame(groups.peek().get(0),fit.get(2));
    }
    @Test public void utf8AndOverheadAreIncluded() {
        assertTrue(ContextBudget.estimate("🌳",1,2)>ContextBudget.estimate("a",1,2));
        assertTrue(ContextBudget.estimate("a",1,3)>ContextBudget.estimate("a",1,2));
    }
}
