package com.quickchat.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.util.LruCache;
import android.widget.ImageView;

import com.quickchat.app.data.AppDb;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Small async thumbnail loader for images and videos (no external library).
 * A private copy of every preview is kept in files/thumbs, so the preview is still shown
 * after the original file has been deleted from the phone.
 */
public class Thumbs {
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(
            (int) (Runtime.getRuntime().maxMemory() / 1024 / 10)) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
            return b.getByteCount() / 1024;
        }
    };

    private static final Set<Long> SAVING = ConcurrentHashMap.newKeySet();

    /** true if the file behind this uri can still be opened (not deleted / moved). */
    public static boolean available(Context c, String uri) {
        if (uri == null) return false;
        try (AssetFileDescriptor fd = c.getContentResolver().openAssetFileDescriptor(Uri.parse(uri), "r")) {
            return fd != null;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * @param thumbPath saved preview of this message (may be null)
     * @param msgId     message id; when > 0 and no saved preview exists yet, one is created and stored
     */
    public static void load(ImageView iv, String uriStr, String thumbPath, long msgId, boolean video, int reqPx) {
        load(iv, uriStr, thumbPath, msgId, video, reqPx, null);
    }

    /** @param onBitmap called on the UI thread with the bitmap that was put into the view (may be null) */
    public static void load(ImageView iv, String uriStr, String thumbPath, long msgId, boolean video, int reqPx,
                            java.util.function.Consumer<Bitmap> onBitmap) {
        final String key = uriStr + "@" + reqPx;
        iv.setTag(key);
        Bitmap hit = CACHE.get(key);
        if (hit != null) {
            iv.setImageBitmap(hit);
            if (onBitmap != null) onBitmap.accept(hit);
            return;
        }
        iv.setImageDrawable(null);
        final Context c = iv.getContext().getApplicationContext();
        AppDb.THUMB.execute(() -> {
            // the row was scrolled away / re-bound before we even started: nothing to do
            if (!key.equals(iv.getTag())) return;
            Bitmap b = null;
            try {
                b = video ? videoFrame(c, Uri.parse(uriStr), reqPx) : decode(c, Uri.parse(uriStr), reqPx);
            } catch (Throwable ignored) {
            }
            if (b != null && msgId > 0 && thumbPath == null && reqPx >= 600 && SAVING.add(msgId)) {
                final String p = save(c, b);
                if (p != null) AppDb.IO.execute(() -> AppDb.get(c).messages().setThumb(msgId, p));
            }
            if (b == null && thumbPath != null && new File(thumbPath).exists()) {
                try {
                    b = BitmapFactory.decodeFile(thumbPath);
                } catch (Throwable ignored) {
                }
            }
            final Bitmap bmp = b;
            if (bmp == null) return;
            CACHE.put(key, bmp);
            iv.post(() -> {
                if (key.equals(iv.getTag())) {
                    iv.setImageBitmap(bmp);
                    if (onBitmap != null) onBitmap.accept(bmp);
                }
            });
        });
    }

    /** Creates + saves a preview (used right after a file is sent / received). Returns its path or null. */
    public static String create(Context c, String uriStr, boolean video) {
        try {
            Uri u = Uri.parse(uriStr);
            Bitmap b = video ? videoFrame(c, u, 640) : decode(c, u, 640);
            return b == null ? null : save(c, b);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String save(Context c, Bitmap b) {
        File dir = new File(c.getFilesDir(), "thumbs");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File f = new File(dir, UUID.randomUUID() + ".jpg");
        try (FileOutputStream o = new FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.JPEG, 80, o);
            return f.getAbsolutePath();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return null;
        }
    }

    private static Bitmap decode(Context c, Uri u, int req) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            BitmapFactory.decodeStream(in, null, o);
        }
        int sample = 1;
        while (o.outWidth / (sample * 2) >= req && o.outHeight / (sample * 2) >= req) sample *= 2;
        return decodeSampled(c, u, sample);
    }

    /** Full screen viewer: longest side stays below maxDim. */
    public static Bitmap decodeMax(Context c, Uri u, int maxDim) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            BitmapFactory.decodeStream(in, null, o);
        }
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > maxDim) sample *= 2;
        return decodeSampled(c, u, sample);
    }

    private static Bitmap decodeSampled(Context c, Uri u, int sample) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b;
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            b = BitmapFactory.decodeStream(in, null, o);
        }
        if (b == null) return null;
        int rot = rotation(c, u);
        if (rot != 0) {
            Matrix m = new Matrix();
            m.postRotate(rot);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            b = r;
        }
        return b;
    }

    private static int rotation(Context c, Uri u) {
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            if (in == null) return 0;
            int o = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static Bitmap videoFrame(Context c, Uri u, int req) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(c, u);
            Bitmap f = r.getFrameAtTime(0);
            if (f == null) return null;
            float s = (float) req / Math.max(f.getWidth(), f.getHeight());
            if (s >= 1f) return f;
            return Bitmap.createScaledBitmap(f, Math.round(f.getWidth() * s), Math.round(f.getHeight() * s), true);
        } finally {
            r.release();
        }
    }
}
