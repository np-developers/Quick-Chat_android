package com.quickchat.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.wifi.p2p.WifiP2pInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;

/**
 * Our own Wi-Fi Direct link between two phones, used for the file bytes (Nearby Connections stays the
 * control channel and the fallback). Nearby decides by itself whether it upgrades to Wi-Fi Direct and often
 * stays on Bluetooth (~2 MB/s); this link does not depend on that.
 *
 * Owner (one phone): opens a TCP server, creates a Wi-Fi Direct group with a random name + passphrase and
 * tells the other phone the credentials through Nearby.
 * Client (the other phone): joins that group with the credentials (no prompt), connects to the server.
 * The connected socket is handed to {@link LanBridge#adopt}. Any failure just leaves Nearby as it was.
 *
 * v32 (fast + reliable switch):
 *  - the server is listening BEFORE the group exists (the client never meets a closed door)
 *  - the client does not rely on one system broadcast: it also polls the group info every 400 ms
 *  - socket connect polls every 60 ms (was 250 ms) with a 800 ms connect timeout (was 3 s)
 *  - join retries every 250 ms (was 700 ms)
 *  - a definite failure is reported at once ({@link Host#failed}) so the manager can hand the job to the
 *    other phone immediately instead of waiting for the next timed try
 *  - every step is logged with a time stamp (logcat tag "P2pLink") so the real time can be measured
 */
public class P2pLink {
    private static final String TAG = "P2pLink";
    public static final int PORT = 45901;
    private static final String CHARS = "abcdefghijkmnpqrstuvwxyz23456789";

    public interface Host {
        /** Sends a small control message to the phone [dev] over Nearby. */
        void control(String dev, String json);

        /** The Wi-Fi Direct socket to [dev] is connected. */
        void socketReady(String dev, Socket s);

        /** This phone's try ended in a definite failure (not just "slow"). */
        void failed(String dev);
    }

    private final Context ctx;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private WifiP2pManager mgr;
    private WifiP2pManager.Channel ch;
    private ServerSocket server;                 // guarded by lock
    private BroadcastReceiver receiver;
    private volatile int gen = 0;                // every start / stop bumps it: late callbacks of an old try are ignored
    private volatile boolean busy = false;
    private volatile long startedAt = 0;         // when the current try began (for the time line in the log)
    private volatile long progressAt = 0;        // last sign of life of the current try
    private volatile long ownerStartAt = 0;      // when this phone last started a group
    private String dev;

    public P2pLink(Context c, Host h) {
        ctx = c.getApplicationContext();
        host = h;
    }

    public boolean isBusy() {
        return busy;
    }

    /** A try is running and showed a sign of life in the last [ms] milliseconds (slow is not dead). */
    public boolean progressedWithin(long ms) {
        return busy && SystemClock.elapsedRealtime() - progressAt < ms;
    }

    /** This phone started its own group less than [ms] milliseconds ago. */
    public boolean ownerStartedWithin(long ms) {
        return busy && SystemClock.elapsedRealtime() - ownerStartAt < ms;
    }

    /** The other phone told us it has joined and is connecting: keep this try alive. */
    public void markProgress() {
        progressAt = SystemClock.elapsedRealtime();
    }

    private void mark(String what) {
        long now = SystemClock.elapsedRealtime();
        progressAt = now;
        Log.i(TAG, "+" + (now - startedAt) + " ms  " + what);
    }

    private static String rnd(int n) {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(CHARS.charAt(r.nextInt(CHARS.length())));
        return sb.toString();
    }

    private boolean init() {
        try {
            mgr = (WifiP2pManager) ctx.getSystemService(Context.WIFI_P2P_SERVICE);
            if (mgr == null) return false;
            ch = mgr.initialize(ctx, Looper.getMainLooper(), null);
            return ch != null;
        } catch (Throwable t) {
            Log.w(TAG, "init: " + t);
            return false;
        }
    }

    /** This try is over for good: free the radio and tell the manager at once. Main thread. */
    private void fail(final int g) {
        if (g != gen) return;
        final String d = dev;
        Log.w(TAG, "+" + (SystemClock.elapsedRealtime() - startedAt) + " ms  FAILED");
        stop();
        host.failed(d);
    }

    // ------------------------------------------------------------------ owner side

