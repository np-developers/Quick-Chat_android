package com.quickchat.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Shares my profile (name + photo) with the Files app, both ways, so the two apps always show the same profile.
 * Only the Files app (and this app) may use it. The Files app listens to {@link #URI} to redraw at once.
 *
 * query(URI)            -> name, has_photo, photo_ver, custom_name
 * call("get_photo")     -> {"photo": byte[]} (JPEG) or {} when there is no photo
 * call("set_name", n)   -> changes the name
 * call("set_photo")     -> {"photo": byte[]} (square JPEG) replaces the photo
 * call("remove_photo")  -> removes the photo
 */
public class ProfileProvider extends ContentProvider {
    public static final String AUTH = "com.quickchat.app.profile";
    public static final Uri URI = Uri.parse("content://" + AUTH + "/profile");
    private static final String FILES_PKG = "com.fm.files";

    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public boolean onCreate() {
        return true;
    }

    private boolean allowed() {
        android.content.Context c = getContext();
        if (c == null) return false;
        String p = getCallingPackage();
        if (p == null) {
            // call() has no calling package on some versions: check the uid instead
            String[] l = c.getPackageManager().getPackagesForUid(android.os.Binder.getCallingUid());
            if (l != null) for (String x : l) if (FILES_PKG.equals(x) || c.getPackageName().equals(x)) return true;
            return false;
        }
        return FILES_PKG.equals(p) || c.getPackageName().equals(p);
    }


    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection,
                        @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        if (!allowed() || getContext() == null) return null;
        android.content.Context c = getContext();
        MatrixCursor m = new MatrixCursor(new String[]{"name", "has_photo", "photo_ver", "custom_name"});
        m.addRow(new Object[]{Prefs.myName(c), Prefs.hasPhoto(c) ? 1 : 0, Prefs.photoVersion(c),
                Prefs.hasCustomName(c) ? 1 : 0});
        m.setNotificationUri(c.getContentResolver(), URI);
        return m;
    }

    @Nullable
    @Override
    public Bundle call(@NonNull String method, @Nullable String arg, @Nullable Bundle extras) {
        android.content.Context c = getContext();
        Bundle out = new Bundle();
        if (c == null || !allowed()) return out;
        switch (method) {
            case "get_photo": {
                File f = Prefs.photoFile(c);
                if (f.exists() && f.length() < 2_000_000) {
                    try (InputStream in = new FileInputStream(f)) {
                        ByteArrayOutputStream bo = new ByteArrayOutputStream((int) f.length());
                        byte[] buf = new byte[32 * 1024];
                        int r;
                        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
                        out.putByteArray("photo", bo.toByteArray());
                    } catch (Exception ignored) {
                    }
                }
                return out;
            }
            case "set_name":
                if (arg != null && !arg.trim().isEmpty()) {
                    Prefs.setMyName(c, arg);
                    main.post(() -> {
                        NearbyManager nm = NearbyManager.get();
                        if (nm != null) nm.restartAdvertising();
                    });
                    out.putBoolean("ok", true);
                }
                return out;
            case "set_photo": {
                byte[] b = extras == null ? null : extras.getByteArray("photo");
                if (b == null || b.length == 0 || b.length > 2_000_000) return out;
                try (FileOutputStream fo = new FileOutputStream(Prefs.photoFile(c))) {
                    fo.write(b);
                } catch (Exception e) {
                    return out;
                }
                Prefs.bumpPhotoVersion(c);
                main.post(() -> {
                    NearbyManager nm = NearbyManager.get();
                    if (nm != null) nm.broadcastMyPhoto();
                });
                out.putBoolean("ok", true);
                return out;
            }
            case "remove_photo":
                Prefs.photoFile(c).delete();
                Prefs.bumpPhotoVersion(c);
                main.post(() -> {
                    NearbyManager nm = NearbyManager.get();
                    if (nm != null) nm.broadcastMyPhoto();
                });
                out.putBoolean("ok", true);
                return out;
            default:
                return out;
        }
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        return "vnd.android.cursor.item/vnd.quickchat.profile";
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues values) {
        return null;
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String selection, @Nullable String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(@NonNull Uri uri, @Nullable ContentValues values, @Nullable String selection,
                      @Nullable String[] selectionArgs) {
        return 0;
    }
}
