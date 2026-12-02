package dev.kent.uiqa;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import java.util.concurrent.atomic.AtomicReference;

/** Runs inside the separate preview installation. Requires a visible Android IME. */
public final class ComposerProbe extends Instrumentation implements Application.ActivityLifecycleCallbacks {
    private volatile Activity visible;
    private static final String DRAFT = "Kent rotation fixture";
    private final StringBuilder measurements = new StringBuilder();

    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Application app = (Application) getTargetContext().getApplicationContext();
        app.registerActivityLifecycleCallbacks(this);
        try {
            Intent intent = getTargetContext().getPackageManager().getLaunchIntentForPackage("ai.kent.code.preview");
            check(intent != null, "preview launcher unavailable");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivitySync(intent);
            waitFor(() -> visible != null && snapshot().width > 0, "portrait layout");
            Activity first = visible;
            runOnMainSync(() -> first.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
            waitFor(() -> snapshot().orientation == Configuration.ORIENTATION_PORTRAIT, "portrait orientation");
            Snapshot portrait = snapshot();
            measurements.append("portrait ").append(portrait).append('\n');
            check(portrait.font >= 1.49f && portrait.screenDp <= 320, "expected large font and narrow viewport");
            check(portrait.available && portrait.visibleHeight >= portrait.height - 2, "portrait composer clipped");
            // Focus by tapping the measured field; text arrives through Android's input event pipeline.
            float x = portrait.left + portrait.width / 2f, y = portrait.top + portrait.height / 2f;
            long time = SystemClock.uptimeMillis();
            android.view.MotionEvent down = android.view.MotionEvent.obtain(time,time,0,x,y,0);
            android.view.MotionEvent up = android.view.MotionEvent.obtain(time,time+40,1,x,y,0);
            try { sendPointerSync(down); sendPointerSync(up); } finally { down.recycle(); up.recycle(); }
            waitFor(() -> snapshot().focused, "composer focus");
            runOnMainSync(() -> {
                EditText e = composer(visible.getWindow().getDecorView());
                e.selectAll();
                ((InputMethodManager) e.getContext().getSystemService(Context.INPUT_METHOD_SERVICE))
                        .showSoftInput(e,InputMethodManager.SHOW_IMPLICIT);
            });
            sendStringSync(DRAFT);
            waitFor(() -> DRAFT.equals(snapshot().text), "type draft");
            waitFor(() -> snapshot().frameBottom < portrait.frameBottom - portrait.density * 64, "visible IME frame resize");
            waitFor(() -> {
                Snapshot s = snapshot();
                return s.available && s.visibleHeight >= s.height - 2 && s.bottom <= s.frameBottom + 2;
            }, "IME covers composer");
            measurements.append("ime ").append(snapshot()).append('\n');
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            waitFor(() -> snapshot().frameBottom >= portrait.frameBottom - 2, "dismiss IME");
            Activity beforeRotation = visible;
            runOnMainSync(() -> beforeRotation.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            waitFor(() -> visible != beforeRotation && snapshot().orientation == Configuration.ORIENTATION_LANDSCAPE
                    && DRAFT.equals(snapshot().text), "draft after activity recreation");
            Snapshot landscape = snapshot();
            measurements.append("landscape ").append(landscape).append('\n');
            check(landscape.available && landscape.visibleHeight >= landscape.height - 2, "landscape composer clipped");
            Activity afterRotation = visible;
            runOnMainSync(() -> afterRotation.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT));
            waitFor(() -> snapshot().orientation == Configuration.ORIENTATION_PORTRAIT && DRAFT.equals(snapshot().text),
                    "draft after second rotation");
            result.putString("result","PASS preview composer");
            result.putString("geometry",measurements.toString()); finish(Activity.RESULT_OK,result);
        } catch(Throwable e) {
            result.putString("result","FAIL "+e);
            result.putString("geometry",measurements.toString()); finish(Activity.RESULT_CANCELED,result);
        } finally { app.unregisterActivityLifecycleCallbacks(this); }
    }

    private interface Condition { boolean ok(); }
    private void waitFor(Condition done, String reason) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (done.ok()) return;
            SystemClock.sleep(150);
        }
        throw new AssertionError(reason + " timed out, latest=" + snapshot());
    }
    private static void check(boolean pass, String message) { if (!pass) throw new AssertionError(message); }

    static final class Snapshot {
        int left, top, bottom, width, height, visibleHeight, frameBottom, orientation, screenDp;
        float density, font;
        boolean focused, available;
        String text = "";
        @Override public String toString() { return "xy="+left+","+top+" size="+width+"x"+height+" shownHeight="+visibleHeight
                +" windowBottom="+frameBottom+" density="+density+" font="+font+" orientation="+orientation+" screenDp="+screenDp; }
    }

    private Snapshot snapshot() {
        AtomicReference<Snapshot> out = new AtomicReference<>();
        runOnMainSync(() -> {
            Snapshot s = new Snapshot(); out.set(s);
            Activity a = visible;
            if (a == null || a.isDestroyed()) return;
            View root = a.getWindow().getDecorView();
            EditText e = composer(root);
            if (e == null) return;
            int[] xy = new int[2]; e.getLocationOnScreen(xy);
            Rect r = new Rect();
            s.left = xy[0]; s.top = xy[1]; s.height = e.getHeight(); s.width = e.getWidth(); s.bottom = s.top + s.height;
            s.available = e.isShown() && e.getGlobalVisibleRect(r);
            s.visibleHeight = s.available ? r.height() : 0;
            root.getWindowVisibleDisplayFrame(r); s.frameBottom = r.bottom;
            s.text = e.getText().toString(); s.focused = e.hasFocus();
            s.orientation = a.getResources().getConfiguration().orientation;
            s.font = a.getResources().getConfiguration().fontScale;
            s.screenDp = a.getResources().getConfiguration().screenWidthDp;
            s.density = a.getResources().getDisplayMetrics().density;
        });
        return out.get();
    }

    private static EditText composer(View root) {
        if (root instanceof EditText && "Опишите задачу…".contentEquals(((EditText) root).getHint())) return (EditText) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i=0;i<group.getChildCount();i++) {
                EditText e = composer(group.getChildAt(i)); if (e!=null) return e;
            }
        }
        return null;
    }
    @Override public void onActivityResumed(Activity a) { visible = a; }
    @Override public void onActivityCreated(Activity a, Bundle b) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityPaused(Activity a) {}
    @Override public void onActivityStopped(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    @Override public void onActivityDestroyed(Activity a) { if (visible == a) visible = null; }
}
