package dev.kent.runtimeqa;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import ai.kent.code.MissionStore;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Delays a loopback provider response while exercising the installed app and its notification. */
public final class RuntimeProbe extends Instrumentation {
    private static final String PROFILE = "local_lifecycle_fixture";
    private static final String MODEL = "test-runtime-fixture";
    private boolean notificationsDenied;

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void until(BooleanSupplier satisfied, String detail) {
        long end = SystemClock.elapsedRealtime() + 90_000;
        while (!satisfied.getAsBoolean() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(150);
        check(satisfied.getAsBoolean(), detail);
    }

    private static View find(View view, Predicate<View> predicate) {
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), predicate);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void send(Activity activity, String prompt) {
        runOnMainSync(() -> {
            View root = activity.getWindow().getDecorView();
            EditText box = (EditText) find(root, view -> view instanceof EditText && view.getVisibility() == View.VISIBLE);
            View send = find(root, view -> "Отправить задачу".equals(String.valueOf(view.getContentDescription())));
            check(box != null && send != null, "composer");
            box.setText(prompt);
            check(send.performClick(), "submit");
        });
    }

    private static PendingIntent pauseAction(NotificationManager manager) {
        for (StatusBarNotification notice : manager.getActiveNotifications()) {
            if (notice.getId() == 510 && notice.getNotification().actions != null) {
                return notice.getNotification().actions[0].actionIntent;
            }
        }
        return null;
    }

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        notificationsDenied = "denied".equals(args.getString("notifications"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        int resultCode = 0;
        Context context = getTargetContext();
        SharedPreferences prefs = context.getSharedPreferences("kent_settings", Context.MODE_PRIVATE);
        String previous = prefs.getString("ai_provider", "ai_flex");
        boolean developer = prefs.getBoolean("developer_mode", false);
        String project = prefs.getString("developer_project", "");
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Throwable> network = new AtomicReference<>();

        AtomicBoolean visible = new AtomicBoolean();
        AtomicReference<Activity> screen = new AtomicReference<>();
        Application.ActivityLifecycleCallbacks observer = new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityStarted(Activity a) { visible.set(true); screen.set(a); }
            @Override public void onActivityStopped(Activity a) { if (screen.get() == a) visible.set(false); }
            @Override public void onActivityCreated(Activity a, Bundle state) {}
            @Override public void onActivityResumed(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle out) {}
            @Override public void onActivityDestroyed(Activity a) {}
        };
        Application app = (Application) context.getApplicationContext();
        app.registerActivityLifecycleCallbacks(observer);
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            JSONObject profile = new JSONObject().put("name", "Fixture lifecycle").put("kind", "lmstudio")
                    .put("dialect", "chat").put("baseUrl", "http://127.0.0.1:" + server.getLocalPort() + "/v1")
                    .put("createdAt", 1);
            check(prefs.edit().putString("ai_provider", PROFILE).putString("connection." + PROFILE, profile.toString())
                    .putString("model." + PROFILE, MODEL).putBoolean("developer_mode", false)
                    .putString("developer_project", "").commit(), "seed fixture");
            Thread listener = new Thread(() -> {
                try (Socket connection = server.accept()) {
                    InputStream input = connection.getInputStream();
                    int window = 0;
                    int b;
                    while ((b = input.read()) != -1) {
                        window = (window << 8) | b;
                        if (window == 0x0d0a0d0a) break;
                    }
                    check(window == 0x0d0a0d0a, "complete HTTP headers");
                    first.countDown();
                    release.await(90, TimeUnit.SECONDS);
                } catch (Throwable failure) {
                    network.set(failure);
                }
            }, "kent-runtime-http-fixture");
            listener.start();

            Intent open = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            Activity activity = startActivitySync(open);
            waitForIdleSync();
            send(activity, "Проверка фонового режима");
            check(first.await(60, TimeUnit.SECONDS), "HTTP request reached fixture: " + network.get());
            MissionStore.Mission active = new MissionStore(context).selected();
            check(active != null && MissionStore.RUNNING.equals(active.status), "run active");
            String id = active.id;
            NotificationManager notices = context.getSystemService(NotificationManager.class);
            if (notificationsDenied) check(!notices.areNotificationsEnabled(), "notifications denied");
            else until(() -> pauseAction(notices) != null, "foreground notification");

            send(activity, "Уточнение до следующего шага");
            runOnMainSync(activity::recreate);
            waitForIdleSync();
            check(new MissionStore(context).find(id).instructions.contains("Уточнение"), "clarification survived recreate");
            getUiAutomation().executeShellCommand("input keyevent KEYCODE_HOME").close();
            until(() -> !visible.get(), "task screen stopped in background");

            MissionStore.Mission hidden = new MissionStore(context).find(id);
            check(MissionStore.RUNNING.equals(hidden.status) && hidden.attempts == 1, "same background run");
            if (notificationsDenied) {
                open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                context.startActivity(open);
                until(visible::get, "user returned to KENT");
                runOnMainSync(() -> {
                    View pause = find(screen.get().getWindow().getDecorView(), v -> v instanceof android.widget.Button
                            && "Пауза".contentEquals(((android.widget.Button) v).getText()) && v.isEnabled());
                    check(pause != null && pause.performClick(), "pause from task screen");
                });
            } else {
                PendingIntent pause = pauseAction(notices);
                check(pause != null, "notification action");
                pause.send();
            }
            release.countDown();
            until(() -> MissionStore.PAUSED.equals(new MissionStore(context).find(id).status), "persisted pause");
            until(() -> pauseAction(notices) == null, "notification removed");
            MissionStore.Mission saved = new MissionStore(context).find(id);
            check(saved.attempts == 1 && saved.tools == 0, "no duplicate worker or tool side effect");
            result.putString("result", "PASS Android UI submit, fixture HTTP, recreation, clarification, Home, generation, "
                    + (notificationsDenied ? "notifications denied, UI pause" : "notification pause") + ", cleanup");
            resultCode = -1;
        } catch (Throwable failure) {
            result.putString("result", "FAIL " + android.util.Log.getStackTraceString(failure));
        } finally {
            app.unregisterActivityLifecycleCallbacks(observer);
            release.countDown();
            prefs.edit().putString("ai_provider", previous).putBoolean("developer_mode", developer)
                    .putString("developer_project", project).remove("connection." + PROFILE).remove("model." + PROFILE).commit();
        }
        finish(resultCode, result);
    }
}
