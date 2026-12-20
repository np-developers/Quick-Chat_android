package com.quickchat.app;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import androidx.core.content.FileProvider;
import androidx.lifecycle.MutableLiveData;

import com.quickchat.app.data.AppDb;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Files / text that another app shared to QuickChat (system Share button).
 * Lives here (not in an activity) so it survives while the user connects to a phone: once the
 * link is up, ChatActivity takes the items and sends them by itself.
 *
 * Shared Uris carry only a temporary read grant, so every file is also copied into our cache in
 * the background; sending uses that copy as soon as it is ready.
 */
public final class ShareHolder {
    /** Files app -> QuickChat: real paths of files / folders in EXTRA_PATHS (String[]) */
    public static final String ACTION_SEND_PATHS = "com.quickchat.app.action.SEND_PATHS";
    public static final String EXTRA_PATHS = "paths";
    public static final int MAX_FILES = 50;
    /** the Files app can hand over whole selections (folders count as one item) */
    public static final int MAX_PATHS = 2000;

    public static class Item {
        public final Uri original;
        public volatile Uri local;          // our own copy (FileProvider uri) once the copy is done
        public String name = "file";
        public long size;
        public String mime;
        public String cat;
        /** from the Files app: real path of the file / folder (no private copy, folders go as folders) */
        public File path;
        public boolean folder;
        public volatile int count;          // files inside a folder (filled in the background)

        Item(Uri u) {
            original = u;
        }

        /** Uri to send: the private copy when ready, else the shared one. */
        public Uri sendUri() {
            Uri l = local;
            return l != null ? l : original;
        }
    }

    private static final List<Item> ITEMS = new ArrayList<>();
    private static String text;                    // plain text / link shared (no files)
    private static String targetDevice;            // phone the user picked: auto-send once connected
    private static String batch;                   // cache folder of the current share
    /** Bumped on every change - the share screen redraws its "selected files" card. */
    public static final MutableLiveData<Integer> changed = new MutableLiveData<>(0);
    private static int version = 0;
    private static int generation = 0;             // +1 for every new share (not for removals)

    private ShareHolder() {
    }

    // ------------------------------------------------------------------ read

    public static synchronized boolean active() {
        return !ITEMS.isEmpty() || (text != null && !text.isEmpty());
    }

    public static synchronized List<Item> items() {
        return new ArrayList<>(ITEMS);
    }

    public static synchronized String text() {
        return text;
    }

    public static synchronized int generation() {
        return generation;
    }

    public static synchronized String target() {
        return targetDevice;
    }

    public static synchronized void setTarget(String deviceId) {
        targetDevice = deviceId;
    }

    // ------------------------------------------------------------------ fill / clear

    /** Reads a SEND / SEND_MULTIPLE intent. Returns false when it carries nothing we can send. */
    public static boolean fromIntent(Context c, Intent in) {
        if (in == null) return false;
        String a = in.getAction();
        if (!Intent.ACTION_SEND.equals(a) && !Intent.ACTION_SEND_MULTIPLE.equals(a)) return false;

        List<Uri> uris = new ArrayList<>();
        try {
            if (Intent.ACTION_SEND.equals(a)) {
                Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            } else {
                ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (l != null) uris.addAll(l);
            }
        } catch (Exception ignored) {
        }
        // some apps only fill ClipData
        ClipData cd = in.getClipData();
        if (uris.isEmpty() && cd != null) {
            for (int i = 0; i < cd.getItemCount(); i++) {
                Uri u = cd.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        }
        CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);

        synchronized (ShareHolder.class) {
            ITEMS.clear();
            targetDevice = null;
            batch = String.valueOf(System.currentTimeMillis());
            generation++;
            text = null;
            for (Uri u : uris) {
                if (ITEMS.size() >= MAX_FILES) break;
                boolean dup = false;
                for (Item x : ITEMS) if (x.original.equals(u)) dup = true;
                if (dup) continue;
                ITEMS.add(describe(c, u));
            }
            if (ITEMS.isEmpty() && t != null && t.toString().trim().length() > 0) {
                text = t.toString().trim();
            }
        }
        notifyChanged();
        if (!ITEMS.isEmpty()) copyAll(c);
        return active();
    }

    /**
     * Files and folders from the Files app, as real paths (a Uri list would be too big for a large selection).
     * Nothing is copied: both apps have All files access, a folder is sent as a folder.
     */
    public static boolean fromPaths(Context c, String[] paths) {
        if (paths == null || paths.length == 0) return false;
        final List<Item> dirs = new ArrayList<>();
        synchronized (ShareHolder.class) {
            ITEMS.clear();
            targetDevice = null;
            batch = null;
            generation++;
            text = null;
            for (String p : paths) {
                if (ITEMS.size() >= MAX_PATHS) break;
                if (p == null) continue;
                File f = new File(p);
                if (!f.exists()) continue;
                boolean dup = false;
                for (Item x : ITEMS) if (f.equals(x.path)) dup = true;
                if (dup) continue;
                Item it = new Item(Uri.fromFile(f));
                it.path = f;
                it.name = f.getName();
                if (f.isDirectory()) {
                    it.folder = true;
                    it.cat = "Folders";
                    dirs.add(it);
                } else {
                    it.size = f.length();
                    String ext = android.webkit.MimeTypeMap.getFileExtensionFromUrl(f.getName());
                    it.mime = ext == null ? null : android.webkit.MimeTypeMap.getSingleton()
                            .getMimeTypeFromExtension(ext.toLowerCase(java.util.Locale.ROOT));
                    it.cat = Storage.category(it.mime, it.name, false);
                }
                ITEMS.add(it);
            }
        }
        notifyChanged();
        if (!dirs.isEmpty()) {
            // folder sizes can take a moment: counted in the background, the list refreshes by itself
            AppDb.COPY.execute(() -> {
                for (Item d : dirs) {
                    long[] st = new long[2];
                    stat(d.path, st, 0);
                    d.size = st[0];
                    d.count = (int) Math.min(Integer.MAX_VALUE, st[1]);
                }
                notifyChanged();
            });
        }
        return active();
    }

