package com.quickchat.app;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import com.quickchat.app.data.AppDb;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Half-received files: when a transfer is stopped / fails, Nearby Connections leaves a temp file named
 * after the payload id (Download/Nearby/&lt;id&gt;). This class finds exactly those files (only ids this app
 * received, never files of other apps), tells how much space they take and deletes them.
 * Call everything from a background thread.
 */
public final class Leftovers {
    private static final String TAG = "Leftovers";

    private Leftovers() {
    }

    public static final class Item {
        public final long id, bytes;
        public final File file;   // plain file (All files access) or null
        public final Uri uri;     // MediaStore entry or null

        Item(long id, long bytes, File file, Uri uri) {
            this.id = id;
            this.bytes = bytes;
            this.file = file;
            this.uri = uri;
        }
    }

    public static final class Result {
        public final List<Item> items;
        public final long bytes;

        Result(List<Item> items) {
            this.items = items;
            long b = 0;
            for (Item i : items) b += i.bytes;
            bytes = b;
        }
    }

    /** Ids that must NOT be touched: moving right now, or saving into the final folder. */
    private static Set<Long> inUse(Context c) {
        Set<Long> s = new HashSet<>();
        NearbyManager nm = NearbyManager.get();
        if (nm != null) s.addAll(nm.activePayloadIds());
        try {
            List<Long> db = AppDb.get(c).messages().activeIncomingPayloadIds();
            if (db != null) s.addAll(db);
        } catch (Throwable t) {
            Log.w(TAG, "in-use query: " + t);
        }
        return s;
    }

    /** Finds every leftover temp file right now. */
    public static Result scan(Context c) {
        c = c.getApplicationContext();
        // order matters: ledger first, in-use second, so an id that appears meanwhile is always protected
        Set<Long> candidates = new HashSet<>(Prefs.ledger(c));
        try {
            List<Long> db = AppDb.get(c).messages().allIncomingPayloadIds();
            if (db != null) candidates.addAll(db);
        } catch (Throwable t) {
            Log.w(TAG, "id query: " + t);
        }
        candidates.removeAll(inUse(c));
        List<Item> items = new ArrayList<>();
        if (candidates.isEmpty()) return new Result(items);

        Set<String> seenPaths = new HashSet<>();

        // 1) plain files (needs "All files access")
        if (Storage.hasAllFilesAccess()) {
            File root = Environment.getExternalStorageDirectory();
            for (String d : new String[]{"Download/Nearby", "Download/.Nearby", "Nearby"}) {
                File[] fs = new File(root, d).listFiles();
                if (fs == null) continue;
                for (File f : fs) {
                    Long id = idOf(f.getName());
                    if (id == null || !f.isFile() || !candidates.contains(id)) continue;
                    if (seenPaths.add(f.getAbsolutePath())) items.add(new Item(id, f.length(), f, null));
                }
            }
        }

        // 2) MediaStore entries (Android 10+ without direct file access, or files the scanner already knows)
        List<String> names = new ArrayList<>();
        for (Long id : candidates) names.add(String.valueOf(id));
        for (int i = 0; i < names.size(); i += 100) {
            List<String> part = names.subList(i, Math.min(names.size(), i + 100));
            StringBuilder q = new StringBuilder(MediaStore.MediaColumns.DISPLAY_NAME + " IN (");
            for (int k = 0; k < part.size(); k++) q.append(k == 0 ? "?" : ",?");
            q.append(")");
            try (Cursor cur = c.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATA},
                    q.toString(), part.toArray(new String[0]), null)) {
                while (cur != null && cur.moveToNext()) {
                    Long id = idOf(cur.getString(1));
                    if (id == null || !candidates.contains(id)) continue;
                    String path = cur.isNull(3) ? null : cur.getString(3);
                    if (path != null && seenPaths.contains(path)) continue;   // already counted as a plain file
                    if (path != null) seenPaths.add(path);
                    Uri u = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cur.getLong(0));
                    items.add(new Item(id, cur.isNull(2) ? 0 : cur.getLong(2), null, u));
                }
            } catch (Throwable t) {
                Log.w(TAG, "mediastore scan: " + t);
            }
        }
        return new Result(items);
    }

    /** "123456789" or "123456789.tmp" or ".123456789" -> 123456789, anything else -> null. */
    private static Long idOf(String name) {
        if (name == null) return null;
        String n = name.startsWith(".") ? name.substring(1) : name;
        int dot = n.indexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        if (n.isEmpty() || n.length() > 19) return null;
        for (int i = 0; i < n.length(); i++) if (n.charAt(i) < '0' || n.charAt(i) > '9') return null;
        try {
            return Long.parseLong(n);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Deletes the leftovers. Everything is re-checked right before deleting, so a transfer that starts in
     * the meantime is never touched. Returns the number of bytes really freed.
     */
    public static long clean(Context c) {
        c = c.getApplicationContext();
        Result r = scan(c);
        long freed = 0;
        List<String> scan = new ArrayList<>();
        List<Long> gone = new ArrayList<>();
        Set<Long> busy = inUse(c);
        for (Item it : r.items) {
            if (busy.contains(it.id)) continue;
            boolean ok = false;
            try {
                if (it.file != null) {
                    ok = !it.file.exists() || it.file.delete();
                    if (ok) scan.add(it.file.getAbsolutePath());
                } else if (it.uri != null) {
                    ok = c.getContentResolver().delete(it.uri, null, null) > 0;
                }
            } catch (Throwable t) {
                Log.w(TAG, "delete failed: " + t);
            }
            if (ok) {
                freed += it.bytes;
                gone.add(it.id);
            }
        }
        if (!scan.isEmpty()) MediaScannerConnection.scanFile(c, scan.toArray(new String[0]), null, null);
        // ids whose file is gone no longer need to stay in the ledger
        Prefs.ledgerRemove(c, gone);
        return freed;
    }

    /** "0 B", "12.4 KB", "356 MB", "1.28 GB". */
    public static String format(long b) {
        if (b <= 0) return "0 MB";
        double kb = b / 1024.0, mb = kb / 1024.0, gb = mb / 1024.0;
        if (gb >= 1) return String.format(java.util.Locale.US, "%.2f GB", gb);
        if (mb >= 1) return String.format(java.util.Locale.US, mb >= 100 ? "%.0f MB" : "%.1f MB", mb);
        if (kb >= 1) return String.format(java.util.Locale.US, "%.0f KB", kb);
        return b + " B";
    }
}
