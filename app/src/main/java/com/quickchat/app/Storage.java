package com.quickchat.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Everything received through QuickChat is stored in  [Internal storage]/QuickChat/<Category>.
 * With "All files access" the real top-level QuickChat folder is used. Without it Android only
 * allows MediaStore folders, so files go to Pictures/QuickChat, Movies/QuickChat, Music/QuickChat
 * and Download/QuickChat.
 */
public class Storage {
    public static final String ROOT = "QuickChat";
    public static final String AUTHORITY_SUFFIX = ".fileprovider";

    public static boolean hasAllFilesAccess() {
        return Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
    }

    /** Intent that opens the "All files access" screen of this app. */
    public static Intent allFilesIntent(Context c) {
        Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
        i.setData(Uri.parse("package:" + c.getPackageName()));
        return i;
    }

    public static String category(String mime, String name, boolean voice) {
        if (voice) return "Voice";
        String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".apk") || n.endsWith(".apks") || n.endsWith(".xapk")
                || m.equals("application/vnd.android.package-archive")) return "APKs";
        if (m.startsWith("image/")) return "Images";
        if (m.startsWith("video/")) return "Videos";
        if (m.startsWith("audio/")) return "Audio";
        return "Documents";
    }

    private static String mediaStoreDir(String cat) {
        switch (cat) {
            case "Images":
                return Environment.DIRECTORY_PICTURES + "/" + ROOT;
            case "Videos":
                return Environment.DIRECTORY_MOVIES + "/" + ROOT;
            case "Audio":
            case "Voice":
                return Environment.DIRECTORY_MUSIC + "/" + ROOT + ("Voice".equals(cat) ? "/Voice" : "");
            default:
                return Environment.DIRECTORY_DOWNLOADS + "/" + ROOT + "/" + cat;
        }
    }

    private static Uri collection(String cat) {
        switch (cat) {
            case "Images":
                return MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            case "Videos":
                return MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            case "Audio":
            case "Voice":
                return MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            default:
                return MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        }
    }

    /**
     * Copies the stream into the QuickChat folder and returns a content:// uri that can be
     * opened with ACTION_VIEW.
     */
    public static String save(Context c, InputStream in, String name, String mime, boolean voice)
            throws IOException {
        final String cat = category(mime, name, voice);
        if (hasAllFilesAccess()) {
            File dir = new File(Environment.getExternalStorageDirectory(), ROOT + "/" + cat);
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdir failed");
            File out = unique(dir, name);
            try (OutputStream os = new FileOutputStream(out)) {
                copy(in, os);
            } catch (IOException e) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                throw e;
            }
            MediaScannerConnection.scanFile(c, new String[]{out.getAbsolutePath()},
                    new String[]{mime}, null);
            return FileProvider.getUriForFile(c, c.getPackageName() + AUTHORITY_SUFFIX, out).toString();
        }

        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        if (mime != null) cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, mediaStoreDir(cat));
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri dest = c.getContentResolver().insert(collection(cat), cv);
        if (dest == null) throw new IOException("insert failed");
        try (OutputStream os = c.getContentResolver().openOutputStream(dest)) {
            if (os == null) throw new IOException("no output");
            copy(in, os);
        } catch (IOException e) {
            c.getContentResolver().delete(dest, null, null);
            throw e;
        }
        cv.clear();
        cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
        c.getContentResolver().update(dest, cv, null, null);
        return dest.toString();
    }

    /**
     * Moves (renames) a file that Nearby Connections just received into the QuickChat folder.
     * Only possible with "All files access"; returns null when a move is not possible so the caller
     * falls back to copying.
     */
    public static String moveIn(Context c, Uri src, File javaFile, String name, String mime, boolean voice) {
        if (!hasAllFilesAccess()) return null;
        try {
            File from = null;
            if (javaFile != null && javaFile.isFile()) {
                from = javaFile;
            } else if (src != null) {
                if ("file".equals(src.getScheme())) {
                    from = new File(src.getPath());
                } else {
                    try (android.database.Cursor cur = c.getContentResolver().query(src,
                            new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
                        if (cur != null && cur.moveToFirst() && !cur.isNull(0)) from = new File(cur.getString(0));
                    }
                }
            }
            if (from == null || !from.isFile()) return null;
            String cat = category(mime, name, voice);
            File dir = new File(Environment.getExternalStorageDirectory(), ROOT + "/" + cat);
            if (!dir.exists() && !dir.mkdirs()) return null;
            File out = unique(dir, name);
            if (!from.renameTo(out)) return null;
            MediaScannerConnection.scanFile(c, new String[]{out.getAbsolutePath()}, new String[]{mime}, null);
            return FileProvider.getUriForFile(c, c.getPackageName() + AUTHORITY_SUFFIX, out).toString();
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ shared folders

    /** Received folders live in  [Internal storage]/QuickChat/folders/<folder name>/... */
    public static final String FOLDERS = "folders";

    /** Where received folders are stored (real path, also without "All files access": Download/QuickChat/folders). */
    public static File foldersRoot() {
        File base = hasAllFilesAccess() ? Environment.getExternalStorageDirectory()
                : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return new File(base, ROOT + "/" + FOLDERS);
    }

    /** Folder name that does not exist yet: "Photos", "Photos (1)", "Photos (2)" ... */
    public static String uniqueFolderName(String name) {
        File root = foldersRoot();
        if (!new File(root, name).exists()) return name;
        int i = 1;
        while (new File(root, name + " (" + i + ")").exists()) i++;
        return name + " (" + i + ")";
    }

    /** Makes a file name from the other phone safe: no path tricks, no forbidden characters. */
    public static String safeName(String n) {
        if (n == null) return "file";
        String s = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (s.equals(".") || s.equals("..")) s = "_";
        return s.isEmpty() ? "file" : s;
    }

    /**
     * Cleans the relative path sent by the other phone ("a/b/c.txt"). Every part is made safe, "." / ".."
     * and empty parts are dropped, so a received folder can never write outside its own folder.
     */
    public static String cleanRel(String rel, String fallbackName) {
        StringBuilder sb = new StringBuilder();
        if (rel != null) {
            for (String part : rel.split("[/\\\\]")) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) continue;
                if (sb.length() > 0) sb.append('/');
                sb.append(safeName(part));
            }
        }
        return sb.length() == 0 ? safeName(fallbackName) : sb.toString();
    }

    /** Plain file behind a Nearby temp payload (null if it cannot be found). */
    private static File tempFile(Context c, Uri src, File javaFile) {
        try {
            if (javaFile != null && javaFile.isFile()) return javaFile;
            if (src == null) return null;
            if ("file".equals(src.getScheme())) return new File(src.getPath());
            try (android.database.Cursor cur = c.getContentResolver().query(src,
                    new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
                if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return new File(cur.getString(0));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Saves one file of a received folder to  QuickChat/folders/<folder>/<rel>.
     * With "All files access" the temp file is MOVED (instant, no extra space, even for 10 GB folders);
     * otherwise it is copied through MediaStore (Download/QuickChat/folders/...).
     * The caller deletes the temp file afterwards (a moved temp file is simply gone).
     *
     * @return real path of the saved file
     */
    public static String saveInFolder(Context c, String folder, String rel, String mime,
                                      Uri src, File javaFile) throws IOException {
        int slash = rel.lastIndexOf('/');
        String sub = slash < 0 ? "" : rel.substring(0, slash);
        String leaf = slash < 0 ? rel : rel.substring(slash + 1);

        if (hasAllFilesAccess()) {
            File dir = new File(foldersRoot(), folder + (sub.isEmpty() ? "" : "/" + sub));
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("mkdir failed");
            File out = unique(dir, leaf);
            File from = tempFile(c, src, javaFile);
            if (from != null && from.renameTo(out)) return out.getAbsolutePath();
            try (InputStream in = openTemp(c, src, javaFile); OutputStream os = new FileOutputStream(out)) {
                copy(in, os);
            } catch (IOException e) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                throw e;
            }
            return out.getAbsolutePath();
        }

        String relDir = Environment.DIRECTORY_DOWNLOADS + "/" + ROOT + "/" + FOLDERS + "/" + folder
                + (sub.isEmpty() ? "" : "/" + sub);
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, leaf);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mime == null ? "application/octet-stream" : mime);
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relDir);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri dest = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
        if (dest == null) throw new IOException("insert failed");
        try (InputStream in = openTemp(c, src, javaFile); OutputStream os = c.getContentResolver().openOutputStream(dest)) {
            if (os == null) throw new IOException("no output");
            copy(in, os);
        } catch (IOException e) {
            c.getContentResolver().delete(dest, null, null);
            throw e;
        }
        cv.clear();
        cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
        c.getContentResolver().update(dest, cv, null, null);
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                ROOT + "/" + FOLDERS + "/" + folder + "/" + rel).getAbsolutePath();
    }

    private static InputStream openTemp(Context c, Uri src, File javaFile) throws IOException {
        InputStream in = null;
        if (src != null) in = c.getContentResolver().openInputStream(src);
        else if (javaFile != null) in = new java.io.FileInputStream(javaFile);
        if (in == null) throw new IOException("no input");
        return in;
    }

    /** Deletes a received folder with everything inside it. */
    public static boolean deleteFolder(Context c, String path) {
        if (path == null) return false;
        File dir = new File(path.startsWith("file:") ? Uri.parse(path).getPath() : path);
        // safety: only ever delete inside QuickChat/folders
        try {
            String canon = dir.getCanonicalPath();
            boolean inside = canon.contains("/" + ROOT + "/" + FOLDERS + "/");
            if (!inside) return false;
        } catch (IOException e) {
            return false;
        }
        java.util.List<String> paths = new java.util.ArrayList<>();
        boolean ok = deleteTree(dir, paths);
        if (!paths.isEmpty()) {
            MediaScannerConnection.scanFile(c, paths.toArray(new String[0]), null, null);
        }
        return ok;
    }

    private static boolean deleteTree(File f, java.util.List<String> paths) {
        boolean ok = true;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) ok &= deleteTree(k, paths);
        if (!f.isDirectory()) paths.add(f.getAbsolutePath());
        return (f.delete() || !f.exists()) && ok;
    }

    /** Removes the file behind a saved uri from the phone storage. Returns true if it is gone. */
    public static boolean deleteFile(Context c, String uriStr) {
        if (uriStr == null) return false;
        try {
            Uri u = Uri.parse(uriStr);
            if ("file".equals(u.getScheme())) {
                File f = new File(u.getPath());
                return !f.exists() || f.delete();
            }
            String auth = u.getAuthority();
            if (auth != null && auth.endsWith(AUTHORITY_SUFFIX)) {
                // FileProvider uri: /storage/... (external-path) or /internal/... (files-path)
                java.util.List<String> seg = u.getPathSegments();
                if (seg.size() < 2) return false;
                StringBuilder rel = new StringBuilder();
                for (int i = 1; i < seg.size(); i++) rel.append('/').append(seg.get(i));
                File base = "storage".equals(seg.get(0)) ? Environment.getExternalStorageDirectory()
                        : c.getFilesDir();
                File f = new File(base, rel.toString());
                boolean ok = !f.exists() || f.delete();
                if (ok) MediaScannerConnection.scanFile(c, new String[]{f.getAbsolutePath()}, null, null);
                return ok;
            }
            return c.getContentResolver().delete(u, null, null) > 0;
        } catch (Throwable e) {
            return false;
        }
    }

    private static File unique(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        int i = 1;
        while (f.exists()) f = new File(dir, base + " (" + (i++) + ")" + ext);
        return f;
    }

    /** 2 MB buffer: much faster than 64 KB when saving multi-GB files. */
    public static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[2 * 1024 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }
}
