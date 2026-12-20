package com.quickchat.app;

import android.Manifest;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.MutableLiveData;

import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.BandwidthInfo;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionOptions;
import com.google.android.gms.nearby.connection.ConnectionType;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;
import com.quickchat.app.data.AppDb;
import com.quickchat.app.data.ChatEntity;
import com.quickchat.app.data.MessageEntity;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Locale;
import java.util.UUID;

/**
 * Wraps Google's Nearby Connections API - the same engine that Quick Share uses
 * (BLE discovery, then automatic upgrade to Wi-Fi Direct / Wi-Fi LAN / hotspot for speed).
 */
public class NearbyManager {
    public static final String SERVICE_ID = "com.quickchat.app.SERVICE";
    // POINT_TO_POINT allows the high-bandwidth Wi-Fi upgrade (same as Quick Share). CLUSTER is BT/LAN only = slow.
    private static final Strategy STRATEGY = Strategy.P2P_POINT_TO_POINT;
    private static final String TAG = "NearbyManager";

    private static NearbyManager instance;

    public static void init(Context c) {
        instance = new NearbyManager(c.getApplicationContext());
    }

    public static NearbyManager get() {
        return instance;
    }

    public static class PendingConn {
        public final String endpointId, name, code;

        PendingConn(String endpointId, String name, String code) {
            this.endpointId = endpointId;
            this.name = name;
            this.code = code;
        }
    }

    private Context ctx;
    private final ConnectionsClient client;
    private final AppDb db;
    private final Handler main = new Handler(Looper.getMainLooper());

    // main-thread state
    private final Map<String, Peer> found = new LinkedHashMap<>();          // endpointId -> peer
    private final Set<String> connecting = new HashSet<>();                 // endpointIds
    /** Phones that asked to connect to me without being in the found list: shown in it only while they connect. */
    private final Set<String> tempFound = new HashSet<>();
    private final Set<String> outgoing = new HashSet<>();                   // endpointIds we requested
    private final Map<String, Peer> initiated = new HashMap<>();            // endpointId -> peer
    private final Map<String, String> deviceToEndpoint = new ConcurrentHashMap<>();
    private final Map<String, String> endpointToDevice = new ConcurrentHashMap<>();
    private final ArrayDeque<PendingConn> queue = new ArrayDeque<>();

    // shared
    private final Map<String, String> names = new ConcurrentHashMap<>();    // deviceId -> remote name
    /** endpoint id of the phone-to-phone Wi-Fi Direct file link (see P2pLink) is P2P_PREFIX + deviceId */
    static final String P2P_PREFIX = "p2p:";
    private final P2pLink p2p;
    /** files I send over LAN / Wi-Fi Direct that were cancelled: the sender loop stops on these ids */
    private final Set<Long> lanOutCancel = ConcurrentHashMap.newKeySet();
    private final Map<Long, Payload> filePayloads = new ConcurrentHashMap<>();
    private final Map<Long, Integer> lastPct = new ConcurrentHashMap<>();
    private final Set<Long> completed = new HashSet<>();                    // IO thread only

    /**
     * Live transfer progress (message id -> percent). Kept in memory only: a moving file no longer writes
     * to the database and reloads the chat list on every tick, so chats stay smooth under any load.
     */
    public final Map<Long, Integer> liveProgress = new ConcurrentHashMap<>();
    /** Fires at most ~5 times a second while anything is moving. */
    public final MutableLiveData<Long> progressTick = new MutableLiveData<>(0L);
    private boolean tickQueued = false;   // main thread only
    private final Runnable tickTask = () -> {
        tickQueued = false;
        progressTick.setValue(SystemClock.elapsedRealtime());
    };

    private void queueTick() {
        if (tickQueued) return;
        tickQueued = true;
        main.postDelayed(tickTask, 200);
    }

    /** Drops the live value once the database row shows the final state (delay = no flicker back to 0). */
    private void clearLive(long msgId) {
        main.postDelayed(() -> liveProgress.remove(msgId), 1500);
    }

    public final MutableLiveData<List<Peer>> peers = new MutableLiveData<>();
    public final MutableLiveData<Set<String>> connected = new MutableLiveData<>();
    public final MutableLiveData<PendingConn> pending = new MutableLiveData<>();
    public final MutableLiveData<Boolean> discovering = new MutableLiveData<>(false);
    public final MutableLiveData<Boolean> advertising = new MutableLiveData<>(false);
    /** Speed of the current link: 0 = not known yet, 1 = low (Bluetooth), 2 = medium (Wi-Fi LAN), 3 = high (Wi-Fi Direct / hotspot). */
    public final MutableLiveData<Integer> linkQuality = new MutableLiveData<>(0);
    public final MutableLiveData<String> error = new MutableLiveData<>();
    /** true while a search is being started / retried (radar animation keeps running). */
    public final MutableLiveData<Boolean> starting = new MutableLiveData<>(false);

    private volatile Set<String> connectedIds = new HashSet<>();
    private final Map<Long, Long> payloadToMsg = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastUpdate = new ConcurrentHashMap<>();
    // ---- live link check
    // idle: a tiny ping every 2 s. A real break is reported at once by Nearby itself (onDisconnected) or by
    // the other phone's "bye"; the ping only catches a silent link. It must be patient: while the link moves
    // from Bluetooth to Wi-Fi Direct / hotspot traffic can pause for several seconds, and a too-short limit
    // used to drop a perfectly good connection right after connecting.
    // while a file is moving NO ping is sent at all (it must never slow the transfer); the progress
    // callbacks themselves are the sign of life then.
    private static final long PING_MS = 2000L, DEAD_IDLE_MS = 60000L, DEAD_BUSY_MS = 90000L;
    private static final int PING_FAILS = 8;
    private final Map<String, Integer> pingFails = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();   // endpointId -> elapsedRealtime
    private final Set<Long> activeXfer = ConcurrentHashMap.newKeySet();      // payloads moving right now

    /** true while a file is being sent or received (Settings disables "Clean up" then). */
    public final MutableLiveData<Boolean> sharing = new MutableLiveData<>(false);

    /** Payload ids that are moving or being saved right now - their temp files must never be cleaned. */
    public Set<Long> activePayloadIds() {
        Set<Long> s = new HashSet<>(activeXfer);
        s.addAll(filePayloads.keySet());
        return s;
    }

    private volatile boolean sharingNow = false;

