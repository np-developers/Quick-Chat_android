package com.quickchat.app;

import android.app.Activity;
import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Bundle;

public class QuickChatApp extends Application {
    public static final String CH_SERVICE = "service";
    public static final String CH_MSG = "messages";
    public static final String CH_REQ = "requests_v2";

    private static int started = 0;

    /** true while any screen of the app is on screen. */
    public static boolean isVisible() {
        return started > 0;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Prefs.applyNightMode(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH_SERVICE, "Nearby service", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CH_MSG, "Messages", NotificationManager.IMPORTANCE_HIGH));
        nm.deleteNotificationChannel("requests");   // old channel (default beep)
        NotificationChannel req = new NotificationChannel(CH_REQ, "Connection requests", NotificationManager.IMPORTANCE_HIGH);
        req.setSound(android.net.Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.request_chime),
                new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        nm.createNotificationChannel(req);
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityStarted(Activity a) {
                started++;
            }

            @Override
            public void onActivityStopped(Activity a) {
                if (started > 0) started--;
            }

            @Override
            public void onActivityCreated(Activity a, Bundle b) {
            }

            @Override
            public void onActivityResumed(Activity a) {
            }

            @Override
            public void onActivityPaused(Activity a) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity a, Bundle b) {
            }

            @Override
            public void onActivityDestroyed(Activity a) {
            }
        });
        NearbyManager.init(this);
        // group chats were removed from the app: drop the ones an older version left in the database
        final android.content.Context appCtx = getApplicationContext();
        com.quickchat.app.data.AppDb.IO.execute(() -> {
            try {
                com.quickchat.app.data.AppDb d = com.quickchat.app.data.AppDb.get(appCtx);
                for (com.quickchat.app.data.ChatEntity c : d.chats().allNow()) {
                    if (c.isGroup || (c.deviceId != null && c.deviceId.startsWith("grp:"))) {
                        d.messages().deleteFor(c.deviceId);
                        d.chats().delete(c.deviceId);
                    }
                }
            } catch (Throwable ignored) {
            }
        });
    }
}
