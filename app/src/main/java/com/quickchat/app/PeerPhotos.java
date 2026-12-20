package com.quickchat.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import androidx.lifecycle.MutableLiveData;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Profile photos of the other phones. Each phone sends a small (192 px) copy of its photo right after
 * connecting and again whenever it changes; it is stored per device id and shown in the lists and chats.
 */
public class PeerPhotos {
    /** value changes whenever any peer photo was added / changed / removed (observe to refresh lists). */
    public static final MutableLiveData<Long> changed = new MutableLiveData<>(0L);

    private static final int SIZE = 192, MAX_BYTES = 18000;
    private static final Map<String, Bitmap> cache = new HashMap<>();

    private static File dir(Context c) {
        File d = new File(c.getApplicationContext().getFilesDir(), "peers");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File file(Context c, String dev) {
        return new File(dir(c), dev.replaceAll("[^A-Za-z0-9_-]", "_") + ".jpg");
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("peer_photos", Context.MODE_PRIVATE);
    }

    /** The saved photo of [dev], or null. Small file + cache, safe to call while binding a row. */
    public static synchronized Bitmap get(Context c, String dev) {
        if (dev == null) return null;
        Bitmap b = cache.get(dev);
        if (b != null) return b;
        File f = file(c, dev);
        if (!f.exists()) return null;
        b = BitmapFactory.decodeFile(f.getAbsolutePath());
        if (b != null) cache.put(dev, b);
        return b;
    }

    /** Message to send to the other phone: my photo (scaled down) or "no photo". */
    public static byte[] myPayload(Context c) {
        try {
            JSONObject j = new JSONObject();
            j.put("t", "photo");
            j.put("v", Prefs.photoVersion(c));
            Bitmap src = Prefs.hasPhoto(c) ? BitmapFactory.decodeFile(Prefs.photoFile(c).getAbsolutePath()) : null;
            if (src == null) {
                j.put("rm", true);
            } else {
                Bitmap s = Bitmap.createScaledBitmap(src, SIZE, SIZE, true);
                byte[] out;
                int q = 85;
                do {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    s.compress(Bitmap.CompressFormat.JPEG, q, bo);
                    out = bo.toByteArray();
                    q -= 10;
                } while (out.length > MAX_BYTES && q >= 30);
                j.put("d", Base64.encodeToString(out, Base64.NO_WRAP));
            }
            return j.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "{\"t\":\"photo\",\"v\":0,\"rm\":true}".getBytes(StandardCharsets.UTF_8);
        }
    }

    /** IO thread: the other phone sent its photo (or removed it). */
    public static void receive(Context c, String dev, JSONObject j) {
        try {
            long v = j.optLong("v", 0);
            File f = file(c, dev);
            String key = "v_" + dev;
            if (j.optBoolean("rm")) {
                boolean had = f.exists();
                if (had) f.delete();
                sp(c).edit().putLong(key, v).apply();
                synchronized (PeerPhotos.class) {
                    cache.remove(dev);
                }
                if (had) changed.postValue(System.currentTimeMillis());
                return;
            }
            String d = j.optString("d", "");
            if (d.isEmpty()) return;
            if (f.exists() && sp(c).getLong(key, -1) == v) return;   // already have this one
            byte[] bytes = Base64.decode(d, Base64.DEFAULT);
            if (BitmapFactory.decodeByteArray(bytes, 0, bytes.length) == null) return;
            try (FileOutputStream fo = new FileOutputStream(f)) {
                fo.write(bytes);
            }
            sp(c).edit().putLong(key, v).apply();
            synchronized (PeerPhotos.class) {
                cache.remove(dev);
            }
            changed.postValue(System.currentTimeMillis());
        } catch (Exception ignored) {
        }
    }
}
