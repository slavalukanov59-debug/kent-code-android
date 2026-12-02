package ai.kent.code;

import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ModelRoutingTest {
    private static SecureKeyStore keys() {
        return new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
    }
    private static JSONObject row(String id, long context, String input) throws Exception {
        return new JSONObject().put("id",id).put("context",context).put("inputPrice",input).put("outputPrice","0");
    }
    @Test public void verifiedAllowlistContextBudgetAndDeclaredRanking() throws Exception {
        SecureKeyStore keys=keys();
        String id="openrouter";
        keys.prefs.edit().putString("route.mode."+id,"balanced")
                .putString("route.models."+id,"expensive\nnear\ncheapest\nsmall\nretired\nunverified")
                .putBoolean("route.fallback."+id,true).commit();
        JSONArray rows=new JSONArray().put(row("unlisted",80000,"0")).put(row("expensive",80000,"0.003"))
                .put(row("near",80000,"0.0012")).put(row("cheapest",80000,"0.001"))
                .put(row("small",2000,"0")).put(row("retired",80000,"0").put("retired",true)).put(row("unverified",80000,"0"));
        for(String m:Arrays.asList("unlisted","expensive","near","cheapest","small","retired")) keys.markVerified(id,m,"tools");
        new ModelCatalog.Result(rows,false,System.currentTimeMillis()).save(keys,id);
        ModelRouting.Choice result=ModelRouting.choose(keys,id,"test",true);
        assertEquals("near",result.model); assertEquals("cheapest",result.fallback);
        keys.prefs.edit().putString("route.mode."+id,"economy").commit();
        assertEquals("cheapest",ModelRouting.choose(keys,id,"test",true).model);
        keys.prefs.edit().putString("maxUsd."+id,"1").commit();
        assertThrows(IllegalStateException.class,()->ModelRouting.choose(keys,id,"test",true));
    }

    @Test public void strictOpenRouterFilterAndCapabilityEvidenceScope() throws Exception {
        SecureKeyStore keys=keys();
        keys.markVerified("openrouter","m","tools");
        keys.prefs.edit().putString("route.upstreams.openrouter","anthropic,google-vertex/us-east5").commit();
        assertFalse(keys.toolsVerified("openrouter","m"));
        JSONObject request=new JSONObject();
        ModelRouting.applyUpstream(keys.profile("openrouter"),request);
        JSONObject provider=request.getJSONObject("provider");
        assertEquals(2,provider.getJSONArray("only").length());
        assertFalse(provider.getBoolean("allow_fallbacks"));
        assertTrue(provider.getBoolean("require_parameters"));
        JSONObject direct=new JSONObject();
        ModelRouting.applyUpstream(keys.profile("ai_flex"),direct);
        assertFalse(direct.has("provider"));
        assertThrows(IllegalArgumentException.class,()->ModelRouting.upstreamList("any-provider,*"));
    }

    @Test public void freshFirstRequestFallbackIsDurableAndCannotRunTwice() {
        SecureKeyStore keys=keys();
        final class File implements MissionStore.Persistence {
            byte[] data;
            public byte[] read(){return data;}
            public void write(byte[] bytes){data=bytes;}
        }
        File file=new File();
        MissionStore store=new MissionStore(file);
        String bind=ModelRouting.binding(keys.profile("openrouter"),keys);
        ModelRouting.Choice route=new ModelRouting.Choice("first","second","explanation",bind,true);
        MissionStore.Mission m=store.addRouted("change","openrouter",route,"",true,"project",true);
        assertTrue(store.claim(m));
        assertTrue(store.firstRequestFallback(m)); assertEquals("second",m.model);
        assertFalse(store.firstRequestFallback(m));
        store.release();
        MissionStore.Mission recovered=new MissionStore(file).find(m.id);
        assertEquals("second",recovered.model);
        assertTrue(recovered.autoRouted);
        keys.prefs.edit().putString("route.upstreams.openrouter","new-recipient").commit();
        assertThrows(IllegalStateException.class,()->ModelRouting.requireSameAccount(recovered,keys.profile("openrouter"),keys));
    }
}
