package com.quickchat.app;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.json.JSONObject;

/**
 * Wi-Fi (LAN) link to the QuickChat Desktop app. Nearby Connections is untouched - this is a second,
 * separate transport that only the desktop app uses.
 *
 * Frame format (both directions):  [type:1][length:4, big endian][payload]
 *   type 1 = JSON (same messages as over Nearby: text / ack / read / file header ...)
 *   type 2 = file data   (payload = 8 byte file id + bytes)
 *   type 3 = file end    (payload = 8 byte file id)
 *
 * Handshake: desktop connects and sends {"t":"hello","id","name","code"}. The phone shows the normal
 * "Accept / Decline" request and answers {"t":"hello_ok","id","name"} or {"t":"hello_no"}.
 *
 * Discovery: while the phone is visible it broadcasts "QCLAN1|deviceId|name|tcpPort" over UDP every 2 s.
 */
public class LanBridge {
    private static final String TAG = "LanBridge";
    public static final int TCP_PORT = 45899, UDP_PORT = 45898;
    public static final String PREFIX = "lan:";
    private static final int F_JSON = 1, F_DATA = 2, F_END = 3;
    private static final int MAX_FRAME = 8 * 1024 * 1024;

    public interface Listener {
        /** The desktop asks to connect: the user has to accept. */
        void onHello(Conn c, String deviceId, String name, String code);

        void onJson(Conn c, byte[] json);

        void onData(Conn c, long pid, byte[] buf, int off, int len);

        void onEnd(Conn c, long pid);

        /** Called for every closed connection (accepted or not). c.endpointId is null if it never said hello. */
        void onClosed(Conn c);

        /** A QuickChat Desktop announced itself on the Wi-Fi (called about every 2 s per desktop). */
        void onDesktop(String id, String name, String ip, int port);
    }

    public static class Conn {
        final Socket socket;
        final DataInputStream in;
        final DataOutputStream out;
        public volatile String endpointId;
        public volatile String deviceId;
        volatile boolean accepted;
        volatile boolean closed;

