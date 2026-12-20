package com.quickchat.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

public class PermissionHelper {
    /** Permissions Nearby Connections really needs. */
    public static String[] essential() {
        List<String> l = new ArrayList<>();
        l.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        l.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 31) {
            l.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            l.add(Manifest.permission.BLUETOOTH_CONNECT);
            l.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        if (Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        return l.toArray(new String[0]);
    }

    /** Essential + optional (notifications). */
    public static String[] toRequest() {
        List<String> l = new ArrayList<>();
        for (String s : essential()) l.add(s);
        if (Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.POST_NOTIFICATIONS);
        return l.toArray(new String[0]);
    }

    public static boolean hasEssential(Context c) {
        for (String p : essential()) {
            if (ContextCompat.checkSelfPermission(c, p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    public static final int OK = 0, BT_OFF = 1, WIFI_OFF = 2, LOCATION_OFF = 3;

    public static boolean bluetoothOff(Context c) {
        try {
            android.bluetooth.BluetoothManager bm =
                    (android.bluetooth.BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
            android.bluetooth.BluetoothAdapter ba = bm == null ? null : bm.getAdapter();
            return ba == null || !ba.isEnabled();
        } catch (SecurityException e) {
            return false;
        }
    }

    public static boolean locationOff(Context c) {
        android.location.LocationManager lm =
                (android.location.LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        return lm != null && !lm.isLocationEnabled();
    }

    public static boolean wifiOff(Context c) {
        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        return wm != null && !wm.isWifiEnabled();
    }

    /**
     * true when THIS phone's Wi-Fi hotspot is on. Nearby Connections needs the Wi-Fi radio for the fast link,
     * so a running hotspot blocks (or badly slows) the connection. Hidden API first, then the network
     * interfaces of the hotspot (ap0 / swlan0 / softap0) as a fallback.
     */
    public static boolean hotspotOn(Context c) {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            java.lang.reflect.Method m = wm.getClass().getMethod("isWifiApEnabled");
            if (Boolean.TRUE.equals(m.invoke(wm))) return true;
        } catch (Throwable ignored) {
        }
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                String n = ni.getName() == null ? "" : ni.getName().toLowerCase(java.util.Locale.ROOT);
                if (!(n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap"))) continue;
                if (!ni.isUp()) continue;
                java.util.Enumeration<java.net.InetAddress> ad = ni.getInetAddresses();
                while (ad.hasMoreElements()) {
                    java.net.InetAddress a = ad.nextElement();
                    if (a instanceof java.net.Inet4Address) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Radios that must be ON before we start scanning: Bluetooth and Location.
     * Wi-Fi is NOT required here - Nearby Connections (Google Play services, same as Quick Share)
     * switches on the Wi-Fi / hotspot / Wi-Fi Direct medium by itself when it upgrades the link.
     */
    public static int radioProblem(Context c) {
        if (bluetoothOff(c)) return BT_OFF;
        if (locationOff(c)) return LOCATION_OFF;
        return OK;
    }
}
