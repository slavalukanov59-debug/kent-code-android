package ai.kent.code;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.junit.Test;

/** Regression for fresh missions losing routeBinding in displayCopy(). No API calls or real keys. */
public final class RouteBindingRegressionTest {
    private static final String PROVIDER = "ai_flex";
    private static final String MODEL = "binding-regression-model";
    private static final String EPOCH = "test-saved-key-epoch";

    private static final class Memory implements MissionStore.Persistence {
        byte[] data;
        public byte[] read() { return data; }
        public void write(byte[] bytes) { data = bytes; }
    }

    private static final class Fixture {
        final SecureKeyStore keys = new SecureKeyStore(ProviderAccountingTest.inMemoryPreferences());
        final Memory memory = new Memory();
        final MissionStore store = new MissionStore(memory);
        final ModelRouting.Choice choice;
        final MissionStore.Mission fresh;

        Fixture() {
            assertTrue(keys.prefs.edit().putString("credential_epoch." + PROVIDER, EPOCH)
                    .putString("model", MODEL).commit());
            choice = ModelRouting.choose(keys, PROVIDER, "Read the repository", false);
            fresh = store.addRouted("Read the repository", PROVIDER, choice, "", false, "", true);
        }

        void accepts(MissionStore.Mission mission) {
            assertNotNull(mission);
            assertEquals(choice.binding, mission.routeBinding);
            ModelRouting.requireSameAccount(mission, keys.profile(PROVIDER), keys);
        }
    }

    @Test public void freshlySubmittedTaskRetainsBindingForSavedCredential() throws Exception {
        Fixture f = new Fixture();
        assertEquals(EPOCH, f.keys.epoch(PROVIDER));
        assertFalse(f.choice.binding.isEmpty());
        JSONObject stored = new JSONObject(new String(f.memory.data, StandardCharsets.UTF_8))
                .getJSONArray("missions").getJSONObject(0);
        assertEquals(f.choice.binding, stored.getString("routeBinding"));
        f.accepts(f.fresh);
        assertTrue(f.store.claim(f.fresh));
        try { f.accepts(f.fresh); }
        finally { f.store.release(); }
    }

    @Test public void findActiveAndResumeRetainBindingAcrossPersistence() {
        Fixture f = new Fixture();
        f.accepts(f.store.find(f.fresh.id));
        f.accepts(f.store.active());
        f.accepts(f.store.selected());
        f.accepts(f.store.list().get(0));
        f.store.finish(MissionStore.PAUSED);
        MissionStore reloaded = new MissionStore(f.memory);
        f.accepts(reloaded.find(f.fresh.id));
        f.accepts(reloaded.resume(f.fresh.id, PROVIDER, MODEL));
        f.accepts(reloaded.active());
    }

    @Test public void changedCredentialEpochStillRejectsBoundTask() {
        Fixture f = new Fixture();
        f.accepts(f.fresh);
        assertTrue(f.keys.prefs.edit().putString("credential_epoch." + PROVIDER, "replacement-key-epoch").commit());
        assertThrows(IllegalStateException.class,
                () -> ModelRouting.requireSameAccount(f.fresh, f.keys.profile(PROVIDER), f.keys));
        assertThrows(IllegalStateException.class,
                () -> ModelRouting.requireSameAccount(f.store.find(f.fresh.id), f.keys.profile(PROVIDER), f.keys));
    }

    @Test public void bothExportsStillOmitExecutionContext() throws Exception {
        Fixture f = new Fixture();
        f.accepts(f.fresh);
        JSONObject stored = new JSONObject(new String(f.memory.data, StandardCharsets.UTF_8))
                .getJSONArray("missions").getJSONObject(0);
        for (String field : new String[]{"routeBinding", "protocol", "mutationCalls"})
            assertTrue("Private persisted state must contain " + field, stored.has(field));
        for (boolean readable : new boolean[]{false, true}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (readable) f.store.exportReadable(out);
            else f.store.export(out);
            String exportedText = new String(out.toByteArray(), StandardCharsets.UTF_8);
            assertFalse("Export must not contain the credential epoch", exportedText.contains(EPOCH));
            JSONObject exported = new JSONObject(exportedText).getJSONArray("missions").getJSONObject(0);
            assertEquals(f.fresh.id, exported.getString("id"));
            for (String field : new String[]{"routeBinding", "protocol", "mutationCalls"})
                assertFalse("Export must omit " + field, exported.has(field));
        }
    }

    @Test public void genuinelyUnboundOlderTaskIsStillRejectedForSavedCredential() {
        Fixture f = new Fixture();
        MissionStore oldStore = new MissionStore(new Memory());
        MissionStore.Mission old = oldStore.begin("Older task", PROVIDER, MODEL);
        assertTrue(old.routeBinding.isEmpty());
        assertThrows(IllegalStateException.class,
                () -> ModelRouting.requireSameAccount(old, f.keys.profile(PROVIDER), f.keys));
    }
}
