package com.kc97.carlauncher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * Lightweight Foreground Service keeping KC97 Cockpit's GPS speed-camera warner ("Алиса"),
 * OBD/GPS odometer fusion, 1 Hz CSV TripLogger, and 65°C adaptive MT6797 CPU cooling active
 * even when Yandex Navigator, YouTube, or Spotify is open full-screen on top of the launcher.
 * Automatically stops on ACC OFF (ACTION_SCREEN_OFF) so zero battery is drawn while parked.
 */
public class CockpitForegroundService extends Service {
    private static final String CHANNEL_ID = "kc97_cockpit_bg";
    private static final int NOTIF_ID = 1097;

    public static void startIfNeeded(Context ctx) {
        if (ctx == null) return;
        try {
            Context app = ctx.getApplicationContext();
            Intent i = new Intent(app, CockpitForegroundService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(i);
            } else {
                app.startService(i);
            }
        } catch (Throwable ignored) {}
    }

    public static void stopOnSleep(Context ctx) {
        if (ctx == null) return;
        try {
            Context app = ctx.getApplicationContext();
            app.stopService(new Intent(app, CockpitForegroundService.class));
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        promoteToForeground();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground();
        return START_STICKY;
    }

    private void promoteToForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder nb;
            if (Build.VERSION.SDK_INT >= 26) {
                if (nm != null) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID, "KC97 Фоновый радар и телеметрия", NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    ch.enableLights(false);
                    ch.enableVibration(false);
                    ch.setSound(null, null);
                    nm.createNotificationChannel(ch);
                }
                nb = new Notification.Builder(this, CHANNEL_ID);
            } else {
                nb = new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
            }
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = nb
                    .setSmallIcon(android.R.drawable.ic_dialog_map)
                    .setContentTitle("KC97 Cockpit активен")
                    .setContentText("Радар камер, OBD и термоконтроль работают в фоне")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
            startForeground(NOTIF_ID, n);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        try { stopForeground(true); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
