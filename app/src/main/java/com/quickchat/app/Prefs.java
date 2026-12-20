package com.quickchat.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.appcompat.app.AppCompatDelegate;

import java.util.UUID;

public class Prefs {
    /** Bumped when something needing activity recreation changes (dynamic color). */
    public static int uiVersion = 0;

    /** Height of the keyboard last seen (px): the "+" panel opens exactly that tall, even with no keyboard. */
    public static int kbHeight(Context c) {
        return sp(c).getInt("kb_height", 0);
    }

    public static void setKbHeight(Context c, int px) {
        sp(c).edit().putInt("kb_height", px).apply();
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("prefs", Context.MODE_PRIVATE);
    }

    /**
     * Stable id for this phone. Derived from ANDROID_ID so it survives app reinstall
     * (same signing key), which prevents the same phone being saved twice.
     */
    public static String deviceId(Context c) {
        SharedPreferences s = sp(c);
        String id = s.getString("device_id", null);
        if (id == null) {
            String aid = null;
            try {
                aid = android.provider.Settings.Secure.getString(
                        c.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
            } catch (Exception ignored) {
            }
            if (aid != null && !aid.isEmpty()) {
                id = aid.length() > 12 ? aid.substring(0, 12) : aid;
            } else {
                id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            }
            s.edit().putString("device_id", id).apply();
        }
        return id;
    }

    public static String myName(Context c) {
        String n = sp(c).getString("my_name", null);
        return (n == null || n.trim().isEmpty()) ? Build.MODEL : n;
    }

    public static void setMyName(Context c, String n) {
        sp(c).edit().putString("my_name", n.trim()).apply();
        notifyProfile(c);
    }

    /** true once the user typed a name (otherwise the phone model is shown) */
    public static boolean hasCustomName(Context c) {
        String n = sp(c).getString("my_name", null);
        return n != null && !n.trim().isEmpty();
    }

    /** Bumped whenever name / photo change (here or from the Files app): open screens redraw their avatar. */
    public static final androidx.lifecycle.MutableLiveData<Integer> profileChanged = new androidx.lifecycle.MutableLiveData<>(0);
    private static int profileVer = 0;

    /** tells open screens and the Files app (through ProfileProvider) that the profile changed */
    public static void notifyProfile(Context c) {
        profileChanged.postValue(++profileVer);
        try {
            c.getApplicationContext().getContentResolver().notifyChange(ProfileProvider.URI, null);
        } catch (Exception ignored) {
        }
    }

    /** Profile photo: square JPEG in app storage, [photoVersion] changes whenever it is replaced/removed. */
    public static java.io.File photoFile(Context c) {
        return new java.io.File(c.getApplicationContext().getFilesDir(), "profile.jpg");
    }

    public static boolean hasPhoto(Context c) {
        return photoFile(c).exists();
    }

    public static long photoVersion(Context c) {
        return sp(c).getLong("photo_ver", 0);
    }

    public static void bumpPhotoVersion(Context c) {
        sp(c).edit().putLong("photo_ver", System.currentTimeMillis()).apply();
        notifyProfile(c);
    }

    public static boolean dynamic(Context c) {
        return sp(c).getBoolean("dynamic", true);
    }

    public static void setDynamic(Context c, boolean v) {
        sp(c).edit().putBoolean("dynamic", v).apply();
        uiVersion++;
    }

    /** 0 = system, 1 = dark, 2 = light */
    public static int theme(Context c) {
        return sp(c).getInt("theme", 0);
    }

    public static void setTheme(Context c, int t) {
        sp(c).edit().putInt("theme", t).apply();
        applyNightMode(c);
    }

    /** Bottom navigation look: 0 = classic bar, 1 = capsule (the open tab shows icon + name). */
    public static final int NAV_CLASSIC = 0, NAV_CAPSULE = 1;

    public static int navStyle(Context c) {
        return sp(c).getInt("nav_style", NAV_CLASSIC);
    }

    public static void setNavStyle(Context c, int style) {
        sp(c).edit().putInt("nav_style", style).apply();
    }

    public static boolean askedStorage(Context c) {
        return sp(c).getBoolean("asked_storage", false);
    }

    public static void setAskedStorage(Context c) {
        sp(c).edit().putBoolean("asked_storage", true).apply();
    }

    public static boolean askedOverlay(Context c) {
        return sp(c).getBoolean("asked_overlay", false);
    }

    public static void setAskedOverlay(Context c) {
        sp(c).edit().putBoolean("asked_overlay", true).apply();
    }

    public static boolean visible(Context c) {
        return sp(c).getBoolean("visible", true);
    }

    public static void setVisible(Context c, boolean v) {
        sp(c).edit().putBoolean("visible", v).apply();
    }

    public static void applyNightMode(Context c) {
        int t = theme(c);
        AppCompatDelegate.setDefaultNightMode(t == 1 ? AppCompatDelegate.MODE_NIGHT_YES
                : t == 2 ? AppCompatDelegate.MODE_NIGHT_NO
                : AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
    }

    // ---- ledger of incoming file payload ids (lets cleanup find leftovers even after the chat message was deleted)
    // Kept in memory and written to disk a moment later: a shared folder with thousands of files adds one id per
    // file, and rewriting the whole list for every single file would be slow.
    private static final int LEDGER_MAX = 4000;
    private static java.util.LinkedHashSet<Long> ledgerMem;
    private static final android.os.Handler LEDGER_H = new android.os.Handler(android.os.Looper.getMainLooper());

    private static void ledgerLoad(Context c) {
        if (ledgerMem != null) return;
        ledgerMem = new java.util.LinkedHashSet<>();
        String cur = sp(c).getString("payload_ledger", "");
        if (cur.isEmpty()) return;
        for (String x : cur.split(",")) {
            try {
                ledgerMem.add(Long.parseLong(x));
            } catch (NumberFormatException ignored) {
            }
        }
    }

    private static void ledgerSaveSoon(Context c) {
        final Context app = c.getApplicationContext();
        LEDGER_H.removeCallbacksAndMessages(null);
        LEDGER_H.postDelayed(() -> {
            synchronized (Prefs.class) {
                StringBuilder sb = new StringBuilder();
                for (Long l : ledgerMem) sb.append(sb.length() == 0 ? "" : ",").append(l);
                sp(app).edit().putString("payload_ledger", sb.toString()).apply();
            }
        }, 1000);
    }

    public static synchronized void ledgerAdd(Context c, long pid) {
        if (pid == 0) return;
        ledgerLoad(c);
        if (!ledgerMem.add(pid)) return;
        while (ledgerMem.size() > LEDGER_MAX) {
            java.util.Iterator<Long> it = ledgerMem.iterator();
            it.next();
            it.remove();
        }
        ledgerSaveSoon(c);
    }

    public static synchronized java.util.Set<Long> ledger(Context c) {
        ledgerLoad(c);
        return new java.util.HashSet<>(ledgerMem);
    }

    /** Forget ids whose leftovers are gone (keeps the ledger small). */
    public static synchronized void ledgerRemove(Context c, java.util.Collection<Long> ids) {
        ledgerLoad(c);
        if (!ledgerMem.removeAll(ids)) return;
        ledgerSaveSoon(c);
    }
}