    /** Call on the main thread. */
    public void startOwner(final String peerDev) {
        stop();
        final int g = ++gen;
        dev = peerDev;
        busy = true;
        busyRetries = 0;
        startedAt = progressAt = ownerStartAt = SystemClock.elapsedRealtime();
        mark("owner: start");
        if (!init()) {
            fail(g);
            return;
        }
        openServer(g, peerDev);                  // listening before the group exists
        final String ssid = "DIRECT-QC-" + rnd(4);
        final String pass = rnd(12);
        try {
            mgr.removeGroup(ch, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    createGroup(g, ssid, pass, true);
                }

                @Override
                public void onFailure(int reason) {
                    createGroup(g, ssid, pass, true);      // no old group to remove: normal
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "removeGroup: " + t);
            createGroup(g, ssid, pass, true);
        }
    }

    private void createGroup(final int g, final String ssid, final String pass, final boolean fiveGhz) {
        if (g != gen) return;
        try {
            WifiP2pConfig.Builder b = new WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(pass);
            b.setGroupOperatingBand(fiveGhz ? WifiP2pConfig.GROUP_OWNER_BAND_5GHZ : WifiP2pConfig.GROUP_OWNER_BAND_AUTO);
            mgr.createGroup(ch, b.build(), new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    if (g != gen) return;
                    mark("owner: group created (5GHz=" + fiveGhz + "), sending credentials");
                    try {
                        org.json.JSONObject j = new org.json.JSONObject();
                        j.put("t", "p2p");
                        j.put("n", ssid);
                        j.put("p", pass);
                        host.control(dev, j.toString());
                    } catch (Exception e) {
                        Log.w(TAG, "control: " + e);
                    }
                    // nobody joined in time: give the radio back
                    main.postDelayed(() -> {
                        if (g == gen && !serverUsed) stop();
                    }, 30000);
                }

                @Override
                public void onFailure(int reason) {
                    Log.w(TAG, "createGroup failed " + reason + " (5GHz=" + fiveGhz + ")");
                    if (g != gen) return;
                    if (reason == WifiP2pManager.BUSY && busyRetries++ < 3) {   // radio busy: remove old group, retry
                        main.postDelayed(() -> {
                            if (g != gen || mgr == null) return;
                            try {
                                mgr.removeGroup(ch, new WifiP2pManager.ActionListener() {
                                    @Override
                                    public void onSuccess() {
                                        createGroup(g, ssid, pass, fiveGhz);
                                    }

                                    @Override
                                    public void onFailure(int r) {
                                        createGroup(g, ssid, pass, fiveGhz);
                                    }
                                });
                            } catch (Throwable t) {
                                createGroup(g, ssid, pass, fiveGhz);
                            }
                        }, 250);
                    } else if (fiveGhz) createGroup(g, ssid, pass, false);     // this phone cannot make a 5 GHz group
                    else fail(g);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "createGroup: " + t);
            if (g == gen) fail(g);
        }
    }

    private volatile boolean serverUsed = false;
    private int busyRetries = 0;

    private void openServer(final int g, final String peer) {
        serverUsed = false;
        Thread t = new Thread(() -> {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                try {
                    ss.setReceiveBufferSize(2 << 20);
                } catch (Exception ignored) {
                }
                ss.bind(new InetSocketAddress(PORT));
                synchronized (lock) {
                    if (g != gen) return;                  // a newer try / stop() came first (finally closes ss)
                    server = ss;
                }
                ss.setSoTimeout(40000);
                Socket s = ss.accept();
                serverUsed = true;
                if (g != gen) {
                    s.close();
                    return;
                }
                s.setTcpNoDelay(true);
                mark("owner: client socket accepted");
                host.socketReady(peer, s);
            } catch (Exception e) {
                Log.w(TAG, "server: " + e);
            } finally {
                try {
                    if (ss != null) ss.close();
                } catch (Exception ignored) {
                }
            }
        }, "qc-p2p-accept");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ client side

