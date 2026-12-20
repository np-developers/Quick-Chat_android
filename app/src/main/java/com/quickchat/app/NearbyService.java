package com.quickchat.app;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

/** Keeps the process alive while advertising / discovering / connected. */
public class NearbyService extends Service {
    private static final String TAG = "NearbyService";

    /** true while the service exists (NearbyManager starts / stops it only when this says so). */
    static volatile boolean running = false;

    private boolean foreground = false;

    /**
     * Must succeed every time the service is started, otherwise Android kills the app
     * ("did not call startForeground"). Any failure (permission, background start limits) just stops the
     * service quietly instead of crashing - the app itself keeps working.
     */
    private void goForeground() {
        if (foreground) return;
        try {
            PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                    PendingIntent.FLAG_IMMUTABLE);
            Notification n = new NotificationCompat.Builder(this, QuickChatApp.CH_SERVICE)
                    .setSmallIcon(R.drawable.ic_notif)
                    .setContentTitle("QuickChat is active")
                    .setContentText("Connected - link stays on in the background")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                    .build();
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            foreground = true;
        } catch (Exception e) {
            Log.w(TAG, "could not go foreground: " + e);
            running = false;
            stopSelf();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        goForeground();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        goForeground();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    /**
     * App swiped away from recents: the connection must NOT break. This foreground service keeps the process
     * (and with it the Nearby / Wi-Fi Direct link) alive, so we deliberately do nothing here.
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