        Conn(Socket s) throws IOException {
            socket = s;
            try {
                s.setReceiveBufferSize(2 << 20);
                s.setSendBufferSize(2 << 20);
                s.setTcpNoDelay(true);
            } catch (Exception ignored) {
            }
            in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
            out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 256 * 1024));
        }
    }

    private final Context ctx;
    private final Listener listener;
    private final Map<String, Conn> conns = new ConcurrentHashMap<>();      // endpointId -> conn (hello seen)
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean visible = false;
    private volatile boolean started = false;
    private ServerSocket server;
    private WifiManager.MulticastLock mcLock;
    /** deviceId -> time: desktops the user tapped on this phone; their hello is accepted without a dialog */
    private final Map<String, Long> expected = new ConcurrentHashMap<>();

    public LanBridge(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
    }

    // ------------------------------------------------------------------ lifecycle

    public synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(this::serverLoop, "qc-lan-accept");
        t.setDaemon(true);
        t.start();
        try {                                         // some phones drop Wi-Fi broadcasts without this lock
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                mcLock = wm.createMulticastLock("qc-lan");
                mcLock.setReferenceCounted(false);
                mcLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "mclock: " + e);
        }
        Thread dt = new Thread(this::desktopListen, "qc-lan-desk");
        dt.setDaemon(true);
        dt.start();
        timer.scheduleWithFixedDelay(this::beacon, 1, 2, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(this::pingAll, 5, 5, TimeUnit.SECONDS);
    }

    /** The phone is "visible": desktops on the same Wi-Fi may see it and ask to connect. */
    public void setVisible(boolean v) {
        visible = v;
    }

    private void serverLoop() {
        while (true) {
            try {
                if (server == null || server.isClosed()) {
                    server = new ServerSocket();
                    server.setReuseAddress(true);
                    server.bind(new java.net.InetSocketAddress(TCP_PORT));
                }
                final Socket s = server.accept();
                s.setTcpNoDelay(true);
                Thread t = new Thread(() -> readLoop(s), "qc-lan-read");
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                Log.w(TAG, "server: " + e);
                try {
                    if (server != null) server.close();
                } catch (IOException ignored) {
                }
                server = null;
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    // ------------------------------------------------------------------ discovery beacon

    private void beacon() {
        if (!visible) return;
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            String name = Prefs.myName(ctx).replace("|", " ").trim();
            if (name.isEmpty()) name = "Android";
            byte[] b = ("QCLAN1|" + Prefs.deviceId(ctx) + "|" + name + "|" + TCP_PORT)
                    .getBytes(StandardCharsets.UTF_8);
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress bc = ia.getBroadcast();
                    if (bc == null) continue;
                    try {
                        ds.send(new DatagramPacket(b, b.length, bc, UDP_PORT));
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "beacon: " + e);
        }
    }

    /** Listens for the desktop beacons "QCDSK1|deviceId|name|tcpPort" (UDP broadcast, same port as ours). */
    private void desktopListen() {
        while (true) {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                ds.setReuseAddress(true);
                ds.bind(new java.net.InetSocketAddress(UDP_PORT));
                byte[] buf = new byte[1024];
                while (true) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    String s = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    String[] a = s.split("\\|");
                    if (a.length < 4 || !a[0].equals("QCDSK1")) continue;
                    int port = TCP_PORT;
                    try {
                        port = Integer.parseInt(a[3].trim());
                    } catch (Exception ignored) {
                    }
                    listener.onDesktop(a[1], a[2], p.getAddress().getHostAddress(), port);
                }
            } catch (Exception e) {
                Log.w(TAG, "desk listen: " + e);
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    /** The user tapped a desktop in the list: remember it (hello is then accepted by itself) ... */
    public void expect(String deviceId) {
        expected.put(deviceId, System.currentTimeMillis());
    }

    private boolean isExpected(String deviceId) {
        Long t = expected.get(deviceId);
        return t != null && System.currentTimeMillis() - t < 30000;
    }

    /** ... true once, if the user tapped this desktop in the last 30 s */
    public boolean consumeExpected(String deviceId) {
        Long t = expected.remove(deviceId);
        return t != null && System.currentTimeMillis() - t < 30000;
    }

    /** ... and ask it to connect to us: "QCWANT1|myId|myName|tcpPort" straight to the desktop (sent 3 times, UDP can drop). */
    public void sendWant(final String ip, String myId, String myName) {
        String nm = myName == null ? "" : myName.replace("|", " ").trim();
        if (nm.isEmpty()) nm = "Android";
        final byte[] b = ("QCWANT1|" + myId + "|" + nm + "|" + TCP_PORT).getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 3; i++) {
            timer.schedule(() -> {
                try (DatagramSocket ds = new DatagramSocket()) {
                    ds.send(new DatagramPacket(b, b.length, InetAddress.getByName(ip), UDP_PORT));
                } catch (Exception e) {
                    Log.w(TAG, "want: " + e);
                }
            }, i * 400L, TimeUnit.MILLISECONDS);
        }
    }

    private void pingAll() {
        byte[] ping = "{\"t\":\"ping\"}".getBytes(StandardCharsets.UTF_8);
        for (Conn c : conns.values()) {
            if (c.accepted) sendJson(c.endpointId, ping);
        }
    }

    // ------------------------------------------------------------------ reading

    /**
     * Takes over an already connected socket of the phone-to-phone Wi-Fi Direct link ({@link P2pLink}).
     * No hello / accept: the Nearby connection to this phone is the trust. Files then flow over this socket
     * with the same frames as for the desktop.
     */
    public void adopt(final Socket s, String deviceId, String endpointId) {
        try {
            final Conn c = new Conn(s);
            c.deviceId = deviceId;
            c.endpointId = endpointId;
            c.accepted = true;
            Conn old = conns.put(endpointId, c);
            if (old != null && old != c) close(old);
            Thread t = new Thread(() -> readLoop(s, c), "qc-p2p-read");
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            Log.w(TAG, "adopt: " + e);
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** true while the (accepted) link with this endpoint id is open */
    public boolean hasConn(String endpointId) {
        if (endpointId == null) return false;
        Conn c = conns.get(endpointId);
        return c != null && c.accepted && !c.closed;
    }

    private void readLoop(Socket s) {
        readLoop(s, null);
    }

    private void readLoop(Socket s, Conn pre) {
        Conn c = null;
        try {
            c = pre != null ? pre : new Conn(s);
            s.setSoTimeout(pre != null ? 20000 : 15000);   // desktop: must say hello quickly; p2p: pings every 5 s
            while (!c.closed) {
                int type = c.in.readUnsignedByte();
                int len = c.in.readInt();
                if (len < 0 || len > MAX_FRAME) throw new IOException("bad frame");
                byte[] p = new byte[len];
                c.in.readFully(p);
                if (type == F_JSON) {
                    if (!c.accepted) {
                        handleHello(c, p);
                    } else {
                        listener.onJson(c, p);
                    }
                } else if (!c.accepted) {
                    // data before the user accepted: ignore
                } else if (type == F_DATA && len >= 8) {
                    listener.onData(c, readLong(p), p, 8, len - 8);
                } else if (type == F_END && len >= 8) {
                    listener.onEnd(c, readLong(p));
                }
            }
        } catch (Exception e) {
            // closed, timed out or broken: fall through
        } finally {
            if (c != null) close(c);
            else try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handleHello(Conn c, byte[] p) throws Exception {
        JSONObject j = new JSONObject(new String(p, StandardCharsets.UTF_8));
        if (!"hello".equals(j.optString("t"))) throw new IOException("no hello");
        String id = j.optString("id", "");
        String name = j.optString("name", "Desktop");
        String code = j.optString("code", "----");
        if (id.isEmpty()) throw new IOException("no id");
        if (!visible && !isExpected(id)) {          // not visible: nobody may ask (except a desktop the user just tapped)
            sendNow(c, F_JSON, "{\"t\":\"hello_no\"}".getBytes(StandardCharsets.UTF_8));
            throw new IOException("hidden");
        }
        c.deviceId = id;
        c.endpointId = PREFIX + id;
        Conn old = conns.put(c.endpointId, c);
        if (old != null && old != c) close(old);
        listener.onHello(c, id, name, code);
        c.socket.setSoTimeout(0);                     // waiting for the user: no limit here (desktop gives up itself)
    }

    private static long readLong(byte[] b) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[i] & 0xffL);
        return v;
    }

    // ------------------------------------------------------------------ accept / reject

    public void accept(String endpointId, String myId, String myName) {
        final Conn c = conns.get(endpointId);
        if (c == null) return;
        writer.execute(() -> {
            try {
                JSONObject j = new JSONObject();
                j.put("t", "hello_ok");
                j.put("id", myId);
                j.put("name", myName);
                sendNow(c, F_JSON, j.toString().getBytes(StandardCharsets.UTF_8));
                c.accepted = true;
                c.socket.setSoTimeout(20000);         // desktop pings every 5 s: 20 s of silence = dead link
            } catch (Exception e) {
                close(c);
            }
        });
    }

    public void reject(String endpointId) {
        final Conn c = conns.get(endpointId);
        if (c == null) return;
        writer.execute(() -> {
            try {
                sendNow(c, F_JSON, "{\"t\":\"hello_no\"}".getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
            close(c);
        });
    }

    // ------------------------------------------------------------------ writing (never on the main thread)

    private void sendNow(Conn c, int type, byte[] p) throws IOException {
        synchronized (c.out) {
            c.out.writeByte(type);
            c.out.writeInt(p.length);
            c.out.write(p);
            c.out.flush();
        }
    }

    public void sendJson(String endpointId, byte[] json) {
        final Conn c = conns.get(endpointId);
        if (c == null) return;
        writer.execute(() -> {
            try {
                sendNow(c, F_JSON, json);
            } catch (Exception e) {
                close(c);
            }
        });
    }

    /** Blocking (call from a worker thread). false = link is gone. */
    public boolean sendData(String endpointId, long pid, byte[] buf, int len) {
        Conn c = conns.get(endpointId);
        if (c == null || c.closed) return false;
        try {
            synchronized (c.out) {
                c.out.writeByte(F_DATA);
                c.out.writeInt(8 + len);
                c.out.writeLong(pid);
                c.out.write(buf, 0, len);
                c.out.flush();
            }
            return true;
        } catch (Exception e) {
            close(c);
            return false;
        }
    }

    public boolean sendEnd(String endpointId, long pid) {
        Conn c = conns.get(endpointId);
        if (c == null || c.closed) return false;
        try {
            synchronized (c.out) {
                c.out.writeByte(F_END);
                c.out.writeInt(8);
                c.out.writeLong(pid);
                c.out.flush();
            }
            return true;
        } catch (Exception e) {
            close(c);
            return false;
        }
    }

    public void close(String endpointId) {
        Conn c = conns.get(endpointId);
        if (c != null) close(c);
    }

    private void close(Conn c) {
        if (c.closed) return;
        c.closed = true;
        try {
            c.socket.close();
        } catch (IOException ignored) {
        }
        if (c.endpointId != null) conns.remove(c.endpointId, c);
        try {
            listener.onClosed(c);
        } catch (Exception e) {
            Log.w(TAG, "onClosed: " + e);
        }
    }
}
