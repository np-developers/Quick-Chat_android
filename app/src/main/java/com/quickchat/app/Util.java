package com.quickchat.app;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;
import android.text.format.DateUtils;
import android.view.LayoutInflater;
import android.view.View;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.quickchat.app.data.MessageEntity;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.function.Consumer;

public class Util {
    public static String size(long b) {
        if (b < 1024) return b + " B";
        double k = b / 1024.0;
        if (k < 1024) return String.format(Locale.US, "%.1f KB", k);
        double m = k / 1024.0;
        if (m < 1024) return String.format(Locale.US, "%.1f MB", m);
        return String.format(Locale.US, "%.2f GB", m / 1024.0);
    }

    /** Chat list stamp like Google Messages: "1:12 pm" today, "Tue" this week, "12 Sep", "12/09/25". */
    public static String time(long t) {
        Locale l = Locale.getDefault();
        if (DateUtils.isToday(t)) {
            return new SimpleDateFormat("h:mm a", l).format(new Date(t)).replace("AM", "am").replace("PM", "pm");
        }
        java.util.Calendar mid = java.util.Calendar.getInstance();
        mid.set(java.util.Calendar.HOUR_OF_DAY, 0);
        mid.set(java.util.Calendar.MINUTE, 0);
        mid.set(java.util.Calendar.SECOND, 0);
        mid.set(java.util.Calendar.MILLISECOND, 0);
        if (t >= mid.getTimeInMillis() - 5 * DateUtils.DAY_IN_MILLIS) {
            return new SimpleDateFormat("EEE", l).format(new Date(t));
        }
        java.util.Calendar a = java.util.Calendar.getInstance(), b = java.util.Calendar.getInstance();
        a.setTimeInMillis(t);
        boolean sameYear = a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR);
        return new SimpleDateFormat(sameYear ? "d MMM" : "dd/MM/yy", l).format(new Date(t));
    }

    private static final int[] AVATAR_COLORS = {0xFF5DB975, 0xFF4DC7E0, 0xFFF75FB4, 0xFFEE6C5F,
            0xFFA35BF0, 0xFFF2A33A, 0xFF5C8DF6, 0xFF26A69A};

    /** Round coloured avatar with the first letter; the colour follows the name (like Google Messages). */
    public static void styleAvatar(android.widget.TextView tv, String name) {
        int h = name == null ? 0 : Math.abs(name.trim().toLowerCase(Locale.ROOT).hashCode());
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(AVATAR_COLORS[h % AVATAR_COLORS.length]);
        tv.setBackground(g);
        tv.setTextColor(android.graphics.Color.WHITE);
        tv.setText(initial(name));
    }

    /** Same, but shows the other phone's profile photo when it has sent one. */
    public static void styleAvatar(android.widget.TextView tv, String name, String deviceId) {
        android.graphics.Bitmap b = deviceId == null ? null : PeerPhotos.get(tv.getContext(), deviceId);
        if (b == null) {
            styleAvatar(tv, name);
            return;
        }
        androidx.core.graphics.drawable.RoundedBitmapDrawable d =
                androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(tv.getResources(), b);
        d.setCircular(true);
        tv.setBackground(d);
        tv.setText("");
    }

    /** Google Messages style separator: "Saturday 20 Jun - 9:00 pm", "Yesterday - 5:14 pm". */
    public static String dayLabel(long t) {
        String hm = new SimpleDateFormat("h:mm a", Locale.getDefault()).format(new Date(t))
                .replace("AM", "am").replace("PM", "pm");
        String day;
        if (DateUtils.isToday(t)) day = "Today";
        else if (DateUtils.isToday(t + DateUtils.DAY_IN_MILLIS)) day = "Yesterday";
        else {
            boolean sameYear = new SimpleDateFormat("yyyy", Locale.US).format(new Date(t))
                    .equals(new SimpleDateFormat("yyyy", Locale.US).format(new Date()));
            day = new SimpleDateFormat(sameYear ? "EEEE dd MMM" : "EEEE dd MMM yyyy", Locale.getDefault())
                    .format(new Date(t));
        }
        return day + " \u2022 " + hm;
    }

    /** One line description of a message (chat list, etc). */
    public static String preview(MessageEntity m) {
        if (m.type == MessageEntity.TEXT) {
            String t = m.text == null ? "" : m.text;
            return t.length() > 300 ? t.substring(0, 300) : t;
        }
        if (m.type == MessageEntity.VOICE) return "Voice message";
        if (m.type == MessageEntity.FOLDER) return "Folder: " + (m.fileName == null ? "" : m.fileName);
        String cat = Storage.category(m.mime, m.fileName, false);
        String label;
        if ("Images".equals(cat)) label = "Photo";
        else if ("Videos".equals(cat)) label = "Video";
        else label = m.fileName == null ? "File" : m.fileName;
        // file sent together with a message: "Photo: hello"
        if (m.text != null && !m.text.trim().isEmpty()) {
            String c = m.text.trim();
            if (c.length() > 250) c = c.substring(0, 250);
            return label + ": " + c;
        }
        return label;
    }

    /** "PDF", "DOCX", "ZIP" ... (max 4 letters) shown on the file card. */
    public static String ext(String name) {
        if (name == null) return "FILE";
        int i = name.lastIndexOf('.');
        if (i <= 0 || i >= name.length() - 1) return "FILE";
        String e = name.substring(i + 1).toUpperCase(Locale.ROOT);
        return e.length() > 4 ? e.substring(0, 4) : e;
    }

    /** Colour of the file card icon: each kind of file gets its own colour so files stand out at a glance. */
    public static int fileColor(String cat, String ext) {
        String e = ext == null ? "" : ext.toUpperCase(Locale.ROOT);
        String c;
        if ("APKs".equals(cat)) c = "#2E9E57";
        else if ("Images".equals(cat)) c = "#00897B";
        else if ("Videos".equals(cat)) c = "#C2185B";
        else if ("Audio".equals(cat) || "Voice".equals(cat)) c = "#8E44AD";
        else if (e.equals("PDF")) c = "#D93025";
        else if (e.startsWith("DOC") || e.equals("RTF") || e.equals("ODT")) c = "#1A73E8";
        else if (e.startsWith("XLS") || e.equals("CSV") || e.equals("ODS")) c = "#188038";
        else if (e.startsWith("PPT") || e.equals("ODP")) c = "#E8710A";
        else if (e.equals("ZIP") || e.equals("RAR") || e.equals("7Z") || e.equals("TAR") || e.equals("GZ")) c = "#B98600";
        else if (e.equals("TXT") || e.equals("MD") || e.equals("LOG")) c = "#5F6368";
        else c = "#546E7A";
        return android.graphics.Color.parseColor(c);
    }

    /** Opens a received / sent file: images, videos and audio inside the app, the rest with another app. */
    public static void openAttachment(Context c, String uri, String mime, String name, boolean voice) {
        openAttachment(c, uri, mime, name, voice, null);
    }

    /** Same, and when {@code deviceId} is given the viewer lets you swipe left / right through all pictures + videos of that chat. */
    public static void openAttachment(Context c, String uri, String mime, String name, boolean voice, String deviceId) {
        String cat = Storage.category(mime, name, voice);
        if (uri == null || !Thumbs.available(c, uri)) {
            String label = "Images".equals(cat) ? "Image" : "Videos".equals(cat) ? "Video"
                    : "Audio".equals(cat) ? "Audio" : "Voice".equals(cat) ? "Voice message" : "File";
            Toast.makeText(c, label + " not available", Toast.LENGTH_SHORT).show();
            return;
        }
        int kind = "Images".equals(cat) ? ViewerActivity.IMAGE : "Videos".equals(cat) ? ViewerActivity.VIDEO
                : ("Audio".equals(cat) || "Voice".equals(cat)) ? ViewerActivity.AUDIO : -1;
        if (kind < 0) {
            openFile(c, uri, mime);
            return;
        }
        Intent i = new Intent(c, ViewerActivity.class);
        i.putExtra(ViewerActivity.EX_URI, uri);
        i.putExtra(ViewerActivity.EX_NAME, name == null ? "" : name);
        i.putExtra(ViewerActivity.EX_KIND, kind);
        if (deviceId != null && kind != ViewerActivity.AUDIO) i.putExtra(ViewerActivity.EX_DEV, deviceId);
        c.startActivity(i);
    }

    /** Opens a received folder in the phone's Files app (falls back to showing its path). */
    public static void openFolder(Context c, String uriOrPath) {
        String path = uriOrPath.startsWith("file:") ? Uri.parse(uriOrPath).getPath() : uriOrPath;
        if (path == null) return;
        String base = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        if (!new java.io.File(path).isDirectory()) {
            Toast.makeText(c, "Folder not available", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            if (!path.startsWith(base + "/")) throw new IllegalStateException("outside storage");
            String docId = "primary:" + path.substring(base.length() + 1);
            Uri u = android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, android.provider.DocumentsContract.Document.MIME_TYPE_DIR);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            c.startActivity(i);
        } catch (Exception e) {
            Toast.makeText(c, "Saved in " + path.substring(Math.min(path.length(), base.length() + 1)),
                    Toast.LENGTH_LONG).show();
        }
    }

    public static String initial(String n) {
        if (n == null || n.trim().isEmpty()) return "?";
        return n.trim().substring(0, 1).toUpperCase();
    }

    // ---------- Files-style palette (same as the Files app) ----------
    // card = colorSurface, screen background = surface tinted with 8% of the theme colour (light AND dark),
    // raised bits (bars, sheets, pills) = colorSurfaceContainerHigh. Everything follows Dynamic colour.
    public static boolean isNight(Context c) {
        return (c.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }
    public static int surface(Context c) {
        return com.google.android.material.color.MaterialColors.getColor(c,
                com.google.android.material.R.attr.colorSurface, 0xFFFFFFFF);
    }
    public static int primary(Context c) {
        return com.google.android.material.color.MaterialColors.getColor(c,
                com.google.android.material.R.attr.colorPrimary, 0xFF6750A4);
    }
    /** screen background + status bar + navigation bar of the main screens */
    public static int bgColor(Context c) {
        return com.google.android.material.color.MaterialColors.layer(surface(c), primary(c), 0.08f);
    }
    /** cards sit on the tinted background: plain surface */
    public static int cardColor(Context c) { return surface(c); }
    /** raised bars / pills: a soft tonal step above the surface */
    public static int raisedColor(Context c) {
        return com.google.android.material.color.MaterialColors.getColor(c,
                com.google.android.material.R.attr.colorSurfaceContainerHigh, surface(c));
    }

    public static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density);
    }

    /**
     * Saves the picked image as the profile photo: centre-cropped square, 512 px JPEG, EXIF rotation handled.
     * Returns false if the image could not be read.
     */
    public static boolean saveProfilePhoto(Context c, Uri src) {
        try {
            android.graphics.Bitmap bmp;
            android.graphics.ImageDecoder.Source source =
                    android.graphics.ImageDecoder.createSource(c.getContentResolver(), src);
            bmp = android.graphics.ImageDecoder.decodeBitmap(source, (dec, info, s) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                int min = Math.min(w, h);
                float scale = min > 1024 ? 1024f / min : 1f;
                dec.setTargetSize(Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)));
                dec.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            int side = Math.min(bmp.getWidth(), bmp.getHeight());
            android.graphics.Bitmap sq = android.graphics.Bitmap.createBitmap(bmp,
                    (bmp.getWidth() - side) / 2, (bmp.getHeight() - side) / 2, side, side);
            android.graphics.Bitmap out = android.graphics.Bitmap.createScaledBitmap(sq, 512, 512, true);
            try (java.io.FileOutputStream fo = new java.io.FileOutputStream(Prefs.photoFile(c))) {
                out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, fo);
            }
            Prefs.bumpPhotoVersion(c);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Simple text-input dialog. */
    public static void prompt(Context c, String title, String initial, Consumer<String> onOk) {
        prompt(c, title, initial, "Save", 0, onOk);
    }

    /** @param inputType android.text.InputType value, or 0 for the normal name keyboard */
    public static void prompt(Context c, String title, String initial, String positive, int inputType,
                              Consumer<String> onOk) {
        View v = LayoutInflater.from(c).inflate(R.layout.dialog_input, null);
        TextInputEditText et = v.findViewById(R.id.etInput);
        if (inputType != 0) et.setInputType(inputType);
        et.setText(initial);
        et.setSelection(et.getText() == null ? 0 : et.getText().length());
        new MaterialAlertDialogBuilder(c)
                .setTitle(title)
                .setView(v)
                .setPositiveButton(positive, (d, w) -> {
                    String s = et.getText() == null ? "" : et.getText().toString().trim();
                    if (!s.isEmpty()) onOk.accept(s);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    public static void openFile(Context c, String uri, String mime) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse(uri), mime == null ? "*/*" : mime);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            c.startActivity(i);
        } catch (Exception e) {
            Toast.makeText(c, "Couldn't open the file", Toast.LENGTH_SHORT).show();
        }
    }

    public static void openLink(Context c, String url) {
        String u = url.startsWith("http") ? url : "https://" + url;
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Toast.makeText(c, "Couldn't open the link", Toast.LENGTH_SHORT).show();
        }
    }
}