    private static void stat(File dir, long[] st, int depth) {
        if (depth > 24) return;
        File[] l = dir.listFiles();
        if (l == null) return;
        for (File f : l) {
            if (f.isDirectory()) stat(f, st, depth + 1);
            else {
                st[0] += f.length();
                st[1]++;
            }
        }
    }

    private static Item describe(Context c, Uri u) {
        Item it = new Item(u);
        if ("file".equals(u.getScheme()) && u.getPath() != null) {
            File f = new File(u.getPath());
            it.name = f.getName();
            it.size = f.length();
        } else {
            try (Cursor q = c.getContentResolver().query(u, null, null, null, null)) {
                if (q != null && q.moveToFirst()) {
                    int ni = q.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int si = q.getColumnIndex(OpenableColumns.SIZE);
                    if (ni >= 0 && !q.isNull(ni)) it.name = q.getString(ni);
                    if (si >= 0 && !q.isNull(si)) it.size = q.getLong(si);
                }
            } catch (Exception ignored) {
            }
        }
        try {
            it.mime = c.getContentResolver().getType(u);
        } catch (Exception ignored) {
        }
        it.cat = Storage.category(it.mime, it.name, false);
        return it;
    }

    public static synchronized void remove(Item it) {
        ITEMS.remove(it);
        notifyChangedLocked();
    }

    /** Nothing is shared any more (user cleared / sent / left). */
    public static void clear(Context c) {
        final String b;
        synchronized (ShareHolder.class) {
            ITEMS.clear();
            text = null;
            targetDevice = null;
            b = batch;
            batch = null;
        }
        notifyChanged();
        final Context app = c.getApplicationContext();
        // nothing was sent: the private copies are not needed
        if (b != null) AppDb.COPY.execute(() -> deleteDir(new File(dir(app), b)));
    }

    /**
     * Hands over everything that is waiting and empties the holder (so it is sent exactly once).
     * The private copies stay on disk until the next share - the transfer reads them after this call.
     */
    public static synchronized Taken take() {
        Taken t = new Taken();
        t.items = new ArrayList<>(ITEMS);
        t.text = text;
        ITEMS.clear();
        text = null;
        targetDevice = null;
        batch = null;
        notifyChangedLocked();
        return t;
    }

    public static class Taken {
        public List<Item> items;
        public String text;

        public boolean isEmpty() {
            return (items == null || items.isEmpty()) && (text == null || text.isEmpty());
        }
    }

    // ------------------------------------------------------------------ private copies

    private static File dir(Context c) {
        return new File(c.getCacheDir(), "share");
    }

    /** Old shares (older than a day) are removed; a share that is still being sent is never touched. */
    private static void cleanOld(File root) {
        File[] l = root.listFiles();
        if (l == null) return;
        long limit = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        for (File f : l) {
            if (f.lastModified() < limit) {
                deleteDir(f);
            }
        }
    }

    private static void deleteDir(File d) {
        File[] l = d.listFiles();
        if (l != null) for (File f : l) {
            if (f.isDirectory()) deleteDir(f);
            f.delete();
        }
        d.delete();
    }

    private static void copyAll(Context c) {
        final Context app = c.getApplicationContext();
        final List<Item> list = items();
        final String b = batch;
        AppDb.COPY.execute(() -> {
            cleanOld(dir(app));
            int n = 0;
            for (Item it : list) {
                if (it.path != null) continue;      // from the Files app: read straight from its real path
                try {
                    // one folder per file: two files with the same name never overwrite each other
                    File d = new File(new File(dir(app), b), String.valueOf(n++));
                    d.mkdirs();
                    File out = new File(d, it.name.replace('/', '_'));
                    try (InputStream in = app.getContentResolver().openInputStream(it.original);
                         OutputStream os = new FileOutputStream(out)) {
                        if (in == null) continue;
                        byte[] buf = new byte[256 * 1024];
                        int r;
                        while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                    }
                    it.local = FileProvider.getUriForFile(app, app.getPackageName() + ".fileprovider", out);
                } catch (Exception ignored) {
                    // copy failed: the original Uri is still used while its grant lasts
                }
            }
        });
    }

    // ------------------------------------------------------------------ change signal

    private static void notifyChanged() {
        synchronized (ShareHolder.class) {
            notifyChangedLocked();
        }
    }

    private static void notifyChangedLocked() {
        version++;
        changed.postValue(version);
    }
}