    private void updateSharing() {
        boolean now = !activeXfer.isEmpty() || !filePayloads.isEmpty();
        if (now == sharingNow) return;      // no main-thread post for every progress tick
        sharingNow = now;
        main.post(() -> {
            boolean n2 = !activeXfer.isEmpty() || !filePayloads.isEmpty();
            if (!Boolean.valueOf(n2).equals(sharing.getValue())) sharing.setValue(n2);
        });
    }
    private boolean heartbeatOn = false;
    private static final byte[] PING = "{\"t\":\"ping\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BYE = "{\"t\":\"bye\"}".getBytes(StandardCharsets.UTF_8);
    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            boolean busy = !activeXfer.isEmpty();
            for (String eid : new ArrayList<>(endpointToDevice.keySet())) {
                if (eid.startsWith(LanBridge.PREFIX)) continue;      // desktop link is watched by LanBridge itself
                if (busy) {
                    String dv = endpointToDevice.get(eid);           // files moving over Wi-Fi Direct: that is the sign of life
                    if (dv != null && lan.hasConn(P2P_PREFIX + dv)) alive(eid);
                }
                Long ls = lastSeen.get(eid);
                if (ls != null && now - ls > (busy ? DEAD_BUSY_MS : DEAD_IDLE_MS)) {
                    client.disconnectFromEndpoint(eid);
                    handleDisconnected(eid);
                    continue;
                }
                if (busy) continue;
                client.sendPayload(eid, Payload.fromBytes(PING)).addOnFailureListener(e -> {
                    // could not hand the ping to the radio three times in a row: the link is broken
                    int n = pingFails.containsKey(eid) ? pingFails.get(eid) + 1 : 1;
                    pingFails.put(eid, n);
                    if (n >= PING_FAILS && endpointToDevice.containsKey(eid)) {
                        client.disconnectFromEndpoint(eid);
                        handleDisconnected(eid);
                    }
                });
            }
            if (endpointToDevice.isEmpty()) heartbeatOn = false;
            else main.postDelayed(this, PING_MS);
        }
    };

    private void startHeartbeat() {
        if (heartbeatOn) return;
        heartbeatOn = true;
        main.postDelayed(heartbeat, PING_MS);
    }

    private void alive(String endpointId) {
        lastSeen.put(endpointId, SystemClock.elapsedRealtime());
        pingFails.remove(endpointId);
    }

    /**
     * Bluetooth of THIS phone switched off: tell the other phone ("bye") so it updates at once,
     * and show "not connected" here at once too.
     */
    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction())) return;
            int st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (st == BluetoothAdapter.STATE_TURNING_OFF || st == BluetoothAdapter.STATE_OFF) {
                localLinkLost();
            } else if (st == BluetoothAdapter.STATE_ON) {
                if (Prefs.visible(ctx) && PermissionHelper.hasEssential(ctx)) {
                    main.postDelayed(() -> startAdvertising(), 800);
                }
            }
        }
    };

    /** Tells every connected phone "bye" and drops the links (app closed / swiped away). */
    public void goodbye() {
        for (String eid : new ArrayList<>(endpointToDevice.keySet())) {
            if (eid.startsWith(LanBridge.PREFIX)) {
                lan.sendJson(eid, BYE);
                lan.close(eid);
                continue;
            }
            try {
                client.sendPayload(eid, Payload.fromBytes(BYE));
            } catch (Exception ignored) {
            }
            client.disconnectFromEndpoint(eid);
        }
    }

    private void localLinkLost() {
        for (String eid : new ArrayList<>(endpointToDevice.keySet())) {
            if (eid.startsWith(LanBridge.PREFIX)) continue;
            try {
                client.sendPayload(eid, Payload.fromBytes(BYE));
            } catch (Exception ignored) {
            }
            main.postDelayed(() -> client.disconnectFromEndpoint(eid), 500);
            handleDisconnected(eid);
        }
        forceScan = false;
        advertising.setValue(false);
        discovering.setValue(false);
        starting.setValue(false);
        found.clear();
        publishPeers();
        updateService();
    }

    // ---- speed: while a big file is moving, Bluetooth / Wi-Fi scanning and advertising are switched off
    // (they share the same radio as the Wi-Fi Direct / hotspot link and eat into its speed).
    // Quick Share does the same. They come back 2 s after the last transfer ends.
    private static final long BIG_XFER = 2L * 1024 * 1024;
    private boolean quiet = false, quietAdv = false, quietDisc = false;
    private final Runnable resumeTask = () -> {
        // stay quiet for as long as a phone is connected (POINT_TO_POINT = one link, so advertising /
        // scanning is useless then and only steals radio time from the Wi-Fi Direct / hotspot link)
        if (activeXfer.isEmpty() && !nearbyLinked()) quietResume();
    };

    private void quietPause() {
        quiet = true;
        forceScan = false;
        // |= : a Re-scan while connected may have started the radios again - stop them once more
        quietAdv |= Boolean.TRUE.equals(advertising.getValue());
        quietDisc |= Boolean.TRUE.equals(discovering.getValue());
        try {
            if (quietAdv) client.stopAdvertising();
            if (quietDisc) client.stopDiscovery();
        } catch (Exception e) {
            Log.w(TAG, "quietPause: " + e);
        }
        // keep the state honest, so a later start (Re-scan, Connect tab) really starts again
        advertising.setValue(false);
        discovering.setValue(false);
        starting.setValue(false);
    }

    private void quietResume() {
        if (!quiet) return;
        quiet = false;
        final boolean wasAdv = quietAdv, wasDisc = quietDisc;
        quietAdv = false;
        quietDisc = false;
        if (wasAdv && Prefs.visible(ctx)) startAdvertising();
        if (wasDisc) startDiscovery();
    }

    private int discoverRetries = 0;
    /**
     * true after the user tapped Re-scan while a phone is connected: the search then runs even though a link
     * exists (otherwise Re-scan did nothing while connected). Reset whenever the search is stopped / paused.
     */
    private boolean forceScan = false;
    /** A link is up and the user did not ask for a search: scanning stays off so the fast link keeps the radio. */
    private boolean linkBlocksScan() {
        return nearbyLinked() && !forceScan;
    }

    /** deviceId -> order in which it was first seen: the list keeps its order, rows never jump around. */
    private final Map<String, Integer> seenOrder = new HashMap<>();
    private int seenSeq = 0;

    private int orderOf(String deviceId) {
        Integer o = seenOrder.get(deviceId);
        if (o == null) {
            o = seenSeq++;
            seenOrder.put(deviceId, o);
        }
        return o;
    }
    private final Runnable discoverTask = this::startDiscovery;
    private android.os.PowerManager.WakeLock wakeLock;

    /** deviceId of the chat currently on screen (no notification / unread for it). */
    public volatile String activeChat;

    private NearbyManager(Context c) {
        ctx = c;
        client = Nearby.getConnectionsClient(c);
        db = AppDb.get(c);
        peers.setValue(new ArrayList<>());
        connected.setValue(new HashSet<>());
        lan = new LanBridge(c, lanListener);
        lan.setVisible(Prefs.visible(c));
        lan.start();
        p2p = new P2pLink(c, p2pHost);
        try {
            ContextCompat.registerReceiver(c, btReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (Exception e) {
            Log.w(TAG, "bt receiver: " + e);
        }
        AppDb.IO.execute(() -> {
            db.messages().failAllPending();
            dedupeChats();
            // half-received files of every earlier cancelled / failed transfer (also from older app versions);
            // nothing is moving yet at start-up, so every leftover is garbage
            AppDb.COPY.execute(() -> Leftovers.clean(ctx));
        });
    }

    private static String key(String n) {
        return n == null ? "" : n.trim().toLowerCase(Locale.ROOT);
    }

    /** IO thread. Merges chats that belong to the same phone (same name, different id). */
    private void dedupeChats() {
        Map<String, List<ChatEntity>> groups = new LinkedHashMap<>();
        for (ChatEntity c : db.chats().allNow()) {
            String k = key(c.remoteName != null ? c.remoteName : c.name);
            if (k.isEmpty()) continue;
            groups.computeIfAbsent(k, x -> new ArrayList<>()).add(c);
        }
        for (List<ChatEntity> g : groups.values()) {
            if (g.size() < 2) continue;
            ChatEntity keep = g.get(0);
            for (ChatEntity c : g) if (c.lastTime > keep.lastTime) keep = c;
            int unread = 0;
            for (ChatEntity c : g) {
                unread += c.unread;
                if (c != keep) {
                    db.messages().moveAll(c.deviceId, keep.deviceId);
                    db.chats().delete(c.deviceId);
                }
            }
            db.chats().setLast(keep.deviceId, keep.lastMessage, keep.lastTime, unread);
        }
    }

    // ------------------------------------------------------------------ discovery / advertising

    private String localEndpointName() {
        String n = Prefs.myName(ctx).replace("|", " ").trim();
        if (n.length() > 32) n = n.substring(0, 32);
        n = fitBytes(n, 56);
        if (n.isEmpty()) n = "Android";
        return Prefs.deviceId(ctx) + "|" + n;
    }

    /** Cuts [s] so its UTF-8 form is at most [max] bytes (Nearby rejects endpoint names over ~130 bytes). */
    private static String fitBytes(String s, int max) {
        while (!s.isEmpty() && s.getBytes(StandardCharsets.UTF_8).length > max) {
            int cut = s.length() - 1;
            if (cut > 0 && Character.isLowSurrogate(s.charAt(cut))) cut--;
            s = s.substring(0, cut);
        }
        return s.trim();
    }

    private Peer parse(String endpointId, String raw) {
        String qr = null;
        int q = raw.lastIndexOf("|qr:");
        if (q > 0) {
            qr = raw.substring(q + 4);
            raw = raw.substring(0, q);
        }
        int i = raw.indexOf('|');
        if (i > 0) return new Peer(endpointId, raw.substring(0, i), raw.substring(i + 1), false, qr);
        return new Peer(endpointId, "x" + raw.hashCode(), raw, false, qr);
    }

    // ------------------------------------------------------------------ QR connect
    // Phone A opens "Share using QR code": a random token is shown in the code and A advertises.
    // Phone B scans it, finds A, and asks to connect with that token. A sees the right token and accepts by
    // itself - no "Accept / Decline" step, the connection is made at once.

    private static final long QR_VALID_MS = 3 * 60 * 1000L, QR_WAIT_MS = 30 * 1000L;
    private String qrToken;                 // token in the QR shown on this phone (null = none open)
    private long qrTokenAt;
    private boolean qrForcedAdv;            // advertising was started only for the QR (phone is set to hidden)
    private String qrTargetDev, qrTargetToken;   // the phone whose QR I just scanned
    private String qrLastDev, qrLastToken;          // kept so a failed attempt can be retried by itself
    private int qrRetries = 0;
    private final Set<String> qrOutEndpoints = new HashSet<>();
    private final Set<String> qrInEndpoints = new HashSet<>();
    /** device id of a phone I connected to by scanning its QR (consume, then set to null). */
    public final MutableLiveData<String> qrOutgoing = new MutableLiveData<>();
    /** device id of a phone that connected to me by scanning my QR. */
    public final MutableLiveData<String> qrIncoming = new MutableLiveData<>();

    /** QR sheet opened: returns the text to put in the code. */
    public String beginQr() {
        byte[] b = new byte[6];
        new java.security.SecureRandom().nextBytes(b);
        qrToken = android.util.Base64.encodeToString(b,
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        qrTokenAt = SystemClock.elapsedRealtime();
        if (!Boolean.TRUE.equals(advertising.getValue()) && PermissionHelper.hasEssential(ctx)
                && !PermissionHelper.bluetoothOff(ctx)) {
            qrForcedAdv = !Prefs.visible(ctx);
            startAdvertising();
        } else {
            qrForcedAdv = false;
        }
        return "quickchat://c/" + Prefs.deviceId(ctx) + "/" + qrToken;
    }

    /** QR sheet closed. */
    public void endQr() {
        qrToken = null;
        if (qrForcedAdv && !Prefs.visible(ctx)) stopAdvertising();
        qrForcedAdv = false;
    }

    /** I scanned a QR code: connect to that phone as soon as it is found (or right now if already found). */
    public void connectByQr(String deviceId, String token) {
        if (deviceToEndpoint.containsKey(deviceId)) {
            qrOutgoing.setValue(deviceId);
            return;
        }
        if (hotspotBlocked()) return;
        qrTargetDev = deviceId;
        qrTargetToken = token;
        qrLastDev = deviceId;
        qrLastToken = token;
        qrRetries = 0;
        main.removeCallbacks(qrTimeout);
        main.postDelayed(qrTimeout, QR_WAIT_MS);
        main.removeCallbacks(qrNudge);
        main.postDelayed(qrNudge, 4000);
        for (Peer p : new ArrayList<>(found.values())) {
            if (p.deviceId.equals(deviceId)) {
                fireQr(p);
                return;
            }
        }
    }

    /**
     * Bluetooth scanning sometimes gets "stuck" and never reports the phone. While the QR phone is still not
     * found, restart the search every few seconds instead of waiting for the whole timeout.
     */
    private final Runnable qrNudge = new Runnable() {
        @Override
        public void run() {
            if (qrTargetDev == null) return;
            main.removeCallbacks(discoverTask);
            client.stopDiscovery();
            discovering.setValue(false);
            main.postDelayed(discoverTask, 350);
            main.postDelayed(this, 6000);
        }
    };

    /** The attempt failed (stale endpoint, timeout, radio busy): search again and retry, up to 3 times. */
    private void qrRetry(String endpointId) {
        if (qrLastDev == null) return;
        if (qrRetries >= 3) {
            qrLastDev = null;
            qrLastToken = null;
            toast(connectFailText("Couldn't connect. Keep the other phone's QR code open and try again."));
            return;
        }
        qrRetries++;
        found.remove(endpointId);       // that endpoint id may be stale: wait for a fresh one
        publishPeers();
        qrTargetDev = qrLastDev;
        qrTargetToken = qrLastToken;
        main.removeCallbacks(qrTimeout);
        main.postDelayed(qrTimeout, QR_WAIT_MS);
        main.removeCallbacks(qrNudge);
        main.removeCallbacks(discoverTask);
        client.stopDiscovery();
        discovering.setValue(false);
        main.postDelayed(discoverTask, 500);
        main.postDelayed(qrNudge, 6000);
    }

    private final Runnable qrTimeout = () -> {
        if (qrTargetDev == null) return;
        main.removeCallbacks(qrNudge);
        qrLastDev = null;
        qrLastToken = null;
        qrTargetDev = null;
        qrTargetToken = null;
        toast(connectFailText("Couldn't find that phone. Keep its QR code open and try again."));
    };

    private void fireQr(Peer p) {
        String t = qrTargetToken;
        qrTargetDev = null;
        qrTargetToken = null;
        main.removeCallbacks(qrTimeout);
        main.removeCallbacks(qrNudge);
        qrOutEndpoints.add(p.endpointId);
        requestConnection(p, t);
    }

    public static final String HOTSPOT_MSG = "Hotspot is on. Turn off your hotspot first, then connect.";

    /**
     * Hotspot on (and no link yet): the connection cannot be made / will be very slow. Tells the user clearly
     * and returns true so the caller stops. Never triggers while connected (Nearby may use its own hotspot then).
     */
    public boolean hotspotBlocked() {
        if (nearbyLinked() || !PermissionHelper.hotspotOn(ctx)) return false;
        error.setValue(HOTSPOT_MSG);
        main.post(() -> Toast.makeText(ctx, HOTSPOT_MSG, Toast.LENGTH_LONG).show());
        return true;
    }

    /** Text for a failed connect: the hotspot reason when that is the cause, else the plain reason. */
    private String connectFailText(String detail) {
        if (!nearbyLinked() && PermissionHelper.hotspotOn(ctx)) return HOTSPOT_MSG;
        return detail + " If a hotspot is on, turn it off on both phones and try again.";
    }

    /** Sets a boolean option on a Nearby builder only if this Play services version has it. */
    private static void opt(Object builder, String method, boolean v) {
        try {
            builder.getClass().getMethod(method, boolean.class).invoke(builder, v);
        } catch (Throwable ignored) {
        }
    }

    /** Search options: full-power scan = the phone is found / reacts faster (setLowPower only if this version has it). */
    private static DiscoveryOptions discoveryOpts() {
        DiscoveryOptions.Builder dob = new DiscoveryOptions.Builder().setStrategy(STRATEGY);
        opt(dob, "setLowPower", false);
        return dob.build();
    }

    private static int code(Exception e) {
        return e instanceof ApiException ? ((ApiException) e).getStatusCode() : -1;
    }

    private int advRetries = 0;
    private final Runnable advTask = () -> {
        if (Prefs.visible(ctx) || qrToken != null) startAdvertising();
    };

    public void startAdvertising() {
        if (Boolean.TRUE.equals(advertising.getValue())) return;
        if (nearbyLinked()) {
            // already connected: radios stay quiet so the Wi-Fi Direct / hotspot link gets all of them
            quiet = true;
            quietAdv = true;
            return;
        }
        AdvertisingOptions.Builder ab = new AdvertisingOptions.Builder().setStrategy(STRATEGY)
                .setConnectionType(ConnectionType.DISRUPTIVE).setLowPower(false);
        opt(ab, "setAutoUpgradeBandwidth", false);   // always move to the fastest link
        opt(ab, "setDisruptiveUpgrade", true);      // allowed to leave the router for Wi-Fi Direct / hotspot
        client.startAdvertising(localEndpointName(), SERVICE_ID, lifecycle, ab.build())
                .addOnSuccessListener(v -> {
                    advRetries = 0;
                    advertising.setValue(true);
                    lan.setVisible(true);
                    updateService();
                })
                .addOnFailureListener(e -> {
                    if (code(e) == ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING) {
                        advertising.setValue(true);
                    } else if (advRetries < 4) {
                        // radios / Play services are often not ready yet - retry quietly with a growing pause
                        advRetries++;
                        client.stopAdvertising();
                        main.removeCallbacks(advTask);
                        main.postDelayed(advTask, 1200L * advRetries);
                    } else {
                        advRetries = 0;
                        int c = code(e);
                        error.setValue("Visibility error " + c + " (" + ConnectionsStatusCodes.getStatusCodeString(c) + ")");
                    }
                });
    }

    public void stopAdvertising() {
        main.removeCallbacks(advTask);
        advRetries = 0;
        client.stopAdvertising();
        advertising.setValue(false);
        lan.setVisible(false);
        updateService();
    }

    /** Call after the user changes "Show my device as". */
    public void restartAdvertising() {
        if (Boolean.TRUE.equals(advertising.getValue())) {
            client.stopAdvertising();
            advertising.setValue(false);
            startAdvertising();
        }
    }

    // ---- stale list sweep: a phone that turns "Visible" off just stops advertising and Google often never
    // reports that as "lost". Every few seconds the search is restarted quietly; phones that are not reported
    // again twice in a row are removed from the list.
    private static final long SWEEP_MS = 9000L, SWEEP_CHECK_MS = 3500L;
    private Set<String> sweepSeen = null;
    private final Map<String, Integer> sweepMiss = new HashMap<>();
    private final Runnable sweepTask = new Runnable() {
        @Override
        public void run() {
            if (!Boolean.TRUE.equals(discovering.getValue()) || linkBlocksScan()) return;
            // no quiet sweep while a connect is being retried: Android limits BLE scan restarts (about 5 per 30 s)
            if (qrTargetDev == null && tapDev == null && !found.isEmpty()) {
                sweepSeen = new HashSet<>();
                client.stopDiscovery();
                main.postDelayed(() -> {
                    if (!Boolean.TRUE.equals(discovering.getValue()) || linkBlocksScan()) return;
                    client.startDiscovery(SERVICE_ID, discoveryCallback,
                            discoveryOpts())
                            .addOnFailureListener(e -> {
                                // the quiet restart failed: never stay in a fake "searching" state
                                if (code(e) == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING) return;
                                discovering.setValue(false);
                                main.removeCallbacks(discoverTask);
                                main.postDelayed(discoverTask, 1500);
                            });
                }, 300);
                main.postDelayed(sweepCheck, SWEEP_CHECK_MS);
            }
            main.postDelayed(this, SWEEP_MS + SWEEP_CHECK_MS);
        }
    };
    private final Runnable sweepCheck = () -> {
        Set<String> seen = sweepSeen;
        sweepSeen = null;
        if (seen == null || !Boolean.TRUE.equals(discovering.getValue())) return;
        boolean changed = false;
        for (String eid : new ArrayList<>(found.keySet())) {
            if (seen.contains(eid) || connecting.contains(eid)) {
                sweepMiss.remove(eid);
                continue;
            }
            int m = sweepMiss.containsKey(eid) ? sweepMiss.get(eid) + 1 : 1;
            if (m >= 2) {
                found.remove(eid);
                sweepMiss.remove(eid);
                changed = true;
            } else {
                sweepMiss.put(eid, m);
            }
        }
        if (changed) publishPeers();
    };

    private void stopSweep() {
        main.removeCallbacks(sweepTask);
        main.removeCallbacks(sweepCheck);
        sweepSeen = null;
        sweepMiss.clear();
    }

    public void startDiscovery() {
        if (Boolean.TRUE.equals(discovering.getValue())) return;
        if (linkBlocksScan()) {
            quiet = true;
            quietDisc = true;
            starting.setValue(false);
            return;
        }
        starting.setValue(true);
        client.startDiscovery(SERVICE_ID, discoveryCallback,
                        discoveryOpts())
                .addOnSuccessListener(v -> {
                    discoverRetries = 0;
                    starting.setValue(false);
                    discovering.setValue(true);
                    error.setValue(null);
                    updateService();
                    main.removeCallbacks(sweepTask);
                    main.postDelayed(sweepTask, SWEEP_MS);
                })
                .addOnFailureListener(e -> {
                    int c = code(e);
                    if (c == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING) {
                        starting.setValue(false);
                        discovering.setValue(true);
                    } else if (discoverRetries < 5) {
                        // radios / Play Services are often not ready on the first try - retry quietly
                        discoverRetries++;
                        client.stopDiscovery();
                        main.removeCallbacks(discoverTask);
                        main.postDelayed(discoverTask, 1200L * discoverRetries);
                    } else {
                        discoverRetries = 0;
                        starting.setValue(false);
                        error.setValue("Search error " + c + " (" + ConnectionsStatusCodes.getStatusCodeString(c)
                                + ")");
                    }
                });
    }

    public void stopDiscovery() {
        stopSweep();
        main.removeCallbacks(discoverTask);
        discoverRetries = 0;
        forceScan = false;
        client.stopDiscovery();
        discovering.setValue(false);
        starting.setValue(false);
        found.clear();
        publishPeers();
        updateService();
    }

    /** Stops the search but keeps the devices already found (until Re-scan is tapped). */
    public void pauseDiscovery() {
        if (qrTargetDev != null) return;   // still looking for the phone whose QR was scanned
        stopSweep();
        main.removeCallbacks(discoverTask);
        discoverRetries = 0;
        forceScan = false;
        client.stopDiscovery();
        discovering.setValue(false);
        starting.setValue(false);
        updateService();
    }

    /** Fresh search with an empty list (tab shown again): picks up phones that refreshed while we were away. */
    public void restartDiscovery() {
        stopSweep();
        main.removeCallbacks(discoverTask);
        discoverRetries = 0;
        forceScan = false;      // tab shown again while connected: the search stays stopped until Re-scan
        client.stopDiscovery();
        discovering.setValue(false);
        // searching animation keeps going through the short restart (no "Search is stopped" flash);
        // while connected nothing is started, so nothing is promised either
        starting.setValue(!nearbyLinked());
        found.clear();
        publishPeers();
        main.postDelayed(discoverTask, 300);
    }

    /** Restart scanning (and re-announce ourselves). */
    public void rescan() {
        stopSweep();
        discoverRetries = 0;
        forceScan = true;       // the user asked for it: search again even while a phone is connected
        client.stopDiscovery();
        discovering.setValue(false);
        starting.setValue(true);    // radar keeps running through the restart (no "Search is stopped" flash)
        found.clear();
        publishPeers();
        error.setValue(null);
        if (Prefs.visible(ctx)) {
            if (Boolean.TRUE.equals(advertising.getValue())) restartAdvertising();
            else startAdvertising();
        }
        main.removeCallbacks(discoverTask);
        main.postDelayed(discoverTask, 700);
    }

    private final EndpointDiscoveryCallback discoveryCallback = new EndpointDiscoveryCallback() {
        @Override
        public void onEndpointFound(String endpointId, DiscoveredEndpointInfo info) {
            Peer p = parse(endpointId, info.getEndpointName());
            if (p.deviceId.equals(Prefs.deviceId(ctx))) return;
            for (Iterator<Peer> it = found.values().iterator(); it.hasNext(); ) {
                if (it.next().deviceId.equals(p.deviceId)) it.remove();
            }
            orderOf(p.deviceId);
            found.put(endpointId, p);
            if (sweepSeen != null) sweepSeen.add(endpointId);
            sweepMiss.remove(endpointId);
            if (qrTargetDev != null && p.deviceId.equals(qrTargetDev)) fireQr(p);
            else if (tapDev != null && p.deviceId.equals(tapDev)) {
                publishPeers();
                fireTap(p);
                return;
            }
            publishPeers();
        }

        @Override
        public void onEndpointLost(String endpointId) {
            found.remove(endpointId);
            publishPeers();
        }
    };

    /**
     * The list the Connect tab shows: phones I am connected to first (flagged {@link Peer#connected}, they stay
     * listed even while the search is stopped), then the other phones found. Both parts keep a fixed order
     * (first seen first), so a restarted search never shuffles the rows.
     */
    private void publishPeers() {
        List<Peer> conn = new ArrayList<>();
        for (Map.Entry<String, String> e : deviceToEndpoint.entrySet()) {
            String dev = e.getKey();
            String n = names.get(dev);
            if (n == null) {
                for (Peer p : found.values()) {
                    if (p.deviceId.equals(dev)) {
                        n = p.name;
                        break;
                    }
                }
            }
            conn.add(new Peer(e.getValue(), dev, n == null ? "Unknown device" : n, false, null, true));
        }
        List<Peer> others = new ArrayList<>();
        for (Peer p : found.values()) {
            if (deviceToEndpoint.containsKey(p.deviceId)) continue;   // already listed as connected
            others.add(new Peer(p.endpointId, p.deviceId, p.name, connecting.contains(p.endpointId)));
        }
        long nowRt = SystemClock.elapsedRealtime();
        for (Map.Entry<String, Desk> e : lanDesk.entrySet()) {          // desktops on the same Wi-Fi
            String id = e.getKey();
            if (deviceToEndpoint.containsKey(id)) continue;             // already listed as connected
            Long w = wantedAt.get(id);
            others.add(new Peer(LanBridge.PREFIX + id, id, e.getValue().name, w != null && nowRt - w < 20000));
        }
        java.util.Comparator<Peer> byOrder = (a, b) -> Integer.compare(orderOf(a.deviceId), orderOf(b.deviceId));
        Collections.sort(conn, byOrder);
        Collections.sort(others, byOrder);
        List<Peer> l = new ArrayList<>(conn);
        l.addAll(others);
        peers.setValue(l);
    }

    private void publishConnected() {
        Set<String> ids = new HashSet<>(deviceToEndpoint.keySet());
        connectedIds = ids;
        connected.setValue(new HashSet<>(connectedIds));
        setLocks(!connectedIds.isEmpty());
        publishPeers();     // the Connected / Others sections change together with the connection
    }

    /**
     * Keeps the CPU awake while connected (needed for big files). No Wi-Fi lock on purpose: the fast link
     * (Wi-Fi Direct / hotspot) is managed by Google Play services, and a lock on the normal Wi-Fi
     * interface can only get in its way.
     */
    private void setLocks(boolean on) {
        try {
            if (on) {
                if (wakeLock == null) {
                    android.os.PowerManager pm = (android.os.PowerManager)
                            ctx.getSystemService(Context.POWER_SERVICE);
                    wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "quickchat:cpu");
                    wakeLock.setReferenceCounted(false);
                }
                if (!wakeLock.isHeld()) wakeLock.acquire(6 * 60 * 60 * 1000L);
            } else {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            }
        } catch (Exception e) {
            Log.w(TAG, "locks: " + e);
        }
    }

    public boolean isConnected(String deviceId) {
        return deviceToEndpoint.containsKey(deviceId);
    }

    // ------------------------------------------------------------------ connection

    public void requestConnection(Peer p) {
        tapTries = 0;                       // a fresh tap: new retry budget
        clearTapRetry();
        requestConnection(p, null);
    }

    // ---- reliability of a tapped "connect": an endpoint id can go stale (the other phone restarted its
    // advertising, our own search restarted) or the request can get lost in the radio. Instead of failing
    // or hanging, the request is watched, cancelled if unanswered, and re-sent to the fresh endpoint.
    private static final long REQ_WATCHDOG_MS = 8000L, TAP_RETRY_WAIT_MS = 10000L;
    private static final int TAP_RETRIES = 3;
    private final Map<String, Runnable> reqWatch = new HashMap<>();
    private String tapDev, tapStale;        // phone being retried / its old (stale) endpoint id
    private int tapTries = 0;

    private void cancelReqWatch(String eid) {
        Runnable r = reqWatch.remove(eid);
        if (r != null) main.removeCallbacks(r);
    }

    private void clearTapRetry() {
        main.removeCallbacks(tapTimeout);
        if (tapStale != null && connecting.remove(tapStale)) publishPeers();
        tapDev = null;
        tapStale = null;
    }

    private final Runnable tapTimeout = () -> {
        if (tapDev == null) return;
        clearTapRetry();
        toast(connectFailText("Couldn't reach that phone. Keep it open on the Connect tab and try again."));
    };

    /** The request failed, timed out or the handshake broke: search again and re-send to the fresh endpoint. */
    private void requestFailed(Peer p, String why) {
        String eid = p.endpointId;
        cancelReqWatch(eid);
        connecting.remove(eid);
        outgoing.remove(eid);
        if (qrOutEndpoints.remove(eid)) {
            publishPeers();
            qrRetry(eid);
            return;
        }
        if (tapTries < TAP_RETRIES && !nearbyLinked()) {
            tapTries++;
            tapDev = p.deviceId;
            tapStale = eid;
            connecting.add(eid);                 // the row keeps saying "Connecting..." while we retry
            publishPeers();
            main.removeCallbacks(tapTimeout);
            main.postDelayed(tapTimeout, TAP_RETRY_WAIT_MS);
            main.removeCallbacks(discoverTask);
            client.stopDiscovery();
            discovering.setValue(false);
            main.postDelayed(discoverTask, 250);
            return;
        }
        publishPeers();
        toast(connectFailText("Couldn't connect" + (why == null ? "" : ": " + why) + "."));
    }

    private void fireTap(Peer p) {
        String stale = tapStale;
        main.removeCallbacks(tapTimeout);
        tapDev = null;
        tapStale = null;
        if (stale != null) connecting.remove(stale);
        requestConnection(p, null);
    }

    private void requestConnection(Peer p, String qrTokenOrNull) {
        if (p.endpointId.startsWith(LanBridge.PREFIX)) {      // a desktop (Wi-Fi), not a Nearby phone
            requestDesktop(p);
            return;
        }
        if (connecting.contains(p.endpointId)) return;
        if (hotspotBlocked()) {
            qrOutEndpoints.remove(p.endpointId);
            return;
        }
        connecting.add(p.endpointId);
        outgoing.add(p.endpointId);
        publishPeers();
        String me = qrTokenOrNull == null ? localEndpointName() : localEndpointName() + "|qr:" + qrTokenOrNull;
        ConnectionOptions.Builder cb = new ConnectionOptions.Builder().setConnectionType(ConnectionType.DISRUPTIVE)
                .setLowPower(false);
        opt(cb, "setAutoUpgradeBandwidth", false);
        opt(cb, "setDisruptiveUpgrade", true);
        client.requestConnection(me, p.endpointId, lifecycle, cb.build())
                .addOnFailureListener(e -> {
                    cancelReqWatch(p.endpointId);
                    if (code(e) == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) {
                        connecting.remove(p.endpointId);
                        outgoing.remove(p.endpointId);
                        qrOutEndpoints.remove(p.endpointId);
                        publishPeers();
                        return;
                    }
                    requestFailed(p, e.getMessage());
                });
        // watchdog: no answer from the other phone at all -> cancel this request and retry on a fresh endpoint
        cancelReqWatch(p.endpointId);
        final String weid = p.endpointId;
        Runnable w = () -> {
            reqWatch.remove(weid);
            if (!connecting.contains(weid) || initiated.containsKey(weid)) return;
            Log.w(TAG, "connect request unanswered: " + weid);
            client.disconnectFromEndpoint(weid);     // drops the unanswered request
            requestFailed(p, null);
        };
        reqWatch.put(weid, w);
        main.postDelayed(w, REQ_WATCHDOG_MS);
    }

    public void respond(PendingConn pc, boolean accept) {
        if (pc.endpointId.startsWith(LanBridge.PREFIX)) {
            lanRespond(pc, accept);
        } else if (accept) {
            client.acceptConnection(pc.endpointId, payloadCallback)
                    .addOnFailureListener(e -> toast("Accept failed: " + e.getMessage()));
        } else {
            client.rejectConnection(pc.endpointId);
        }
        RequestUi.cancel(ctx, pc.endpointId);
        PendingConn cur = pending.getValue();
        if (cur == null || cur.endpointId.equals(pc.endpointId)) pending.setValue(null);
        showNext();
    }

    /** Accept / Decline from the notification buttons (works for the shown request and queued ones). */
    public void respondTo(String endpointId, boolean accept) {
        PendingConn p = pending.getValue();
        if (p != null && p.endpointId.equals(endpointId)) {
            respond(p, accept);
            return;
        }
        for (Iterator<PendingConn> it = queue.iterator(); it.hasNext(); ) {
            PendingConn q = it.next();
            if (q.endpointId.equals(endpointId)) {
                it.remove();
                respond(q, accept);
                return;
            }
        }
        RequestUi.cancel(ctx, endpointId);
    }

    /** The other phone cancelled / went away before we answered. */
    private void dropRequest(String endpointId) {
        RequestUi.cancel(ctx, endpointId);
        queue.removeIf(q -> q.endpointId.equals(endpointId));
        PendingConn p = pending.getValue();
        if (p != null && p.endpointId.equals(endpointId)) {
            pending.setValue(null);
            showNext();
        }
    }

    private void showNext() {
        if (pending.getValue() == null && !queue.isEmpty()) {
            PendingConn n = queue.poll();
            pending.setValue(n);
            try {
                RequestUi.show(ctx, n);
            } catch (Exception e) {
                Log.w(TAG, "request ui: " + e);
            }
        }
    }

    public void disconnect(String deviceId) {
        String eid = deviceToEndpoint.get(deviceId);
        if (eid == null) return;
        if (eid.startsWith(LanBridge.PREFIX)) lan.close(eid);
        else client.disconnectFromEndpoint(eid);
        handleDisconnected(eid);
    }

    private final ConnectionLifecycleCallback lifecycle = new ConnectionLifecycleCallback() {
        @Override
        public void onConnectionInitiated(String endpointId, ConnectionInfo info) {
            Peer p = parse(endpointId, info.getEndpointName());
            initiated.put(endpointId, p);
            names.put(p.deviceId, p.name);
            cancelReqWatch(endpointId);
            // The other phone pressed connect: this phone shows "Connecting..." for it at once, so nobody
            // presses connect on this side too (two requests at the same moment end in an error)
            connecting.add(endpointId);
            boolean qrIn = info.isIncomingConnection() && p.qr != null && qrToken != null
                    && qrToken.equals(p.qr) && SystemClock.elapsedRealtime() - qrTokenAt < QR_VALID_MS;
            if (qrIn) qrInEndpoints.add(endpointId);
            // FASTEST PATH: accept / show the Accept sheet before any list bookkeeping
            if (!info.isIncomingConnection() || outgoing.contains(endpointId) || qrIn) {
                // we tapped the device ourselves, or it scanned our QR code -> auto accept
                client.acceptConnection(endpointId, payloadCallback);
            } else {
                queue.add(new PendingConn(endpointId, p.name, info.getAuthenticationDigits()));
                showNext();
            }
            // bookkeeping (after the screen is already coming up)
            // same phone reconnecting: drop the stale connection so it is never listed twice
            String old = deviceToEndpoint.get(p.deviceId);
            if (old != null && !old.equals(endpointId)) {
                client.disconnectFromEndpoint(old);
                endpointToDevice.remove(old);
                deviceToEndpoint.remove(p.deviceId);
                publishConnected();
            }
            if (!found.containsKey(endpointId)) {
                found.put(endpointId, p);
                tempFound.add(endpointId);
            }
            publishPeers();
        }

        @Override
        public void onConnectionResult(String endpointId, ConnectionResolution result) {
            Peer p = initiated.remove(endpointId);
            cancelReqWatch(endpointId);
            connecting.remove(endpointId);
            boolean wasOut = outgoing.remove(endpointId);
            if (tempFound.remove(endpointId)) found.remove(endpointId);
            if (result.getStatus().isSuccess() && p != null) {
                deviceToEndpoint.put(p.deviceId, endpointId);
                endpointToDevice.put(endpointId, p.deviceId);
                // FASTEST PATH: the Wi-Fi Direct file link starts before any other bookkeeping of this callback
                // (POINT_TO_POINT = one link: stop advertising / scanning so nothing shares the radio with it)
                p2pSwaps.remove(p.deviceId);
                quietPause();
                scheduleP2p(p.deviceId, endpointId);
                alive(endpointId);
                startHeartbeat();
                qrRetries = 0;
                qrLastDev = null;
                qrLastToken = null;
                publishConnected();
                ensureChat(p.deviceId, p.name);
                updateService();
                if (qrOutEndpoints.remove(endpointId)) qrOutgoing.setValue(p.deviceId);
                if (qrInEndpoints.remove(endpointId)) qrIncoming.setValue(p.deviceId);
                // tell the other phone about messages I read while we were not connected
                final String devId = p.deviceId;
                main.postDelayed(() -> AppDb.IO.execute(() -> flushReadsNow(devId, true)), 1200);
                main.postDelayed(() -> AppDb.IO.execute(() -> flushReadsNow(devId, true)), 5000);
                // send my profile photo (twice: the other side may not be ready for the first one yet)
                main.postDelayed(() -> {
                    if (endpointToDevice.containsKey(endpointId)) sendMyPhoto(endpointId);
                }, 600);
                main.postDelayed(() -> {
                    if (endpointToDevice.containsKey(endpointId)) sendMyPhoto(endpointId);
                }, 3000);
            } else if (result.getStatus().isSuccess()) {
                // connected but we lost track of who it is: close it, a link nobody owns only wastes the radio
                client.disconnectFromEndpoint(endpointId);
            } else {
                boolean wasQr = qrOutEndpoints.remove(endpointId);
                qrInEndpoints.remove(endpointId);
                dropRequest(endpointId);
                int c = result.getStatus().getStatusCode();
                if (wasQr && c != ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED) {
                    qrRetry(endpointId);      // try again by itself, no error shown yet
                } else if (!wasQr && wasOut && p != null && c != ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED) {
                    requestFailed(p, null);   // tapped connect broke half way: retry by itself
                } else {
                    toast(c == ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED
                            ? "Connection rejected" : connectFailText("Connection failed."));
                }
            }
            publishPeers();
        }

        /** The link got faster / slower (Bluetooth -> Wi-Fi LAN -> Wi-Fi Direct / hotspot). */
        @Override
        public void onBandwidthChanged(String endpointId, BandwidthInfo info) {
            int q = info.getQuality();
            Log.i(TAG, "link quality " + q + " for " + endpointId);
            main.post(() -> {
                linkQuality.setValue(q);
                // fast link is up: switch off scanning / advertising now so nothing shares its radio
                if (q >= BandwidthInfo.Quality.MEDIUM && endpointToDevice.containsKey(endpointId)) quietPause();
            });
        }

        @Override
        public void onDisconnected(String endpointId) {
            handleDisconnected(endpointId);
        }
    };

    /**
     * If the link is still slow (Bluetooth / Wi-Fi LAN) a few seconds after connecting, ask Google Play services
     * once more to move it to Wi-Fi Direct / hotspot. Looked up by name so an older Play services build that
     * lacks the call simply skips this.
     */
    private void nudgeUpgrade(String endpointId) {
        main.post(() -> upgradeCheck(endpointId, false));                       // right now, no waiting
        main.postDelayed(() -> upgradeCheck(endpointId, false), 700);
        main.postDelayed(() -> upgradeCheck(endpointId, false), 2000);
        main.postDelayed(() -> upgradeCheck(endpointId, false), 4000);
        main.postDelayed(() -> upgradeCheck(endpointId, true), 8000);
        main.postDelayed(() -> upgradeCheck(endpointId, false), 14000);
        main.postDelayed(() -> upgradeCheck(endpointId, false), 22000);
    }

    private void upgradeCheck(String endpointId, boolean last) {
        if (!endpointToDevice.containsKey(endpointId)) return;
        Integer q = linkQuality.getValue();
        if (q != null && q >= BandwidthInfo.Quality.HIGH) return;
        try {
            ConnectionsClient.class.getMethod("initiateBandwidthUpgrade", String.class).invoke(client, endpointId);
        } catch (Throwable t) {
            Log.i(TAG, "bandwidth upgrade nudge skipped: " + t);
        }
        if (!last) return;
        // still slow after 8 s: say why, so it can be fixed
        if (PermissionHelper.wifiOff(ctx)) {
            toast("Slow link. Turn on Wi-Fi on both phones for full speed.");
        } else {
            toast("Slow link. For full speed keep Wi-Fi and Location on, and turn off hotspot, on both phones.");
        }
    }

    private void handleDisconnected(String endpointId) {
        dropRequest(endpointId);
        boolean wasTemp = tempFound.remove(endpointId);
        boolean wasConnecting = connecting.remove(endpointId);
        if (wasTemp) found.remove(endpointId);
        if (wasTemp || wasConnecting) publishPeers();
        lastSeen.remove(endpointId);
        pingFails.remove(endpointId);
        String dev = endpointToDevice.remove(endpointId);
        if (dev != null && !endpointId.startsWith(LanBridge.PREFIX)) {
            p2p.stop();                                   // the Wi-Fi Direct file link belongs to this Nearby link
            lan.close(P2P_PREFIX + dev);
        }
        boolean anyLan = false;
        for (String e : endpointToDevice.keySet()) if (e.startsWith(LanBridge.PREFIX)) anyLan = true;
        lanLock(anyLan || nearbyLinked() && lan.hasConn(P2P_PREFIX + (dev == null ? "" : dev)));
        if (!nearbyLinked()) {
            linkQuality.setValue(0);
            activeXfer.clear();
            main.removeCallbacks(resumeTask);
            main.postDelayed(resumeTask, 800);
        }
        if (dev != null) {
            deviceToEndpoint.remove(dev);
            folderLinkLost(dev);
            publishConnected();
            AppDb.IO.execute(() -> {
                // files that were still coming in when the link broke will never finish: delete their
                // half-written temp files and forget them in memory
                List<Long> dead = db.messages().activeIncomingPayloadIds(dev);
                if (dead != null) {
                    for (Long pid : dead) {
                        Payload partial = filePayloads.remove(pid);
                        activeXfer.remove(pid);
                        lastPct.remove(pid);
                        lastUpdate.remove(pid);
                        Long mid = payloadToMsg.remove(pid);
                        if (mid != null) liveProgress.remove(mid);
                        completed.remove(pid);
                        if (partial != null) AppDb.COPY.execute(() -> discardPartial(partial));
                    }
                }
                db.messages().failPending(dev);
                updateSharing();
                AppDb.COPY.execute(() -> Leftovers.clean(ctx));   // also catches temp files Nearby kept for them
            });
        }
        publishPeers();
        updateService();
    }

    private boolean serviceNeeded() {
        return Boolean.TRUE.equals(discovering.getValue())
                || Boolean.TRUE.equals(advertising.getValue())
                || !deviceToEndpoint.isEmpty();
    }

    private final Runnable serviceTask = () -> {
        boolean need = serviceNeeded();
        try {
            Intent i = new Intent(ctx, NearbyService.class);
            if (need && !NearbyService.running) ContextCompat.startForegroundService(ctx, i);
            else if (!need && NearbyService.running) ctx.stopService(i);
        } catch (Exception e) {
            // e.g. Android 12+ does not allow starting a foreground service from the background: not fatal
            Log.w(TAG, "service: " + e);
        }
    };

    /**
     * Start at once, stop only after 2.5 s of not being needed. Start -> stop -> start in quick succession
     * (scan restarts, reconnects) is what made Android kill the app with "did not call startForeground".
     */
    private void updateService() {
        main.removeCallbacks(serviceTask);
        main.postDelayed(serviceTask, serviceNeeded() ? 0 : 2500);
    }

    private void sendMyPhoto(String eid) {
        AppDb.IO.execute(() -> {
            try {
                sendRaw(eid, PeerPhotos.myPayload(ctx));
            } catch (Exception ignored) {
            }
        });
    }

    /** My profile photo changed or was removed: tell everyone connected right now. */
    public void broadcastMyPhoto() {
        main.post(() -> {
            for (String eid : new ArrayList<>(endpointToDevice.keySet())) sendMyPhoto(eid);
        });
    }

    private void ensureChat(String deviceId, String name) {
        AppDb.IO.execute(() -> {
            ChatEntity ex = db.chats().get(deviceId);
            if (ex != null) {
                if (!name.equals(ex.remoteName)) db.chats().setRemoteName(deviceId, name);
                // the name the user never changed follows the name the other device shows now (e.g. a desktop
                // that was renamed); a name the user typed in the Chats tab is left alone
                String cur = ex.name == null ? "" : ex.name.trim();
                String old = ex.remoteName == null ? "" : ex.remoteName.trim();
                boolean untouched = cur.isEmpty() || "Unknown device".equals(cur) || cur.equals(old);
                if (untouched && !name.trim().isEmpty() && !name.equals(ex.name)) db.chats().rename(deviceId, name);
                return;
            }
            // Same phone that came back with a new id (reinstall / data clear)? merge into one chat.
            List<ChatEntity> same = new ArrayList<>();
            for (ChatEntity c : db.chats().allNow()) {
                if (connectedIds.contains(c.deviceId)) continue;
                String rn = c.remoteName != null ? c.remoteName : c.name;
                if (key(rn).equals(key(name)) || key(c.name).equals(key(name))) same.add(c);
            }
            ChatEntity n = new ChatEntity();
            n.deviceId = deviceId;
            n.remoteName = name;
            n.name = name;
            n.lastMessage = "";
            n.lastTime = System.currentTimeMillis();
            if (!same.isEmpty()) {
                ChatEntity base = same.get(0);
                int unread = 0;
                for (ChatEntity c : same) {
                    if (c.lastTime > base.lastTime) base = c;
                    unread += c.unread;
                }
                n.name = base.name;
                n.lastMessage = base.lastMessage;
                n.lastTime = base.lastTime;
                n.unread = unread;
                db.chats().insert(n);
                for (ChatEntity c : same) {
                    db.messages().moveAll(c.deviceId, deviceId);
                    db.chats().delete(c.deviceId);
                }
            } else {
                db.chats().insert(n);
            }
        });
    }

    /** IO thread only. */
    private void touch(String dev, String last, long time, int inc) {
        if (last != null && last.length() > 200) last = last.substring(0, 200);   // list preview only
        if (db.chats().get(dev) == null) {
            ChatEntity c = new ChatEntity();
            c.deviceId = dev;
            c.name = names.containsKey(dev) ? names.get(dev) : "Unknown device";
            c.lastMessage = last;
            c.lastTime = time;
            c.unread = inc;
            db.chats().insert(c);
        } else {
            db.chats().touch(dev, last, time, inc);
        }
    }

    // ------------------------------------------------------------------ sending

    private long lastStamp = 0;

    /** Strictly increasing timestamp: files sent together stay in the order they were chosen. */
    private synchronized long nextStamp() {
        lastStamp = Math.max(System.currentTimeMillis(), lastStamp + 1);
        return lastStamp;
    }

    private MessageEntity newMsg(String dev, boolean incoming, int type) {
        MessageEntity m = new MessageEntity();
        m.deviceId = dev;
        m.incoming = incoming;
        m.type = type;
        m.time = System.currentTimeMillis();
        m.uid = UUID.randomUUID().toString();
        return m;
    }

    public boolean sendText(String dev, String text) {
        String eid = deviceToEndpoint.get(dev);
        if (eid == null) {
            toast("Not connected");
            return false;
        }
        final MessageEntity m = newMsg(dev, false, MessageEntity.TEXT);
        m.text = text;
        m.status = MessageEntity.DONE;
        m.progress = 100;
        try {
            JSONObject j = new JSONObject();
            j.put("t", "text");
            j.put("text", text);
            j.put("uid", m.uid);
            byte[] bytes = j.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 30000) {   // Nearby Connections allows max 32 KB per text payload
                toast("Message too long - send it as a file instead");
                return false;
            }
            if (eid.startsWith(LanBridge.PREFIX)) {
                lan.sendJson(eid, bytes);
            } else {
                client.sendPayload(eid, Payload.fromBytes(bytes)).addOnFailureListener(e ->
                        AppDb.IO.execute(() -> {
                            if (m.id > 0) db.messages().finish(m.id, MessageEntity.FAILED, 0, null);
                        }));
            }
        } catch (JSONException e) {
            return false;
        }
        AppDb.IO.execute(() -> {
            m.id = db.messages().insert(m);
            touch(dev, text, m.time, 0);
        });
        return true;
    }

    public void sendFile(String dev, Uri uri, boolean voice) {
        sendFile(dev, uri, voice, null);
    }

    /**
     * @param caption text sent together with the file (may be null / empty)
     */
    public void sendFile(String dev, Uri uri, boolean voice, String caption) {
        String eid = deviceToEndpoint.get(dev);
        if (eid == null) {
            toast("Not connected");
            return;
        }
        // taken here (not in the copy thread) so several files keep the order they were picked in
        final long stamp = nextStamp();
        AppDb.COPY.execute(() -> {
            try {
                String name = "file";
                long size = 0;
                String mime = null;
                if ("file".equals(uri.getScheme())) {
                    File f = new File(uri.getPath());
                    name = f.getName();
                    size = f.length();
                    if (voice) mime = "audio/mp4";
                } else {
                    try (Cursor c = ctx.getContentResolver().query(uri, null, null, null, null)) {
                        if (c != null && c.moveToFirst()) {
                            int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                            int si = c.getColumnIndex(OpenableColumns.SIZE);
                            if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni);
                            if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
                        }
                    }
                    mime = ctx.getContentResolver().getType(uri);
                }
                if (mime == null) mime = "application/octet-stream";

                ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r");
                if (pfd == null) throw new IOException("Can't open file");
                if (size <= 0) size = pfd.getStatSize();
                final String p2pEid = P2P_PREFIX + dev;
                // The fast Wi-Fi Direct link is still being made: wait for it (max ~20 s) instead of sending this
                // file over slow Bluetooth / Nearby. Desktop (LAN) links never wait.
                if (!eid.startsWith(LanBridge.PREFIX)) {
                    long until = SystemClock.elapsedRealtime() + 20000;
                    while (p2pPending.contains(dev) && !lan.hasConn(p2pEid)
                            && SystemClock.elapsedRealtime() < until) {
                        try {
                            Thread.sleep(150);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                final boolean viaP2p = !eid.startsWith(LanBridge.PREFIX) && lan.hasConn(p2pEid);
                final boolean lanOut = eid.startsWith(LanBridge.PREFIX) || viaP2p;     // desktop (LAN) or phone over Wi-Fi Direct
                final String laneEid = viaP2p ? p2pEid : eid;
                Payload filePayload = null;
                final long pid;
                if (lanOut) {
                    pid = System.nanoTime() & 0x7fffffffffffffffL;
                } else {
                    filePayload = Payload.fromFile(pfd);
                    pid = filePayload.getId();
                }

                MessageEntity m = newMsg(dev, false, voice ? MessageEntity.VOICE : MessageEntity.FILE);
                m.time = stamp;
                m.fileName = name;
                m.mime = mime;
                m.size = size;
                m.uri = uri.toString();
                m.payloadId = pid;
                m.status = MessageEntity.IN_PROGRESS;
                final boolean hasCap = !voice && caption != null && !caption.trim().isEmpty();
                if (hasCap) m.text = caption.trim().length() > 8000 ? caption.trim().substring(0, 8000) : caption.trim();
                final String last = voice ? "Voice message" : hasCap ? name + ": " + m.text : name;

                JSONObject j = new JSONObject();
                j.put("t", "file");
                j.put("pid", pid);
                j.put("name", name);
                j.put("mime", mime);
                j.put("size", size);
                j.put("voice", voice);
                j.put("uid", m.uid);
                if (hasCap) j.put("cap", m.text);

                if (voice && "file".equals(uri.getScheme())) {
                    // keep a copy of sent voice notes in QuickChat/Voice too
                    try (InputStream vin = new FileInputStream(new File(uri.getPath()))) {
                        m.uri = Storage.save(ctx, vin, name, mime, true);
                    } catch (Exception ignored) {
                    }
                }
                // insert first (single-thread executor => before any progress update)
                final byte[] header = j.toString().getBytes(StandardCharsets.UTF_8);
                final Payload fp = filePayload;
                final ParcelFileDescriptor fpfd = pfd;
                AppDb.IO.execute(() -> {
                    m.id = db.messages().insert(m);
                    payloadToMsg.put(m.payloadId, m.id);
                    touch(dev, last, m.time, 0);
                    if (lanOut) {
                        lan.sendJson(laneEid, header);
                        AppDb.COPY.execute(() -> lanStream(laneEid, fpfd, pid, m));
                    }
                });
                if (!lanOut) {
                    client.sendPayload(eid, Payload.fromBytes(header));
                    client.sendPayload(eid, fp);
                }
            } catch (Exception e) {
                toast("Send failed: " + e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------------ receiving

    private final PayloadCallback payloadCallback = new PayloadCallback() {
        @Override
        public void onPayloadReceived(String endpointId, Payload payload) {
            String dev = endpointToDevice.get(endpointId);
            if (dev == null) return;
            alive(endpointId);
            if (payload.getType() == Payload.Type.BYTES) {
                byte[] b = payload.asBytes();
                if (b != null && b.length < 24) {
                    // control messages: ping = sign of life, bye = the other phone lost its radio
                    String c = new String(b, StandardCharsets.UTF_8);
                    if (c.contains("bye")) {
                        client.disconnectFromEndpoint(endpointId);
                        main.post(() -> handleDisconnected(endpointId));
                    }
                    return;
                }
                if (b != null) {
                    try {
                        handleBytes(dev, b);
                    } catch (Exception e) {
                        // a strange message from the other phone must never crash this one
                        Log.w(TAG, "bad payload: " + e);
                    }
                }
            } else if (payload.getType() == Payload.Type.FILE) {
                filePayloads.put(payload.getId(), payload);
                Prefs.ledgerAdd(ctx, payload.getId());   // so cleanup can find its temp file even if the chat is deleted
                updateSharing();
            }
        }

        @Override
        public void onPayloadTransferUpdate(String endpointId, PayloadTransferUpdate u) {
            final long pid = u.getPayloadId();
            if (endpointToDevice.containsKey(endpointId)) alive(endpointId);
            int st = u.getStatus();
            if (st == PayloadTransferUpdate.Status.IN_PROGRESS) {
                activeXfer.add(pid);
                updateSharing();
                if (u.getTotalBytes() >= BIG_XFER) {
                    main.removeCallbacks(resumeTask);
                    // only when something is still running: stopAdvertising / stopDiscovery on every progress tick
                    // are Play-services calls that steal time from the transfer itself
                    if (!quiet || Boolean.TRUE.equals(advertising.getValue()) || Boolean.TRUE.equals(discovering.getValue())) {
                        main.post(NearbyManager.this::quietPause);
                    }
                }
            } else {
                activeXfer.remove(pid);
                updateSharing();
                if (activeXfer.isEmpty()) {
                    main.removeCallbacks(resumeTask);
                    main.postDelayed(resumeTask, 2000);
                }
            }
            if (folderUpdate(u)) return;      // a file that belongs to a shared folder
            if (st == PayloadTransferUpdate.Status.IN_PROGRESS) {
                long total = u.getTotalBytes();
                if (total <= 0) return;
                final int pct = (int) (u.getBytesTransferred() * 100 / total);
                Integer last = lastPct.get(pid);
                if (last != null && last == pct) return;
                // per file max 4 updates / second; the UI itself is limited to ~5 / second in total
                long now = System.currentTimeMillis();
                Long lu = lastUpdate.get(pid);
                if (lu != null && now - lu < 250 && pct < 100) return;
                lastUpdate.put(pid, now);
                lastPct.put(pid, pct);
                Long known = payloadToMsg.get(pid);
                if (known != null) {
                    liveProgress.put(known, pct);
                    main.post(NearbyManager.this::queueTick);
                } else {
                    AppDb.IO.execute(() -> {
                        MessageEntity m = db.messages().byPayload(pid);
                        if (m == null) return;
                        payloadToMsg.put(pid, m.id);
                        liveProgress.put(m.id, pct);
                        main.post(NearbyManager.this::queueTick);
                    });
                }
            } else if (st == PayloadTransferUpdate.Status.SUCCESS) {
                lastPct.remove(pid);
                lastUpdate.remove(pid);
                AppDb.IO.execute(() -> {
                    MessageEntity m = db.messages().byPayload(pid);
                    if (m == null) {
                        // a file of a shared folder whose bytes finished before its "ffile" header was handled
                        // here: the header is in by now (same IO thread), so finish the file - otherwise it
                        // would wait for ever and the folder would never be complete
                        InFile late = folderInByPid.get(pid);
                        if (late != null) {
                            synchronized (late.s) {
                                late.s.cur.put(pid, late.size);
                            }
                            finalizeFolderFile(pid, late);
                            return;
                        }
                        if (filePayloads.containsKey(pid)) completed.add(pid);
                        return;
                    }
                    liveProgress.put(m.id, 100);
                    if (m.incoming) finalizeIncoming(m);
                    else {
                        db.messages().finish(m.id, MessageEntity.DONE, 100, m.uri);
                        clearLive(m.id);
                    }
                });
            } else if (st == PayloadTransferUpdate.Status.FAILURE || st == PayloadTransferUpdate.Status.CANCELED) {
                lastPct.remove(pid);
                lastUpdate.remove(pid);
                payloadToMsg.remove(pid);
                // cancelled / failed incoming file: delete the half-received temp file so it does not
                // keep taking space (only incoming payloads are in filePayloads - a file we SEND is the
                // user's own file and is never touched)
                final Payload partial = filePayloads.remove(pid);
                updateSharing();
                if (partial != null) AppDb.COPY.execute(() -> discardPartial(partial));
                AppDb.IO.execute(() -> {
                    MessageEntity m = db.messages().byPayload(pid);
                    if (m != null) {
                        db.messages().finish(m.id, MessageEntity.FAILED, m.progress, m.uri);
                        clearLive(m.id);
                    }
                });
            }
        }
    };

    private void handleBytes(String dev, byte[] data) {
        try {
            JSONObject j = new JSONObject(new String(data, StandardCharsets.UTF_8));
            String t = j.optString("t");
            if ("photo".equals(t)) {
                AppDb.IO.execute(() -> PeerPhotos.receive(ctx, dev, j));
            } else if ("folder".equals(t)) {
                onFolderHeader(dev, j);
            } else if ("ffile".equals(t)) {
                AppDb.IO.execute(() -> onFolderFile(j));
            } else if ("fend".equals(t)) {
                AppDb.IO.execute(() -> onFolderEnd(j));
            } else if ("fcancel".equals(t)) {
                abortFolder(j.optString("fid", ""), false);
            } else if ("p2p".equals(t)) {
                final String pn = j.optString("n", ""), pw = j.optString("p", "");
                if (!pn.isEmpty() && !pw.isEmpty()) main.post(() -> p2p.join(dev, pn, pw));
            } else if ("p2preq".equals(t)) {
                // the other phone could not make the Wi-Fi Direct group (or could not join it): this phone makes it.
                // A request that arrives while a group of ours is only a moment old is a duplicate: ignore it.
                main.post(() -> {
                    if (!lan.hasConn(P2P_PREFIX + dev) && !p2p.ownerStartedWithin(1500)) p2p.startOwner(dev);
                });
            } else if ("p2pj".equals(t)) {
                // the other phone joined my group and is connecting its socket: this try is alive
                main.post(p2p::markProgress);
            } else if ("xcancel".equals(t)) {
                remoteCancel(dev, j.optLong("pid", 0));
            } else if ("ack".equals(t)) {
                // the other phone has my message
                final String u = j.optString("u", "");
                if (!u.isEmpty()) AppDb.IO.execute(() -> db.messages().raiseReceipt(dev, u, 1));
            } else if ("read".equals(t)) {
                // the other phone has opened the chat and seen these messages
                org.json.JSONArray arr = j.optJSONArray("u");
                if (arr == null || arr.length() == 0) return;
                final List<String> uids = new ArrayList<>();
                for (int k = 0; k < arr.length(); k++) {
                    String u = arr.optString(k, "");
                    if (!u.isEmpty()) uids.add(u);
                }
                if (!uids.isEmpty()) AppDb.IO.execute(() -> {
                    db.messages().markReadByUids(dev, uids);
                    db.messages().markReadUpTo(dev, uids);      // earlier ones whose tick was missed
                });
            } else if ("text".equals(t)) {
                String text = j.getString("text");
                MessageEntity m = newMsg(dev, true, MessageEntity.TEXT);
                if (j.has("uid")) m.uid = j.getString("uid");
                m.text = text;
                m.status = MessageEntity.DONE;
                m.progress = 100;
                final boolean seen = dev.equals(activeChat);
                m.receipt = seen ? 1 : 0;
                sendReceipt(dev, "ack", m.uid);          // delivered
                AppDb.IO.execute(() -> {
                    db.messages().insert(m);
                    touch(dev, text, m.time, seen ? 0 : 1);
                    if (seen) {                           // chat is open: read at once (+ once more shortly after, in case
                        flushReadsNow(dev);               // the sender had not stored its message yet)
                        main.postDelayed(() -> AppDb.IO.execute(() -> flushReadsNow(dev, true)), 1500);
                    }
                    else notifyIncoming(dev, text);
                });
            } else if ("file".equals(t)) {
                boolean voice = j.optBoolean("voice");
                MessageEntity m = newMsg(dev, true, voice ? MessageEntity.VOICE : MessageEntity.FILE);
                if (j.has("uid")) m.uid = j.getString("uid");
                m.fileName = safe(j.optString("name", "file"));
                m.mime = j.optString("mime", "application/octet-stream");
                m.size = j.optLong("size");
                m.payloadId = j.getLong("pid");
                m.status = MessageEntity.IN_PROGRESS;
                if (!voice && j.has("cap")) m.text = j.getString("cap");
                final boolean hasCap = m.text != null && !m.text.trim().isEmpty();
                final String last = voice ? "Voice message" : hasCap ? m.fileName + ": " + m.text : m.fileName;
                final boolean seen = dev.equals(activeChat);
                m.receipt = seen ? 1 : 0;
                sendReceipt(dev, "ack", m.uid);          // delivered
                AppDb.IO.execute(() -> {
                    m.id = db.messages().insert(m);
                    payloadToMsg.put(m.payloadId, m.id);
                    touch(dev, last, m.time, seen ? 0 : 1);
                    if (seen) {
                        flushReadsNow(dev);
                        main.postDelayed(() -> AppDb.IO.execute(() -> flushReadsNow(dev, true)), 1500);
                    }
                    else notifyIncoming(dev, last);
                    if (completed.remove(m.payloadId)) finalizeIncoming(m);
                });
            }
        } catch (JSONException e) {
            Log.w(TAG, "bad meta", e);
        }
    }


    // ------------------------------------------------------------------ desktop (Wi-Fi / LAN) link

    private LanBridge lan;

    /** A QuickChat Desktop seen on the Wi-Fi (shown in the Connect list next to the phones). */
    private static class Desk {
        String name, ip;
        int port;
        long seen;
    }

    private final Map<String, Desk> lanDesk = new ConcurrentHashMap<>();         // deviceId -> desktop
    private final Map<String, Long> wantedAt = new ConcurrentHashMap<>();        // deviceId -> elapsedRealtime of my tap
    private boolean deskSweepOn = false;
    private final Runnable deskSweep = new Runnable() {
        @Override
        public void run() {
            deskSweepOn = false;
            long now = System.currentTimeMillis();
            boolean changed = false;
            for (Iterator<Map.Entry<String, Desk>> it = lanDesk.entrySet().iterator(); it.hasNext(); ) {
                if (now - it.next().getValue().seen > 7000) {
                    it.remove();
                    changed = true;
                }
            }
            if (changed) publishPeers();
            if (!lanDesk.isEmpty()) scheduleDeskSweep();
        }
    };

    private void scheduleDeskSweep() {
        if (deskSweepOn) return;
        deskSweepOn = true;
        main.postDelayed(deskSweep, 3000);
    }

    /** The user tapped a desktop: tell it to connect to this phone; its hello is then accepted without a dialog. */
    private void requestDesktop(Peer p) {
        Desk d = lanDesk.get(p.deviceId);
        if (d == null) {
            toast("Desktop not found. Open QuickChat Desktop on the same Wi-Fi.");
            return;
        }
        wantedAt.put(p.deviceId, SystemClock.elapsedRealtime());
        lan.expect(p.deviceId);
        lan.sendWant(d.ip, Prefs.deviceId(ctx), Prefs.myName(ctx));
        publishPeers();
        main.postDelayed(this::publishPeers, 20500);
    }

    /** true when a phone (Nearby) is connected - the desktop (LAN) link does not count, it uses no radio. */
    private boolean nearbyLinked() {
        for (String e : endpointToDevice.keySet()) if (!e.startsWith(LanBridge.PREFIX)) return true;
        return false;
    }

    /** Sends a small JSON message over whichever link [eid] belongs to. */
    private void sendRaw(String eid, byte[] bytes) {
        if (eid.startsWith(LanBridge.PREFIX)) lan.sendJson(eid, bytes);
        else client.sendPayload(eid, Payload.fromBytes(bytes));
    }

    private final LanBridge.Listener lanListener = new LanBridge.Listener() {
        @Override
        public void onHello(LanBridge.Conn c, String deviceId, String name, String code) {
            final String eid = LanBridge.PREFIX + deviceId;
            names.put(deviceId, name);
            final boolean auto = lan.consumeExpected(deviceId);     // the user tapped this desktop on the phone
            main.post(() -> {
                queue.removeIf(q -> q.endpointId.equals(eid));
                if (auto) {
                    lanRespond(new PendingConn(eid, name, code), true);
                } else {
                    queue.add(new PendingConn(eid, name, code));
                    showNext();
                }
            });
        }

        @Override
        public void onDesktop(String id, String name, String ip, int port) {
            if (id == null || id.isEmpty() || id.equals(Prefs.deviceId(ctx))) return;
            long now = System.currentTimeMillis();
            Desk d = lanDesk.get(id);
            boolean changed = d == null || !name.equals(d.name) || !ip.equals(d.ip) || now - d.seen > 5000;
            if (d == null) {
                d = new Desk();
                lanDesk.put(id, d);
            }
            d.name = name;
            d.ip = ip;
            d.port = port;
            d.seen = now;
            if (changed) {
                main.post(() -> {
                    publishPeers();
                    scheduleDeskSweep();
                });
            }
        }

        @Override
        public void onJson(LanBridge.Conn c, byte[] json) {
            final String dev = c.deviceId;
            if (dev == null) return;
            try {
                JSONObject j = new JSONObject(new String(json, StandardCharsets.UTF_8));
                String t = j.optString("t");
                if ("bye".equals(t)) {
                    lan.close(c.endpointId);
                } else if ("file".equals(t)) {
                    lanFileHeader(dev, j);
                } else if ("ffile".equals(t)) {
                    lanFolderFile(j);
                } else if (!"ping".equals(t)) {
                    handleBytes(dev, json);
                }
            } catch (Exception e) {
                Log.w(TAG, "lan json: " + e);
            }
        }

        @Override
        public void onData(LanBridge.Conn c, long pid, byte[] buf, int off, int len) {
            LanIn in = lanIn.get(pid);
            if (in == null) return;
            lanOffer(in, new LanChunk(buf, off, len));       // buf is a fresh array per frame: safe to hand over
            in.got += len;
            long now = SystemClock.elapsedRealtime();
            if (in.m == null) {                               // file of a folder: progress of the whole folder
                FolderIn fi = folderIn.get(in.ffid);
                if (fi != null && now - in.last > 250) {
                    in.last = now;
                    int pct;
                    synchronized (fi) {
                        fi.cur.put(pid, in.got);
                        pct = pctOf(fi.done, fi.cur, fi.total);
                        if (pct == fi.lastPct) return;
                        fi.lastPct = pct;
                    }
                    publishPct(fi.msgId, pct);
                }
                return;
            }
            if (in.m.size > 0 && now - in.last > 250) {
                in.last = now;
                publishPct(in.m.id, (int) Math.min(99, in.got * 100 / in.m.size));
            }
        }

        @Override
        public void onEnd(LanBridge.Conn c, long pid) {
            lanFileEnd(pid);
        }

        @Override
        public void onClosed(LanBridge.Conn c) {
            final String eid = c.endpointId;
            final String dev = c.deviceId;
            if (eid == null) return;
            if (dev != null) {
                for (Long pid : new ArrayList<>(lanIn.keySet())) {
                    LanIn in = lanIn.get(pid);
                    if (in != null && (in.m == null || dev.equals(in.m.deviceId))) lanFileFailed(pid);
                }
            }
            if (eid.startsWith(P2P_PREFIX)) {                 // only the Wi-Fi Direct file link closed: Nearby stays
                final String pdev = eid.substring(P2P_PREFIX.length());
                main.post(() -> {
                    if (lan.hasConn(eid)) return;
                    p2p.stop();
                    String ne = deviceToEndpoint.get(pdev);          // Nearby still linked: bring the fast link back
                    if (ne != null && !ne.startsWith(LanBridge.PREFIX) && !p2pPending.contains(pdev)) {
                        scheduleP2p(pdev, ne);
                    }
                });
                return;
            }
            main.post(() -> handleDisconnected(eid));
        }
    };

    private void lanRespond(PendingConn pc, boolean accept) {
        final String dev = pc.endpointId.substring(LanBridge.PREFIX.length());
        if (!accept) {
            lan.reject(pc.endpointId);
            return;
        }
        lan.accept(pc.endpointId, Prefs.deviceId(ctx), Prefs.myName(ctx));
        wantedAt.remove(dev);
        lanLock(true);
        names.put(dev, pc.name);
        deviceToEndpoint.put(dev, pc.endpointId);
        endpointToDevice.put(pc.endpointId, dev);
        publishConnected();
        ensureChat(dev, pc.name);
        updateService();
        main.postDelayed(() -> AppDb.IO.execute(() -> flushReadsNow(dev, true)), 1200);
        // send my profile photo to the desktop too (twice: it may not be ready for the first one yet)
        final String eid = pc.endpointId;
        main.postDelayed(() -> {
            if (endpointToDevice.containsKey(eid)) sendMyPhoto(eid);
        }, 900);
        main.postDelayed(() -> {
            if (endpointToDevice.containsKey(eid)) sendMyPhoto(eid);
        }, 3500);
    }

    private static class LanIn {
        MessageEntity m;                // null for a file of a folder
        long pid, fsize;                // folder file: id, size
        String ffid, frel, fmime;       // folder file: folder id, relative path, mime
        File tmp;
        OutputStream os;
        long got, written, last;
        volatile boolean failed;
        // socket reader -> queue -> disk writer thread: a slow disk must never stall the network read
        final java.util.concurrent.LinkedBlockingQueue<Object> q = new java.util.concurrent.LinkedBlockingQueue<>(32);
    }

    private static final Object LAN_END = new Object();
    private static final Object LAN_FAIL = new Object();

    private static final class LanChunk {
        final byte[] b;
        final int off, len;

        LanChunk(byte[] b, int off, int len) {
            this.b = b;
            this.off = off;
            this.len = len;
        }
    }

    /** blocks (backpressure) while the writer is behind; gives up if the transfer already failed */
    private static void lanOffer(LanIn in, Object x) {
        try {
            while (!in.failed) {
                if (in.q.offer(x, 200, java.util.concurrent.TimeUnit.MILLISECONDS)) return;
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void lanWriterLoop(final long pid, final LanIn in) {
        try {
            while (true) {
                Object x = in.q.take();
                if (x == LAN_END) {
                    lanFinish(in);
                    return;
                }
                if (x == LAN_FAIL) {
                    lanCleanupFailed(in);
                    return;
                }
                LanChunk c = (LanChunk) x;
                try {
                    in.os.write(c.b, c.off, c.len);
                    in.written += c.len;
                } catch (IOException e) {
                    in.failed = true;
                    lanIn.remove(pid, in);
                    lanCleanupFailed(in);
                    return;
                }
            }
        } catch (InterruptedException e) {
            lanIn.remove(pid, in);
            lanCleanupFailed(in);
        }
    }

    private final Map<Long, LanIn> lanIn = new ConcurrentHashMap<>();

    /** Desktop announces a file: make the chat message and start collecting the bytes in a temp file. */
    private void lanFileHeader(String dev, JSONObject j) {
        try {
            boolean voice = j.optBoolean("voice");
            MessageEntity m = newMsg(dev, true, voice ? MessageEntity.VOICE : MessageEntity.FILE);
            if (j.has("uid")) m.uid = j.getString("uid");
            m.fileName = safe(j.optString("name", "file"));
            m.mime = j.optString("mime", "application/octet-stream");
            m.size = j.optLong("size");
            m.payloadId = j.getLong("pid");
            m.status = MessageEntity.IN_PROGRESS;
            if (!voice && j.has("cap")) m.text = j.getString("cap");
            final boolean hasCap = m.text != null && !m.text.trim().isEmpty();
            final String last = voice ? "Voice message" : hasCap ? m.fileName + ": " + m.text : m.fileName;
            final boolean seen = dev.equals(activeChat);
            m.receipt = seen ? 1 : 0;
            sendReceipt(dev, "ack", m.uid);
            LanIn in = new LanIn();
            in.m = m;
            in.tmp = File.createTempFile("lan", ".part", ctx.getCacheDir());
            in.os = new FileOutputStream(in.tmp);           // chunks are already big: no extra buffer copy
            m.id = db.messages().insert(m);            // reader thread (not main): fine for Room
            lanIn.put(m.payloadId, in);
            final long wpid = m.payloadId;
            Thread wt = new Thread(() -> lanWriterLoop(wpid, in), "qc-lan-write");
            wt.setDaemon(true);
            wt.start();
            activeXfer.add(m.payloadId);
            updateSharing();
            AppDb.IO.execute(() -> {
                touch(dev, last, m.time, seen ? 0 : 1);
                if (seen) flushReadsNow(dev);
                else notifyIncoming(dev, last);
            });
        } catch (Exception e) {
            Log.w(TAG, "lan file header: " + e);
        }
    }

    private void lanFileFailed(long pid) {
        LanIn in = lanIn.remove(pid);
        if (in == null) return;
        in.failed = true;
        in.q.clear();
        in.q.offer(LAN_FAIL);                    // writer thread does the clean-up
    }

    private void lanCleanupFailed(LanIn in) {
        if (in.m == null) {
            lanFolderFileDone(in, false);
            return;
        }
        activeXfer.remove(in.m.payloadId);
        updateSharing();
        try {
            in.os.close();
        } catch (Exception ignored) {
        }
        in.tmp.delete();
        AppDb.IO.execute(() -> {
            db.messages().finish(in.m.id, MessageEntity.FAILED, in.m.progress, null);
            clearLive(in.m.id);
        });
    }

    private void lanFileEnd(long pid) {
        final LanIn in = lanIn.remove(pid);
        if (in == null) return;
        lanOffer(in, LAN_END);                   // writer drains the queue, then finishes
    }

    /** runs on the writer thread once every byte is on disk */
    private void lanFinish(final LanIn in) {
        if (in.m == null) {
            lanFolderFileDone(in, true);
            return;
        }
        activeXfer.remove(in.m.payloadId);
        updateSharing();
        try {
            in.os.close();
        } catch (Exception ignored) {
        }
        final MessageEntity m = in.m;
        liveProgress.put(m.id, 100);
        AppDb.COPY.execute(() -> {
            String out = null;
            try (InputStream is = new FileInputStream(in.tmp)) {
                if (m.size <= 0 || in.written == m.size) {
                    out = Storage.save(ctx, is, m.fileName, m.mime, m.type == MessageEntity.VOICE);
                }
            } catch (Exception e) {
                Log.e(TAG, "lan save failed", e);
            } finally {
                in.tmp.delete();
            }
            final String result = out;
            String th = null;
            if (result != null && m.type == MessageEntity.FILE) {
                String cat = Storage.category(m.mime, m.fileName, false);
                if ("Images".equals(cat) || "Videos".equals(cat)) {
                    th = Thumbs.create(ctx, result, "Videos".equals(cat));
                }
            }
            final String thumb = th;
            AppDb.IO.execute(() -> {
                db.messages().finish(m.id, result != null ? MessageEntity.DONE : MessageEntity.FAILED,
                        result != null ? 100 : m.progress, result);
                if (thumb != null) db.messages().setThumb(m.id, thumb);
                clearLive(m.id);
            });
        });
    }

    /** Sends a file to the desktop in 60 KB frames (worker thread). */
    private void lanStream(String eid, ParcelFileDescriptor pfd, long pid, MessageEntity m) {
        boolean ok = false;
        activeXfer.add(pid);
        updateSharing();
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            byte[] buf = new byte[256 * 1024];
            long done = 0, lastT = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                if (lanOutCancel.contains(pid)) throw new IOException("cancelled");
                if (!lan.sendData(eid, pid, buf, r)) throw new IOException("link lost");
                done += r;
                long now = SystemClock.elapsedRealtime();
                if (m.size > 0 && now - lastT > 250) {
                    lastT = now;
                    publishPct(m.id, (int) Math.min(99, done * 100 / m.size));
                }
            }
            ok = lan.sendEnd(eid, pid);
        } catch (Exception e) {
            Log.w(TAG, "lan stream: " + e);
        }
        lanOutCancel.remove(pid);
        activeXfer.remove(pid);
        updateSharing();
        final boolean fok = ok;
        AppDb.IO.execute(() -> {
            db.messages().finish(m.id, fok ? MessageEntity.DONE : MessageEntity.FAILED, fok ? 100 : m.progress, m.uri);
            clearLive(m.id);
        });
    }

    // ------------------------------------------------------------------ read receipts

    /** type "ack" = delivered. Tiny payload, sent right away. */
    private void sendReceipt(String dev, String type, String uid) {
        if (uid == null) return;
        String eid = deviceToEndpoint.get(dev);
        if (eid == null) return;
        try {
            JSONObject j = new JSONObject();
            j.put("t", type);
            j.put("u", uid);
            sendRaw(eid, j.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "receipt: " + e);
        }
    }

    /** The chat of [dev] is on screen: its messages are read. Safe to call from any thread. */
    public void markRead(String dev) {
        if (dev == null) return;
        AppDb.IO.execute(() -> {
            db.messages().markIncomingSeen(dev);
            flushReadsNow(dev, true);
        });
    }

    /** IO thread. Tells the other phone which of its messages I have read (only when connected). */
    private void flushReadsNow(String dev) {
        flushReadsNow(dev, false);
    }

    /**
     * @param resync true = also repeat the newest already-reported messages (the other phone ignores what it
     *               already knows), so a lost / early "read" can never leave a seen message without its blue tick
     */
    private void flushReadsNow(String dev, boolean resync) {
        String eid = deviceToEndpoint.get(dev);
        if (eid == null) return;
        List<String> uids = new ArrayList<>(db.messages().unsentReads(dev));
        if (resync) {
            for (String u : db.messages().recentSeenUids(dev)) if (!uids.contains(u)) uids.add(u);
        }
        if (uids.isEmpty()) return;
        try {
            for (int i = 0; i < uids.size(); i += 100) {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String u : uids.subList(i, Math.min(uids.size(), i + 100))) arr.put(u);
                JSONObject j = new JSONObject();
                j.put("t", "read");
                j.put("u", arr);
                sendRaw(eid, j.toString().getBytes(StandardCharsets.UTF_8));
            }
            db.messages().markReadsSent(dev);
        } catch (Exception e) {
            Log.w(TAG, "read receipt: " + e);
        }
    }

    private static String safe(String n) {
        String s = n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return s.isEmpty() ? "file" : s;
    }

    /** IO thread. Copies the received payload to its final location on the COPY pool. */
    private void finalizeIncoming(MessageEntity m) {
        Payload payload = filePayloads.remove(m.payloadId);
        updateSharing();
        if (payload == null) {
            db.messages().finish(m.id, MessageEntity.FAILED, m.progress, null);
            clearLive(m.id);
            return;
        }
        AppDb.COPY.execute(() -> {
            String out = null;
            try {
                out = saveReceived(payload, m);
            } catch (Exception e) {
                Log.e(TAG, "save failed", e);
            }
            final String result = out;
            String th = null;
            if (result != null && m.type == MessageEntity.FILE) {
                String cat = Storage.category(m.mime, m.fileName, false);
                if ("Images".equals(cat) || "Videos".equals(cat)) {
                    th = Thumbs.create(ctx, result, "Videos".equals(cat));
                }
            }
            final String thumb = th;
            AppDb.IO.execute(() -> {
                db.messages().finish(m.id,
                        result != null ? MessageEntity.DONE : MessageEntity.FAILED,
                        result != null ? 100 : m.progress, result);
                if (thumb != null) db.messages().setThumb(m.id, thumb);
                clearLive(m.id);
            });
        });
    }

    private String saveReceived(Payload payload, MessageEntity m) throws IOException {
        Payload.File pf = payload.asFile();
        if (pf == null) throw new IOException("no file");
        Uri src = pf.asUri();

        // fastest path: with "All files access" the received file is simply MOVED into the QuickChat
        // folder (same storage = instant, even for multi-GB files) instead of being copied again.
        java.io.File javaFile = null;
        if (src == null) {
            try {
                javaFile = pf.asJavaFile();
            } catch (Throwable ignored) {
            }
        }
        String moved = Storage.moveIn(ctx, src, javaFile, m.fileName, m.mime, m.type == MessageEntity.VOICE);
        if (moved != null) {
            dropTemp(src, javaFile);
            return moved;
        }

        InputStream in;
        if (src != null) in = ctx.getContentResolver().openInputStream(src);
        else in = new FileInputStream(pf.asJavaFile());
        if (in == null) throw new IOException("no input");

        String result;
        try (InputStream is = in) {
            result = Storage.save(ctx, is, m.fileName, m.mime, m.type == MessageEntity.VOICE);
        } finally {
            dropTemp(src, javaFile != null ? javaFile : (src == null ? pf.asJavaFile() : null));
        }
        return result;
    }

    /** Deletes the half-written temp file of a received payload that was cancelled or failed. */
    private void discardPartial(Payload payload) {
        try {
            Payload.File pf = payload.asFile();
            if (pf == null) return;
            Uri src = pf.asUri();
            File jf = null;
            try {
                jf = pf.asJavaFile();
            } catch (Throwable ignored) {
            }
            if (src != null) dropTemp(src, null);
            if (jf != null) dropTemp(null, jf);
        } catch (Throwable t) {
            Log.w(TAG, "could not delete partial file: " + t);
        }
    }

    /** Removes the temporary file Nearby Connections wrote (no-op when it was already moved away). */
    private void dropTemp(Uri src, File f) {
        try {
            if (src != null) ctx.getContentResolver().delete(src, null, null);
            else if (f != null) f.delete();
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ folder sharing
    // A folder goes as ONE chat bubble. Nearby Connections has no "folder payload", so every file inside is sent
    // as its own file payload together with its relative path ("ffile" message). At most FOLDER_MAX_INFLIGHT
    // files move at once (a big file moves alone), so a folder of 10 GB - or 50 000 small files - never floods the
    // link or the phone's memory. The receiver puts every file at QuickChat/folders/<folder>/<relative path>.

    private static final int FOLDER_MAX_INFLIGHT = 3;
    private static final long FOLDER_SOLO_BYTES = 256L * 1024 * 1024;

    private static final class FEntry {
        final Uri uri;
        final String rel, mime;
        final long size;
        final boolean big;

        FEntry(Uri uri, String rel, long size, String mime) {
            this.uri = uri;
            this.rel = rel;
            this.size = size;
            this.mime = mime;
            this.big = size > FOLDER_SOLO_BYTES;
        }
    }

    /** Folder I am sending. All fields are guarded by synchronized (f). */
    private static final class FolderOut {
        final String fid, dev, name;
        final List<FEntry> files;
        final long total;
        volatile long msgId;
        int next, inFlight, started, failed;
        long done;
        boolean soloActive, cancelled, ended;
        int lastPct = -1;
        final Map<Long, FEntry> active = new HashMap<>();
        final Map<Long, Long> cur = new HashMap<>();

        FolderOut(String fid, String dev, String name, List<FEntry> files, long total) {
            this.fid = fid;
            this.dev = dev;
            this.name = name;
            this.files = files;
            this.total = total;
        }
    }

    private static final class InFile {
        final FolderIn s;
        final String rel, mime;
        final long size;

        InFile(FolderIn s, String rel, String mime, long size) {
            this.s = s;
            this.rel = rel;
            this.mime = mime;
            this.size = size;
        }
    }

    /** Folder I am receiving. All fields are guarded by synchronized (f). */
    private static final class FolderIn {
        final String fid, dev, name, dir, path;   // dir = unique folder name on this phone, path = its real path
        final long total;
        volatile long msgId;
        long done;
        int doneFiles, failed, sentCount = -1;
        boolean cancelled, ended;
        int lastPct = -1;
        final Map<Long, InFile> pending = new HashMap<>();
        final Map<Long, Long> cur = new HashMap<>();
        final List<String> saved = new ArrayList<>();

        FolderIn(String fid, String dev, String name, String dir, String path, long total) {
            this.fid = fid;
            this.dev = dev;
            this.name = name;
            this.dir = dir;
            this.path = path;
            this.total = total;
        }
    }

    private final Map<String, FolderOut> folderOut = new ConcurrentHashMap<>();       // fid -> folder I send
    private final Map<Long, FolderOut> folderOutByPid = new ConcurrentHashMap<>();
    private final Map<String, FolderIn> folderIn = new ConcurrentHashMap<>();         // fid -> folder I receive
    private final Map<Long, InFile> folderInByPid = new ConcurrentHashMap<>();

    private static int pctOf(long done, Map<Long, Long> cur, long total) {
        if (total <= 0) return 0;
        long b = done;
        for (long v : cur.values()) b += v;
        return (int) Math.min(100, b * 100 / total);
    }

    private void publishPct(long msgId, int pct) {
        if (msgId <= 0) return;
        liveProgress.put(msgId, pct);
        main.post(this::queueTick);
    }

    /** Sends a whole folder given by its real path (from the Files app: both apps have All files access). */
    public void sendFolderPath(String dev, File dir) {
        sendFolderImpl(dev, null, dir);
    }

    /** Sends a whole folder picked with the system folder picker (tree uri). */
    public void sendFolder(String dev, Uri tree) {
        sendFolderImpl(dev, tree, null);
    }

    private static void walkFolderFile(File dir, String rel, List<FEntry> out) {
        File[] l = dir.listFiles();
        if (l == null) return;
        java.util.Arrays.sort(l, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File f : l) {
            if (f.isDirectory()) {
                walkFolderFile(f, rel + f.getName() + "/", out);
            } else if (f.isFile()) {
                String ext = android.webkit.MimeTypeMap.getFileExtensionFromUrl(f.getName());
                String mime = ext == null ? null : android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(java.util.Locale.ROOT));
                out.add(new FEntry(Uri.fromFile(f), rel + f.getName(), f.length(), mime == null ? "application/octet-stream" : mime));
            }
        }
    }

    private void sendFolderImpl(String dev, final Uri tree, final File dir) {
        if (deviceToEndpoint.get(dev) == null) {
            toast("Not connected");
            return;
        }
        final long stamp = nextStamp();
        AppDb.COPY.execute(() -> {
            try {
                String name = "Folder";
                List<FEntry> files = new ArrayList<>();
                if (dir != null) {
                    name = dir.getName();
                    walkFolderFile(dir, "", files);
                } else {
                    android.content.ContentResolver cr = ctx.getContentResolver();
                    String rootId = android.provider.DocumentsContract.getTreeDocumentId(tree);
                    try (Cursor c = cr.query(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, rootId),
                            new String[]{android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                            null, null, null)) {
                        if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
                    }
                    walkFolder(cr, tree, rootId, "", files);
                }
                if (files.isEmpty()) {
                    toast("This folder has no files");
                    return;
                }
                long total = 0;
                for (FEntry e : files) total += Math.max(0, e.size);

                final MessageEntity m = newMsg(dev, false, MessageEntity.FOLDER);
                m.time = stamp;
                m.fileName = name;
                m.mime = MessageEntity.FOLDER_MIME;
                m.size = total;
                m.fileCount = files.size();
                m.status = MessageEntity.IN_PROGRESS;
                final FolderOut f = new FolderOut(m.uid, dev, name, files, total);
                folderOut.put(f.fid, f);
                final String finalName = name;
                AppDb.IO.execute(() -> {
                    m.id = db.messages().insert(m);
                    f.msgId = m.id;
                    touch(dev, "Folder: " + finalName, m.time, 0);
                });

                String eid = deviceToEndpoint.get(dev);
                if (eid == null) throw new IOException("Not connected");
                JSONObject j = new JSONObject();
                j.put("t", "folder");
                j.put("fid", f.fid);
                j.put("name", name);
                j.put("count", files.size());
                j.put("size", total);
                sendRaw(eid, j.toString().getBytes(StandardCharsets.UTF_8));
                if (eid.startsWith(LanBridge.PREFIX)) lanSendFolder(f, eid);
                else pumpFolderOut(f);
            } catch (Exception e) {
                Log.w(TAG, "sendFolder", e);
                toast("Folder send failed: " + e.getMessage());
            }
        });
    }

    /** Folder to the desktop: files go one after the other over the Wi-Fi link ("ffile" header, data frames, end). */
    private void lanSendFolder(final FolderOut f, final String eid) {
        AppDb.COPY.execute(() -> {
            for (FEntry e : f.files) {
                synchronized (f) {
                    if (f.cancelled) return;
                }
                boolean ok = false;
                long size = e.size;
                try {
                    ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(e.uri, "r");
                    if (pfd == null) throw new IOException("Can't open " + e.rel);
                    if (size <= 0) size = pfd.getStatSize();
                    final long pid = System.nanoTime() & 0x7fffffffffffffffL;
                    JSONObject j = new JSONObject();
                    j.put("t", "ffile");
                    j.put("fid", f.fid);
                    j.put("pid", pid);
                    j.put("rel", e.rel);
                    j.put("size", size);
                    j.put("mime", e.mime);
                    synchronized (f) {
                        f.started++;
                    }
                    lan.sendJson(eid, j.toString().getBytes(StandardCharsets.UTF_8));
                    ok = lanStreamFolderFile(f, eid, pfd, pid);
                } catch (Exception ex) {
                    Log.w(TAG, "lan folder file " + e.rel, ex);
                }
                synchronized (f) {
                    f.cur.clear();
                    if (ok) f.done += Math.max(0, size);
                    else f.failed++;
                }
                if (!ok && deviceToEndpoint.get(f.dev) == null) break;      // link is gone
            }
            synchronized (f) {
                if (f.cancelled) return;
                f.ended = true;
            }
            finishFolderOut(f);
        });
    }

    private boolean lanStreamFolderFile(FolderOut f, String eid, ParcelFileDescriptor pfd, long pid) {
        activeXfer.add(pid);
        updateSharing();
        boolean ok = false;
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            byte[] buf = new byte[256 * 1024];
            long done = 0, lastT = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                synchronized (f) {
                    if (f.cancelled) throw new IOException("cancelled");
                }
                if (!lan.sendData(eid, pid, buf, r)) throw new IOException("link lost");
                done += r;
                long now = SystemClock.elapsedRealtime();
                if (now - lastT > 250) {
                    lastT = now;
                    int pct;
                    synchronized (f) {
                        f.cur.put(pid, done);
                        pct = pctOf(f.done, f.cur, f.total);
                        if (pct == f.lastPct) continue;
                        f.lastPct = pct;
                    }
                    publishPct(f.msgId, pct);
                }
            }
            ok = lan.sendEnd(eid, pid);
        } catch (Exception e) {
            Log.w(TAG, "lan folder stream: " + e);
        }
        activeXfer.remove(pid);
        updateSharing();
        return ok;
    }

    /** Desktop announces one file of a folder (reader thread): collect its bytes in a temp file. */
    private void lanFolderFile(JSONObject j) {
        try {
            final long pid = j.getLong("pid");
            LanIn in = new LanIn();
            in.pid = pid;
            in.ffid = j.optString("fid", "");
            in.frel = Storage.cleanRel(j.optString("rel", ""), "file");
            in.fmime = j.optString("mime", "application/octet-stream");
            in.fsize = j.optLong("size");
            in.tmp = File.createTempFile("lan", ".part", ctx.getCacheDir());
            in.os = new FileOutputStream(in.tmp);
            lanIn.put(pid, in);
            Thread wt = new Thread(() -> lanWriterLoop(pid, in), "qc-lan-write");
            wt.setDaemon(true);
            wt.start();
            activeXfer.add(pid);
            updateSharing();
        } catch (Exception e) {
            Log.w(TAG, "lan folder file header: " + e);
        }
    }

    /** writer thread: every byte of a folder file is on disk. The folder lookup runs on the (ordered) IO thread. */
    private void lanFolderFileDone(final LanIn in, final boolean ok) {
        activeXfer.remove(in.pid);
        updateSharing();
        try {
            in.os.close();
        } catch (Exception ignored) {
        }
        final boolean good = ok && (in.fsize <= 0 || in.written == in.fsize);
        AppDb.IO.execute(() -> {
            final FolderIn f = folderIn.get(in.ffid);
            if (f == null) {                      // folder cancelled / unknown
                in.tmp.delete();
                return;
            }
            final InFile inf = new InFile(f, in.frel, in.fmime, in.fsize);
            if (!good) {
                in.tmp.delete();
                inFileEnded(inf, in.pid, null);
                return;
            }
            synchronized (f) {
                f.pending.put(in.pid, inf);
                f.cur.put(in.pid, in.fsize);
            }
            AppDb.COPY.execute(() -> {
                String saved = null;
                try {
                    saved = Storage.saveInFolder(ctx, f.dir, inf.rel, inf.mime, null, in.tmp);
                } catch (Exception e) {
                    Log.e(TAG, "lan folder file save failed: " + inf.rel, e);
                }
                in.tmp.delete();                  // no-op when the temp file was moved
                inFileEnded(inf, in.pid, saved);
            });
        });
    }

    /** Lists every file of the folder (sub folders too) with its relative path. */
    private static void walkFolder(android.content.ContentResolver cr, Uri tree, String docId, String rel,
                                   List<FEntry> out) {
        Uri kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                android.provider.DocumentsContract.Document.COLUMN_SIZE};
        List<String[]> dirs = new ArrayList<>();
        try (Cursor c = cr.query(kids, cols, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String id = c.getString(0);
                String nm = c.isNull(1) ? "file" : c.getString(1);
                String mime = c.isNull(2) ? "application/octet-stream" : c.getString(2);
                if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    dirs.add(new String[]{id, nm});
                } else {
                    long size = c.isNull(3) ? 0 : c.getLong(3);
                    out.add(new FEntry(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id),
                            rel + nm, size, mime));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "walk " + rel, e);
        }
        for (String[] d : dirs) walkFolder(cr, tree, d[0], rel + d[1] + "/", out);   // cursor is closed first
    }

    /** Starts as many files as the window allows. Safe to call from anywhere, any number of times. */
    private void pumpFolderOut(FolderOut f) {
        AppDb.COPY.execute(() -> {
            while (true) {
                FEntry e;
                boolean finished = false;
                synchronized (f) {
                    if (f.cancelled || f.ended) return;
                    if (f.next >= f.files.size()) {
                        if (f.inFlight > 0) return;       // the last files are still moving
                        f.ended = true;
                        finished = true;
                        e = null;
                    } else {
                        if (f.inFlight >= FOLDER_MAX_INFLIGHT) return;
                        FEntry cand = f.files.get(f.next);
                        if (f.inFlight > 0 && (cand.big || f.soloActive)) return;   // big files move alone
                        f.next++;
                        f.inFlight++;
                        if (cand.big) f.soloActive = true;
                        e = cand;
                    }
                }
                if (finished) {
                    finishFolderOut(f);
                    return;
                }
                startFolderFile(f, e);
            }
        });
    }

    private void startFolderFile(FolderOut f, FEntry e) {
        try {
            String eid = deviceToEndpoint.get(f.dev);
            if (eid == null) throw new IOException("Not connected");
            ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(e.uri, "r");
            if (pfd == null) throw new IOException("Can't open " + e.rel);
            long size = e.size > 0 ? e.size : pfd.getStatSize();
            Payload p = Payload.fromFile(pfd);
            synchronized (f) {
                f.active.put(p.getId(), e);
                f.started++;
            }
            folderOutByPid.put(p.getId(), f);
            JSONObject j = new JSONObject();
            j.put("t", "ffile");
            j.put("fid", f.fid);
            j.put("pid", p.getId());
            j.put("rel", e.rel);
            j.put("size", size);
            j.put("mime", e.mime);
            client.sendPayload(eid, Payload.fromBytes(j.toString().getBytes(StandardCharsets.UTF_8)));
            client.sendPayload(eid, p);
        } catch (Exception ex) {
            Log.w(TAG, "folder file " + e.rel, ex);
            synchronized (f) {
                f.inFlight--;
                f.failed++;
                if (e.big) f.soloActive = false;
            }
            pumpFolderOut(f);
        }
    }

    private void outFileEnded(FolderOut f, long pid, boolean ok, long bytes) {
        synchronized (f) {
            FEntry e = f.active.remove(pid);
            f.cur.remove(pid);
            if (e == null) return;
            f.inFlight--;
            if (e.big) f.soloActive = false;
            if (ok) f.done += e.size > 0 ? e.size : bytes;
            else f.failed++;
        }
        pumpFolderOut(f);
    }

    private void finishFolderOut(FolderOut f) {
        folderOut.remove(f.fid);
        final boolean ok;
        final int sent, failed;
        synchronized (f) {
            sent = f.started;
            failed = f.failed;
            ok = f.failed == 0;
        }
        String eid = deviceToEndpoint.get(f.dev);
        if (eid != null) {
            try {
                JSONObject j = new JSONObject();
                j.put("t", "fend");
                j.put("fid", f.fid);
                j.put("sent", sent);
                sendRaw(eid, j.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception ex) {
                Log.w(TAG, "fend: " + ex);
            }
        }
        if (!ok) toast(failed + " file(s) of \"" + f.name + "\" could not be sent");
        AppDb.IO.execute(() -> {
            if (f.msgId <= 0) return;
            db.messages().finish(f.msgId, ok ? MessageEntity.DONE : MessageEntity.FAILED, ok ? 100 : Math.max(f.lastPct, 0), null);
            if (ok) liveProgress.put(f.msgId, 100);
            clearLive(f.msgId);
        });
    }

    // ---- receiving a folder

    /** IO thread: "folder" header arrived - one bubble for the whole folder. */
    private void onFolderHeader(String dev, JSONObject j) {
        final String fid = j.optString("fid", "");
        if (fid.isEmpty() || folderIn.containsKey(fid)) return;
        final String name = Storage.safeName(j.optString("name", "Folder"));
        final MessageEntity m = newMsg(dev, true, MessageEntity.FOLDER);
        m.uid = fid;
        m.fileName = name;
        m.mime = MessageEntity.FOLDER_MIME;
        m.size = j.optLong("size");
        m.fileCount = j.optInt("count");
        m.status = MessageEntity.IN_PROGRESS;
        final boolean seen = dev.equals(activeChat);
        m.receipt = seen ? 1 : 0;
        sendReceipt(dev, "ack", m.uid);
        AppDb.IO.execute(() -> {
            String dir = Storage.uniqueFolderName(name);
            String path = new File(Storage.foldersRoot(), dir).getAbsolutePath();
            m.uri = Uri.fromFile(new File(path)).toString();
            FolderIn f = new FolderIn(fid, dev, name, dir, path, m.size);
            folderIn.put(fid, f);
            m.id = db.messages().insert(m);
            f.msgId = m.id;
            String last = "Folder: " + name;
            touch(dev, last, m.time, seen ? 0 : 1);
            if (seen) {
                flushReadsNow(dev);
                main.postDelayed(() -> AppDb.IO.execute(() -> flushReadsNow(dev, true)), 1500);
            } else notifyIncoming(dev, last);
        });
    }

    /** IO thread: "ffile" = the next file of a folder (its bytes follow as a file payload). */
    private void onFolderFile(JSONObject j) {
        final long pid = j.optLong("pid");
        FolderIn f = folderIn.get(j.optString("fid", ""));
        boolean dead;
        if (f == null) dead = true;
        else synchronized (f) {
            dead = f.cancelled || f.ended;
        }
        if (dead) {
            client.cancelPayload(pid);
            return;
        }
        String rel = Storage.cleanRel(j.optString("rel", ""), "file");
        InFile in = new InFile(f, rel, j.optString("mime", "application/octet-stream"), j.optLong("size"));
        synchronized (f) {
            f.pending.put(pid, in);
        }
        folderInByPid.put(pid, in);
        if (completed.remove(pid)) finalizeFolderFile(pid, in);   // its bytes were already complete
    }

    /** IO thread: sender says it has nothing more to send. */
    private void onFolderEnd(JSONObject j) {
        FolderIn f = folderIn.get(j.optString("fid", ""));
        if (f == null) return;
        synchronized (f) {
            f.sentCount = j.optInt("sent", -1);
        }
        checkFolderInDone(f);
    }

    /** IO thread: all bytes of one file are here - move / copy it into the folder (on the COPY pool). */
    private void finalizeFolderFile(long pid, InFile in) {
        Payload payload = filePayloads.remove(pid);
        updateSharing();
        if (payload == null) {
            inFileEnded(in, pid, null);
            return;
        }
        AppDb.COPY.execute(() -> {
            String saved = null;
            Uri src = null;
            File jf = null;
            try {
                Payload.File pf = payload.asFile();
                if (pf == null) throw new IOException("no file");
                src = pf.asUri();
                if (src == null) {
                    try {
                        jf = pf.asJavaFile();
                    } catch (Throwable ignored) {
                    }
                }
                saved = Storage.saveInFolder(ctx, in.s.dir, in.rel, in.mime, src, jf);
            } catch (Exception e) {
                Log.e(TAG, "folder file save failed: " + in.rel, e);
            }
            dropTemp(src, jf);      // no-op when the temp file was moved
            inFileEnded(in, pid, saved);
        });
    }

    /** Any thread. [savedPath] == null means the file failed. */
    private void inFileEnded(InFile in, long pid, String savedPath) {
        FolderIn f = in.s;
        folderInByPid.remove(pid);
        synchronized (f) {
            f.pending.remove(pid);
            f.cur.remove(pid);
            if (savedPath != null) {
                f.done += in.size;
                f.doneFiles++;
                f.saved.add(savedPath);
            } else {
                f.failed++;
            }
            publishPct(f.msgId, f.lastPct = pctOf(f.done, f.cur, f.total));
        }
        checkFolderInDone(f);
    }

    private void checkFolderInDone(FolderIn f) {
        final boolean ok;
        final List<String> paths;
        synchronized (f) {
            if (f.ended || f.cancelled || f.sentCount < 0) return;
            if (f.doneFiles + f.failed < f.sentCount) return;
            f.ended = true;
            ok = f.failed == 0;
            paths = new ArrayList<>(f.saved);
            f.saved.clear();
        }
        folderIn.remove(f.fid);
        if (!paths.isEmpty() && Storage.hasAllFilesAccess()) {
            // let Gallery / Files see the new files (one call for the whole folder)
            for (int i = 0; i < paths.size(); i += 500) {
                List<String> part = paths.subList(i, Math.min(paths.size(), i + 500));
                android.media.MediaScannerConnection.scanFile(ctx, part.toArray(new String[0]), null, null);
            }
        }
        AppDb.IO.execute(() -> {
            if (f.msgId <= 0) return;
            db.messages().finish(f.msgId, ok ? MessageEntity.DONE : MessageEntity.FAILED,
                    ok ? 100 : Math.max(f.lastPct, 0), Uri.fromFile(new File(f.path)).toString());
            if (ok) liveProgress.put(f.msgId, 100);
            clearLive(f.msgId);
        });
    }

    // ---- progress / failure hook used by onPayloadTransferUpdate

    /** @return true when the update belonged to a folder file (the normal single-file code must skip it). */
    private boolean folderUpdate(PayloadTransferUpdate u) {
        final long pid = u.getPayloadId();
        final int st = u.getStatus();
        FolderOut o = folderOutByPid.get(pid);
        if (o != null) {
            if (st == PayloadTransferUpdate.Status.IN_PROGRESS) {
                int pct;
                synchronized (o) {
                    o.cur.put(pid, u.getBytesTransferred());
                    pct = pctOf(o.done, o.cur, o.total);
                    if (pct == o.lastPct) return true;
                    o.lastPct = pct;
                }
                publishPct(o.msgId, pct);
            } else if (st == PayloadTransferUpdate.Status.SUCCESS) {
                folderOutByPid.remove(pid);
                outFileEnded(o, pid, true, u.getTotalBytes());
            } else if (st == PayloadTransferUpdate.Status.FAILURE || st == PayloadTransferUpdate.Status.CANCELED) {
                folderOutByPid.remove(pid);
                outFileEnded(o, pid, false, 0);
            }
            return true;
        }
        final InFile in = folderInByPid.get(pid);
        if (in != null) {
            FolderIn f = in.s;
            if (st == PayloadTransferUpdate.Status.IN_PROGRESS) {
                int pct;
                synchronized (f) {
                    f.cur.put(pid, u.getBytesTransferred());
                    pct = pctOf(f.done, f.cur, f.total);
                    if (pct == f.lastPct) return true;
                    f.lastPct = pct;
                }
                publishPct(f.msgId, pct);
            } else if (st == PayloadTransferUpdate.Status.SUCCESS) {
                synchronized (f) {
                    f.cur.put(pid, in.size);
                }
                AppDb.IO.execute(() -> finalizeFolderFile(pid, in));
            } else if (st == PayloadTransferUpdate.Status.FAILURE || st == PayloadTransferUpdate.Status.CANCELED) {
                final Payload partial = filePayloads.remove(pid);
                updateSharing();
                if (partial != null) AppDb.COPY.execute(() -> discardPartial(partial));
                inFileEnded(in, pid, null);
            }
            return true;
        }
        return false;
    }

    // ---- cancel / link lost

    /** The user cancels a folder (tap on its progress bubble). Works for sending and receiving. */
    public void cancelFolder(String fid) {
        abortFolder(fid, true);
    }

    private void abortFolder(String fid, boolean tellOther) {
        if (fid == null) return;
        FolderOut o = folderOut.remove(fid);
        if (o != null) {
            List<Long> pids;
            synchronized (o) {
                o.cancelled = true;
                pids = new ArrayList<>(o.active.keySet());
            }
            for (long pid : pids) {
                folderOutByPid.remove(pid);
                client.cancelPayload(pid);
            }
            if (tellOther) sendFolderCancel(o.dev, fid);
            AppDb.IO.execute(() -> {
                if (o.msgId <= 0) return;
                db.messages().finish(o.msgId, MessageEntity.FAILED, Math.max(o.lastPct, 0), null);
                clearLive(o.msgId);
            });
        }
        FolderIn i = folderIn.remove(fid);
        if (i != null) {
            List<Long> pids;
            synchronized (i) {
                i.cancelled = true;
                pids = new ArrayList<>(i.pending.keySet());
                i.pending.clear();
            }
            for (long pid : pids) {
                folderInByPid.remove(pid);
                activeXfer.remove(pid);
                client.cancelPayload(pid);
                final Payload partial = filePayloads.remove(pid);
                if (partial != null) AppDb.COPY.execute(() -> discardPartial(partial));
            }
            updateSharing();
            if (tellOther) sendFolderCancel(i.dev, fid);
            AppDb.IO.execute(() -> {
                if (i.msgId <= 0) return;
                db.messages().finish(i.msgId, MessageEntity.FAILED, Math.max(i.lastPct, 0),
                        Uri.fromFile(new File(i.path)).toString());
                clearLive(i.msgId);
            });
        }
    }

    private void sendFolderCancel(String dev, String fid) {
        String eid = deviceToEndpoint.get(dev);
        if (eid == null) return;
        try {
            JSONObject j = new JSONObject();
            j.put("t", "fcancel");
            j.put("fid", fid);
            sendRaw(eid, j.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "fcancel: " + e);
        }
    }

    /** The link to [dev] is gone: every folder moving to / from it stops (files already saved stay). */
    private void folderLinkLost(String dev) {
        for (FolderOut o : new ArrayList<>(folderOut.values())) if (o.dev.equals(dev)) abortFolder(o.fid, false);
        for (FolderIn i : new ArrayList<>(folderIn.values())) if (i.dev.equals(dev)) abortFolder(i.fid, false);
    }

    /** Cancels a running file transfer (tap on a progress bubble). */
    public void cancelTransfer(final long payloadId) {
        AppDb.IO.execute(() -> {
            MessageEntity m = db.messages().byPayload(payloadId);
            if (m != null && !m.incoming && isLanOut(m.deviceId)) lanOutCancel.add(payloadId);   // stops lanStream
            stopLocal(m, payloadId);
            if (m != null) {
                // tell the other side too: it stops sending / receiving at once and shows the file as not done
                String eid = deviceToEndpoint.get(m.deviceId);
                if (eid != null) {
                    sendRaw(eid, ("{\"t\":\"xcancel\",\"pid\":" + payloadId + "}").getBytes(StandardCharsets.UTF_8));
                }
            }
        });
    }

    /** The other side cancelled this file (it is being sent to me, or I am sending it). */
    private void remoteCancel(final String dev, final long pid) {
        if (pid == 0 || dev == null) return;
        AppDb.IO.execute(() -> {
            MessageEntity m = db.messages().byPayload(pid);
            if (m == null || !dev.equals(m.deviceId) || m.status != MessageEntity.IN_PROGRESS) return;
            if (!m.incoming && isLanOut(dev)) lanOutCancel.add(pid);
            stopLocal(m, pid);
        });
    }

    /** IO thread. Stops a file transfer on this phone (any link) and marks its message as not done. */
    private void stopLocal(MessageEntity m, long pid) {
        if (lanIn.containsKey(pid)) lanFileFailed(pid);            // coming in over LAN / Wi-Fi Direct
        try {
            client.cancelPayload(pid);                              // Nearby payload (does nothing for the others)
        } catch (Exception ignored) {
        }
        final Payload partial = filePayloads.remove(pid);
        if (partial != null) AppDb.COPY.execute(() -> discardPartial(partial));
        activeXfer.remove(pid);
        updateSharing();
        if (m != null && m.status == MessageEntity.IN_PROGRESS) {
            db.messages().finish(m.id, MessageEntity.FAILED, m.progress, m.uri);
            clearLive(m.id);
        }
    }

    /** true when files to this device go over a socket (desktop LAN link or phone Wi-Fi Direct link) */
    private boolean isLanOut(String dev) {
        String eid = dev == null ? null : deviceToEndpoint.get(dev);
        return eid != null && (eid.startsWith(LanBridge.PREFIX) || lan.hasConn(P2P_PREFIX + dev));
    }

    // ------------------------------------------------------------------ Wi-Fi Direct file link between phones

    private final P2pLink.Host p2pHost = new P2pLink.Host() {
        @Override
        public void control(String dev, String json) {
            String eid = deviceToEndpoint.get(dev);
            if (eid == null || eid.startsWith(LanBridge.PREFIX)) return;
            client.sendPayload(eid, Payload.fromBytes(json.getBytes(StandardCharsets.UTF_8)));
        }

        @Override
        public void socketReady(String dev, java.net.Socket s) {
            String eid = deviceToEndpoint.get(dev);
            if (eid == null || eid.startsWith(LanBridge.PREFIX)) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
                return;
            }
            lan.adopt(s, dev, P2P_PREFIX + dev);
            p2pPending.remove(dev);
            main.post(() -> {
                lanLock(true);                                 // radio must not doze while the fast link moves files
                linkQuality.setValue(BandwidthInfo.Quality.HIGH);
            });
        }

        @Override
        public void failed(final String dev) {
            // A definite failure (no group possible / could not join): do not wait for the next timed try,
            // ask the other phone to make a fresh group right now. Bounded, the timed tries stay as the safety net.
            main.post(() -> {
                String eid = dev == null ? null : deviceToEndpoint.get(dev);
                if (eid == null || eid.startsWith(LanBridge.PREFIX) || lan.hasConn(P2P_PREFIX + dev)) return;
                Integer q = linkQuality.getValue();
                if (q != null && q >= BandwidthInfo.Quality.HIGH) return;
                Integer n = p2pSwaps.get(dev);
                int c = n == null ? 0 : n;
                if (c == 0 && PermissionHelper.wifiOff(ctx)) toast("Turn on Wi-Fi on both phones: Wi-Fi Direct needs it.");
                if (c >= P2P_MAX_SWAPS) return;
                p2pSwaps.put(dev, c + 1);
                try {
                    org.json.JSONObject j = new org.json.JSONObject();
                    j.put("t", "p2preq");
                    client.sendPayload(eid, Payload.fromBytes(j.toString().getBytes(StandardCharsets.UTF_8)));
                } catch (Exception e) {
                    Log.w(TAG, "p2preq: " + e);
                }
            });
        }
    };

    /** how often a failed Wi-Fi Direct try was handed to the other phone for this connection */
    private final ConcurrentHashMap<String, Integer> p2pSwaps = new ConcurrentHashMap<>();
    private static final int P2P_MAX_SWAPS = 6;
    private static final int P2P_MAX_EXT = 6;

    /**
     * Some seconds after two phones connect: if Nearby did not move the link to Wi-Fi Direct / hotspot by itself
     * (it often stays on Bluetooth, ~2 MB/s), one phone makes its own Wi-Fi Direct group and the files go there.
     */
    /** Chat screen opened: make sure the Wi-Fi Direct link is up or being set up right now. */
    public void ensureFastLink(final String dev) {
        main.post(() -> {
            String eid = deviceToEndpoint.get(dev);
            if (eid == null || eid.startsWith(LanBridge.PREFIX)) return;
            if (lan.hasConn(P2P_PREFIX + dev) || p2pPending.contains(dev) || p2p.isBusy()) return;
            Integer q = linkQuality.getValue();
            if (q != null && q >= BandwidthInfo.Quality.HIGH) return;
            scheduleP2p(dev, eid);
        });
    }

    private void scheduleP2p(final String dev, final String eid) {
        p2pPending.add(dev);
        p2pAttempt(dev, eid, 0, 0);
    }

    /** devices whose fast Wi-Fi Direct file link is still being set up: files wait for it (see sendFile) */
    private final Set<String> p2pPending = ConcurrentHashMap.newKeySet();
    private static final int P2P_MAX_TRIES = 6;
    private static final long P2P_TRY_MS = 6000;     // one try (group + join + socket) normally takes 2-5 s

    /**
     * One try to bring up the Wi-Fi Direct file link. A try that has not produced a socket after P2P_TRY_MS is
     * thrown away and the next one starts (fresh group name / passphrase). Tries 2 and 4 ask the OTHER phone to own
     * the group, because some phones cannot create a 5 GHz group (or are "busy") while the other one can.
     * Nearby stays as the fallback only when every try failed.
     */
    private void p2pAttempt(final String dev, final String eid, final int n, long delayMs) {
        p2pAttempt(dev, eid, n, delayMs, 0);
    }

    private void p2pAttempt(final String dev, final String eid, final int n, long delayMs, final int ext) {
        final Runnable step = () -> {
            if (!eid.equals(deviceToEndpoint.get(dev))) {            // Nearby link is gone: nothing to do
                p2pPending.remove(dev);
                return;
            }
            if (lan.hasConn(P2P_PREFIX + dev)) {                     // fast link is up
                p2pPending.remove(dev);
                return;
            }
            Integer q = linkQuality.getValue();
            if (q != null && q >= BandwidthInfo.Quality.HIGH) {      // Nearby already has a fast link
                p2pPending.remove(dev);
                return;
            }
            if (n > 0 && ext < P2P_MAX_EXT && p2p.progressedWithin(2500)) {
                p2pAttempt(dev, eid, n, 1000, ext + 1);              // slow but alive: wait a bit more, do not start over
                return;
            }
            if (n >= P2P_MAX_TRIES) {
                p2pPending.remove(dev);
                Log.w(TAG, "wifi direct link: giving up, files stay on Nearby");
                nudgeUpgrade(eid);                                    // last resort: let Nearby try its own upgrade
                main.postDelayed(() -> {                              // and keep trying in the background
                    if (eid.equals(deviceToEndpoint.get(dev)) && !lan.hasConn(P2P_PREFIX + dev) && !p2pPending.contains(dev)) {
                        scheduleP2p(dev, eid);
                    }
                }, 20000);
                return;
            }
            boolean iAmOwner = Prefs.deviceId(ctx).compareTo(dev) > 0;
            boolean peerOwns = (n == 2 || n == 4);
            if (peerOwns) {
                if (iAmOwner) {                                      // my group failed twice: let the peer try
                    p2p.stop();
                    try {
                        org.json.JSONObject j = new org.json.JSONObject();
                        j.put("t", "p2preq");
                        client.sendPayload(eid, Payload.fromBytes(j.toString().getBytes(StandardCharsets.UTF_8)));
                    } catch (Exception e) {
                        Log.w(TAG, "p2preq: " + e);
                    }
                }
            } else if (iAmOwner) {
                p2p.startOwner(dev);
            }
            p2pAttempt(dev, eid, n + 1, P2P_TRY_MS);
        };
        // first try: run right now, inside the caller (no extra trip through the message queue)
        if (delayMs <= 0 && Looper.myLooper() == Looper.getMainLooper()) step.run();
        else main.postDelayed(step, delayMs);
    }

    private android.net.wifi.WifiManager.WifiLock lanWifiLock;

    /** Keeps the Wi-Fi radio at full speed while the desktop is connected (otherwise it dozes: ~2 MB/s). */
    @SuppressWarnings("deprecation")
    private void lanLock(boolean on) {
        try {
            if (on) {
                if (lanWifiLock == null) {
                    android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                            ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    lanWifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "quickchat:lan");
                    lanWifiLock.setReferenceCounted(false);
                }
                if (!lanWifiLock.isHeld()) lanWifiLock.acquire();
            } else if (lanWifiLock != null && lanWifiLock.isHeld()) {
                lanWifiLock.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "wifi lock: " + t);
        }
    }

    // ------------------------------------------------------------------ misc

    /** IO thread. */
    void notifyIncoming(String dev, String body) {
        if (dev.equals(activeChat)) return;
        if (body != null && body.length() > 200) body = body.substring(0, 200);
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
        ChatEntity c = db.chats().get(dev);
        String title = c != null ? c.name : "New message";
        Intent i = new Intent(ctx, ChatActivity.class).putExtra(ChatActivity.EXTRA_DEVICE, dev);
        PendingIntent pi = PendingIntent.getActivity(ctx, dev.hashCode(), i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        android.app.Notification n = new NotificationCompat.Builder(ctx, QuickChatApp.CH_MSG)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try {
            NotificationManagerCompat.from(ctx).notify(dev.hashCode(), n);
        } catch (SecurityException ignored) {
        }
    }

    public void cancelNotification(String dev) {
        NotificationManagerCompat.from(ctx).cancel(dev.hashCode());
    }

    private void toast(String s) {
        main.post(() -> Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show());
    }
}
