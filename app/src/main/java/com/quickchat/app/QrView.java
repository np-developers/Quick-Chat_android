package com.quickchat.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.color.MaterialColors;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.Map;

/**
 * Draws a QR code in the Quick Share style: round dots, rounded finder squares and the app logo in a
 * dark circle in the middle. Dark modules on a white card so every scanner reads it, in light or dark theme.
 */
public class QrView extends View {
    private BitMatrix matrix;
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Drawable logo;
    private int dark;

    public QrView(@NonNull Context c) {
        this(c, null);
    }

    public QrView(@NonNull Context c, @Nullable AttributeSet a) {
        super(c, a);
        // deep shade of the theme colour (always dark enough to scan)
        dark = ColorUtils.blendARGB(MaterialColors.getColor(c, androidx.appcompat.R.attr.colorPrimary, Color.BLACK),
                Color.BLACK, 0.6f);
        dot.setColor(dark);
        bg.setColor(Color.WHITE);
        Drawable d = ContextCompat.getDrawable(c, R.drawable.ic_connect);
        logo = d == null ? null : d.mutate();
        if (logo != null) logo.setTint(Color.WHITE);
    }

    public void setData(String text) {
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.H);   // room for the logo
            hints.put(EncodeHintType.MARGIN, 0);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints);
        } catch (Exception e) {
            matrix = null;
        }
        invalidate();
    }

    @Override
    protected void onDraw(@NonNull Canvas cv) {
        if (matrix == null) return;
        int n = matrix.getWidth();
        float cell = Math.min(getWidth(), getHeight()) / (float) n;
        float ox = (getWidth() - cell * n) / 2f, oy = (getHeight() - cell * n) / 2f;
        float mid = n / 2f;
        float logoR = n * 0.115f;                       // clear circle (in modules)
        float clearR = logoR + 1.2f;

        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (!matrix.get(x, y)) continue;
                if (inFinder(x, y, n)) continue;
                float dx = x + 0.5f - mid, dy = y + 0.5f - mid;
                if (dx * dx + dy * dy < clearR * clearR) continue;
                cv.drawCircle(ox + (x + 0.5f) * cell, oy + (y + 0.5f) * cell, cell * 0.45f, dot);
            }
        }
        finder(cv, ox, oy, cell, 0, 0);
        finder(cv, ox, oy, cell, n - 7, 0);
        finder(cv, ox, oy, cell, 0, n - 7);

        // logo
        float cx = ox + mid * cell, cy = oy + mid * cell, lr = logoR * cell;
        cv.drawCircle(cx, cy, lr, dot);
        if (logo != null) {
            int pad = Math.round(lr * 0.28f);
            logo.setBounds(Math.round(cx - lr) + pad, Math.round(cy - lr) + pad,
                    Math.round(cx + lr) - pad, Math.round(cy + lr) - pad);
            logo.draw(cv);
        }
    }

    private static boolean inFinder(int x, int y, int n) {
        return (x < 8 && y < 8) || (x >= n - 8 && y < 8) || (x < 8 && y >= n - 8);
    }

    /** Rounded ring (7x7) with a round dot (3x3) inside, top-left module at (mx, my). */
    private void finder(Canvas cv, float ox, float oy, float cell, int mx, int my) {
        float x = ox + mx * cell, y = oy + my * cell;
        r.set(x, y, x + 7 * cell, y + 7 * cell);
        cv.drawRoundRect(r, cell * 2.4f, cell * 2.4f, dot);
        r.set(x + cell, y + cell, x + 6 * cell, y + 6 * cell);
        cv.drawRoundRect(r, cell * 1.5f, cell * 1.5f, bg);
        cv.drawCircle(x + 3.5f * cell, y + 3.5f * cell, cell * 1.6f, dot);
    }
}
