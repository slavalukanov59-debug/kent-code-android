package ai.kent.code;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.UUID;

/** Run only on a disposable Preview installation with an explicitly forwarded local inference server. */
public final class LiveReadProbe extends Instrumentation {
    private Bundle config;
    @Override public void onCreate(Bundle args) { super.onCreate(args); config = args; start(); }

    @Override public void onStart() {
        Bundle report = new Bundle();
        try {
            Context c = getTargetContext();
            if (!"ai.kent.code.preview".equals(c.getPackageName())) throw new AssertionError("Wrong QA package");
            String model = config.getString("model"), port = config.getString("port");
            if (model == null || port == null) throw new IllegalArgumentException("Expected model and loopback port");
            String url = "http://127.0.0.1:" + Integer.parseInt(port) + "/v1";
            Activity ui = startActivitySync(new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            KentLocalData data = KentLocalData.get(c);
            if (data.runtime.busy()) throw new IllegalStateException("Preview has an active task");
            ConnectionProfile profile = ConnectionProfile.create("QA loopback", "custom", "chat", url);
            data.keys.configure(profile, model, "", 8, 15, 512, "", true);
            data.keys.setReadTimeoutSeconds(profile.id, 420);
            ModelCatalog.Result catalog = new ModelCatalog(data.keys).fetch(profile, "", () -> false);
            if (catalog.find(model) == null) throw new AssertionError("Model missing from live catalog");
            catalog.save(data.keys, profile.id);
            String evidence = new ModelProbe(data.keys).test(profile, model, () -> false);
            report.putString("model_probe", evidence);
            if (!data.keys.toolsVerified(profile.id, model)) throw new AssertionError(evidence);
            String nonce = "F" + UUID.randomUUID().toString().substring(0, 8);
            String project = data.projects.create("QA-" + UUID.randomUUID().toString().substring(0, 8));
            data.projects.projectWorkspace(project).write("receipt.txt", nonce + "\n");
            ProjectPermissions policy = new ProjectPermissions(c);
            policy.mode(WorkPolicy.EXPLAIN);
            String goal = "Read receipt.txt with read_file. Report the exact receipt code from the file. Do not edit.";
            MissionStore.Mission task = data.missions.begin(goal, profile.id, model, "", false, project);
            runOnMainSync(() -> data.runtime.enqueue(task, goal, ""));
            long deadline = SystemClock.elapsedRealtime() + 15 * 60_000L;
            while (data.runtime.busy() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(500);
            if (data.runtime.busy()) { data.runtime.stop(MissionStore.PAUSED, task.runId); throw new AssertionError("Timeout"); }
            MissionStore.Mission done = data.missions.find(task.id);
            boolean read = false;
            for (MissionStore.Event event : done.events) if (event.name.equals("read_file")
                    && event.outcome.equals(MissionStore.SUCCEEDED)) read = true;
            report.putString("mission", done.status + " · calls=" + done.calls + " tools=" + done.tools);
            if (!read || !done.result.contains(nonce)) throw new AssertionError("No matching read receipt. " + done.error);
            runOnMainSync(ui::finish);
            report.putString("result", "PASS Android foreground task + live model + private project file");
            finish(Activity.RESULT_OK, report);
        } catch (Throwable failure) {
            report.putString("result", "FAIL " + failure);
            finish(Activity.RESULT_CANCELED, report);
        }
    }
}
