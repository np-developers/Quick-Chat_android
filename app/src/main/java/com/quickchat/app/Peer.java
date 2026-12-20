package com.quickchat.app;

/** A nearby device found via discovery. */
public class Peer {
    public final String endpointId;
    public final String deviceId;
    public final String name;
    public final boolean connecting;
    /** Token from a scanned QR code (only present in a connection request made by scanning). */
    public final String qr;
    /** true when this phone is connected right now (listed under "Connected", even while the search is stopped). */
    public final boolean connected;

    public Peer(String endpointId, String deviceId, String name, boolean connecting) {
        this(endpointId, deviceId, name, connecting, null, false);
    }

    public Peer(String endpointId, String deviceId, String name, boolean connecting, String qr) {
        this(endpointId, deviceId, name, connecting, qr, false);
    }

    public Peer(String endpointId, String deviceId, String name, boolean connecting, String qr, boolean connected) {
        this.endpointId = endpointId;
        this.deviceId = deviceId;
        this.name = name;
        this.connecting = connecting;
        this.qr = qr;
        this.connected = connected;
    }
}
