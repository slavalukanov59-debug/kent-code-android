package ai.kent.code;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;

import java.io.IOException;

/** User-initiated transfer of project context and model replies. No boot receiver or automatic restart. */
public final class AgentService extends Service {
    private static final String CHANNEL = "kent_agent_tasks";
    private static final int NOTICE = 510;
    private static final String STOP = "ai.kent.code.STOP_RUN";
    private AgentRuntime runtime;
    private String current = "";

    static Intent intent(Context context, String generation) {
        return new Intent(context, AgentService.class).setData(Uri.fromParts("kent-run", generation, null));
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String run = intent == null || intent.getData() == null ? "" : intent.getData().getSchemeSpecificPart();
        try {
            runtime = KentLocalData.get(this).runtime;
            if (intent != null && STOP.equals(intent.getAction())) {
                runtime.stop(MissionStore.PAUSED, run);
                if (!runtime.busy()) stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (run.isEmpty() || !runtime.owns(run)) {
                if (!runtime.busy()) stopSelf(startId);
                return START_NOT_STICKY;
            }
            current = run;
            NotificationManager notifications = getSystemService(NotificationManager.class);
            notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "Задачи KENT",
                    NotificationManager.IMPORTANCE_LOW));
            PendingIntent show = PendingIntent.getActivity(this, 0,
                    new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE);
            PendingIntent pause = PendingIntent.getService(this, 0, intent(this, run).setAction(STOP),
                    PendingIntent.FLAG_IMMUTABLE);
            Notification notice = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_kent)
                    .setContentTitle("KENT выполняет задачу").setContentText("Откройте задачу, чтобы увидеть ход работы.")
                    .setContentIntent(show).setOnlyAlertOnce(true).setOngoing(true)
                    .setShowWhen(false).setVisibility(Notification.VISIBILITY_PRIVATE)
                    .addAction(new Notification.Action.Builder(null, "Пауза", pause).build()).build();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else startForeground(NOTICE, notice);
            runtime.launch(run, () -> {
                if (current.equals(run) && !runtime.busy()) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            });
        } catch (IOException | RuntimeException failure) {
            if (runtime != null) runtime.startupFailure(run);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override public void onTimeout(int startId, int fgsType) {
        if (runtime != null) runtime.systemStop(current, "Android исчерпал квоту фоновой передачи данных. Продолжите задачу из приложения.");
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(startId);
    }

    @Override public void onDestroy() {
        if (runtime != null) runtime.systemStop(current, "Android завершил службу. Задачу можно продолжить вручную.");
        super.onDestroy();
    }
}