    /** Call on the main thread: join the group the other phone made. */
    public void join(final String peerDev, String ssid, String pass) {
        stop();
        final int g = ++gen;
        dev = peerDev;
        busy = true;
        startedAt = progressAt = SystemClock.elapsedRealtime();
        mark("client: got credentials");
        if (!init()) {
            fail(g);
            return;
        }
        try {
            receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    checkInfo(g);
                }
            };
            androidx.core.content.ContextCompat.registerReceiver(ctx, receiver,
                    new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION),
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
            WifiP2pConfig cfg = new WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(pass).build();
            doConnect(g, cfg, 0);
            pollInfo(g);                                   // safety net: a missed broadcast must not stall the join
            main.postDelayed(() -> {
                if (g == gen && !socketDone) stop();      // never got there: give the radio back
            }, 30000);
        } catch (Throwable t) {
            Log.w(TAG, "join: " + t);
            if (g == gen) fail(g);
        }
    }

    private volatile boolean socketDone = false;

    /** Asks the system whether the group is formed; if so, connects the socket. Main thread. */
    private void checkInfo(final int g) {
        if (g != gen || mgr == null) return;
        try {
            mgr.requestConnectionInfo(ch, info -> {
                if (g == gen && info != null && info.groupFormed && !info.isGroupOwner
                        && info.groupOwnerAddress != null) {
                    connectSocket(g, info);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "info: " + t);
        }
    }

    private void pollInfo(final int g) {
        main.postDelayed(() -> {
            if (g != gen || socketDone || mgr == null) return;
            checkInfo(g);
            pollInfo(g);
        }, 400);
    }

    /** WifiP2pManager.connect with quick retries (BUSY / ERROR are usually gone after a moment). */
    private void doConnect(final int g, final WifiP2pConfig cfg, final int n) {
        if (g != gen || mgr == null) return;
        try {
            mgr.connect(ch, cfg, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    if (g == gen) mark("client: join request accepted");
                }

                @Override
                public void onFailure(int reason) {
                    Log.w(TAG, "connect failed " + reason + " (try " + n + ")");
                    if (g != gen) return;
                    if (n < 12) main.postDelayed(() -> doConnect(g, cfg, n + 1), 250);
                    else fail(g);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "connect: " + t);
            if (g == gen) fail(g);
        }
    }

    private void connectSocket(final int g, final WifiP2pInfo info) {
        if (socketDone) return;
        socketDone = true;
        mark("client: joined the group, connecting socket");
        final String d = dev;
        try {                                              // tell the owner we are alive so it does not restart the try
            org.json.JSONObject j = new org.json.JSONObject();
            j.put("t", "p2pj");
            host.control(d, j.toString());
        } catch (Exception e) {
            Log.w(TAG, "p2pj: " + e);
        }
        Thread t = new Thread(() -> {
            final long end = SystemClock.elapsedRealtime() + 25000;
            while (g == gen && SystemClock.elapsedRealtime() < end) {
                Socket s = new Socket();
                try {
                    s.setReceiveBufferSize(2 << 20);
                    s.setSendBufferSize(2 << 20);
                    s.connect(new InetSocketAddress(info.groupOwnerAddress, PORT), 800);
                    s.setTcpNoDelay(true);
                    if (g != gen) {
                        s.close();
                        return;
                    }
                    mark("client: socket connected");
                    host.socketReady(d, s);
                    return;
                } catch (Exception e) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                    try {
                        Thread.sleep(60);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
            if (g == gen) main.post(() -> fail(g));
        }, "qc-p2p-connect");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------ stop

    /** Closes the group and everything around it. Call on the main thread; safe any time. */
    public void stop() {
        synchronized (lock) {
            gen++;
            try {
                if (server != null) server.close();
            } catch (Exception ignored) {
            }
            server = null;
        }
        busy = false;
        socketDone = false;
        serverUsed = false;
        main.removeCallbacksAndMessages(null);
        if (receiver != null) {
            try {
                ctx.unregisterReceiver(receiver);
            } catch (Exception ignored) {
            }
            receiver = null;
        }
        final WifiP2pManager m = mgr;
        final WifiP2pManager.Channel c = ch;
        mgr = null;
        ch = null;
        if (m != null && c != null) {
            try {
                m.cancelConnect(c, null);
                m.removeGroup(c, new WifiP2pManager.ActionListener() {
                    @Override
                    public void onSuccess() {
                        close(c);
                    }

                    @Override
                    public void onFailure(int reason) {
                        close(c);
                    }
                });
            } catch (Throwable t) {
                close(c);
            }
        }
    }

    private static void close(WifiP2pManager.Channel c) {
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }
}
