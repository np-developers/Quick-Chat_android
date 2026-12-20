package com.quickchat.app;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

/**
 * Shows an incoming connection request like Quick Share does:
 * a bottom sheet (ConnectionRequestActivity) that opens over whatever is on screen.
 * <p>
 * - app on screen: the sheet opens directly.
 * - app only in recent tasks / background: a heads-up + full-screen notification (with Accept / Decline)
 * is posted, and when "Display over other apps" is allowed the sheet also opens by itself.
 */
final class RequestUi {
    static final String ACTION_ACCEPT = "com.quickchat.app.REQ_ACCEPT";
    static final String ACTION_DECLINE = "com.quickchat.app.REQ_DECLINE";
    static final String EX_EID = "endpoint_id";
    private static final String TAG = "RequestUi";

    private RequestUi() {
    }

    private static int notifId(String endpointId) {
        return 4000 + (endpointId.hashCode() & 0xFFFF);
    }

    static void show(Context ctx, NearbyManager.PendingConn pc) {
        // NO_ANIMATION: the sheet must be on screen the instant it is launched (no window transition first)
        Intent sheet = new Intent(ctx, ConnectionRequestActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (QuickChatApp.isVisible()) {
            start(ctx, sheet);          // screen first - nothing may delay it
            playChime(ctx);             // sound runs on its own thread
            return;
        }
        // app in background: launch the sheet first when allowed, then post the notification
        if (Settings.canDrawOverlays(ctx)) start(ctx, sheet);
        // the notification channel carries the chime itself; without a notification play it here
        boolean posted = notifyRequest(ctx, pc, sheet);
        if (!posted) playChime(ctx);
    }

    /** Short Quick Share style "ding-ding" when a connection sheet pops up (follows the phone's silent mode). */
    static void playChime(final Context ctx) {
        new Thread(() -> {
            try {
                android.media.MediaPlayer mp = android.media.MediaPlayer.create(ctx, R.raw.request_chime,
                        new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                        android.media.AudioManager.AUDIO_SESSION_ID_GENERATE);
                if (mp == null) return;
                mp.setOnCompletionListener(android.media.MediaPlayer::release);
                mp.setOnErrorListener((m, w, e) -> {
                    m.release();
                    return true;
                });
                mp.setVolume(0.6f, 0.6f);
                mp.start();
            } catch (Exception e) {
                Log.w(TAG, "chime: " + e);
            }
        }, "qc-chime").start();
    }

    private static void start(Context ctx, Intent i) {
        try {
            ctx.startActivity(i);
        } catch (Exception e) {
            Log.w(TAG, "sheet: " + e);
        }
    }

    /** @return true when the notification was posted (its channel plays the sound). */
    private static boolean notifyRequest(Context ctx, NearbyManager.PendingConn pc, Intent sheet) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false;
        int id = notifId(pc.endpointId);
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(ctx, id, sheet, flags);
        PendingIntent accept = PendingIntent.getBroadcast(ctx, id * 2 + 1,
                new Intent(ctx, RequestReceiver.class).setAction(ACTION_ACCEPT)
                        .putExtra(EX_EID, pc.endpointId), flags);
        PendingIntent decline = PendingIntent.getBroadcast(ctx, id * 2 + 2,
                new Intent(ctx, RequestReceiver.class).setAction(ACTION_DECLINE)
                        .putExtra(EX_EID, pc.endpointId), flags);
        // small custom layout instead of the system action buttons (those render too big on some phones)
        String line = pc.name + " wants to connect  \u2022  PIN " + pc.code;
        android.widget.RemoteViews rv = new android.widget.RemoteViews(ctx.getPackageName(), R.layout.notif_request);
        rv.setTextViewText(R.id.nTitle, "QuickChat");
        rv.setTextViewText(R.id.nText, line);
        rv.setOnClickPendingIntent(R.id.nDecline, decline);
        rv.setOnClickPendingIntent(R.id.nAccept, accept);
        android.app.Notification n = new NotificationCompat.Builder(ctx, QuickChatApp.CH_REQ)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("QuickChat")
                .setContentText(line)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setAutoCancel(true)
                .setTimeoutAfter(90_000)
                .setStyle(new NotificationCompat.DecoratedCustomViewStyle())
                .setCustomContentView(rv)
                .setCustomBigContentView(rv)
                .setCustomHeadsUpContentView(rv)
                .build();
        try {
            NotificationManagerCompat.from(ctx).notify(id, n);
            return true;
        } catch (SecurityException ignored) {
            return false;
        }
    }

    static void cancel(Context ctx, String endpointId) {
        try {
            NotificationManagerCompat.from(ctx).cancel(notifId(endpointId));
        } catch (Exception ignored) {
        }
    }
}
