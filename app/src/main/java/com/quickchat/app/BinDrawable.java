package com.quickchat.app;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;

/**
 * Outlined bin (same look as ic_delete) whose lid can open: {@link #setOpen(float)} 0 = closed, 1 = fully open.
 * Used behind a chat row that is swiped away.
 */
public class BinDrawable extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path body = new Path();
    private float open = 0f;

    public BinDrawable(int color) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(1.9f);
        paint.setColor(color);
        // body: sides + rounded bottom, and the two lines inside (viewport 24 x 24)
        body.moveTo(6.5f, 8.5f);
        body.lineTo(6.5f, 18.5f);
        body.arcTo(6.5f, 16.5f, 10.5f, 20.5f, 180f, -90f, false);
        body.lineTo(15.5f, 20.5f);
        body.arcTo(13.5f, 16.5f, 17.5f, 20.5f, 90f, -90f, false);
        body.lineTo(17.5f, 8.5f);
        body.moveTo(10f, 11.5f);
        body.lineTo(10f, 16.5f);
        body.moveTo(14f, 11.5f);
        body.lineTo(14f, 16.5f);
    }

    /** 0 = lid closed, 1 = lid open. */
    public void setOpen(float v) {
        v = Math.max(0f, Math.min(1.25f, v));     // a little overshoot is fine (bounce)
        if (v != open) {
            open = v;
            invalidateSelf();
        }
    }

    public float getOpen() {
        return open;
    }

    @Override
    public void draw(@NonNull Canvas c) {
        Rect b = getBounds();
        if (b.isEmpty()) return;
        float s = b.width() / 24f;
        int save = c.save();
        c.translate(b.left, b.top);
        c.scale(s, s);
        c.drawPath(body, paint);
        // lid + handle: turns around its left end and lifts a little
        int lid = c.save();
        c.translate(0f, -1.1f * open);
        c.rotate(-34f * open, 4.5f, 6.5f);
        c.drawLine(4.5f, 6.5f, 19.5f, 6.5f, paint);
        c.drawLine(9f, 6.5f, 9f, 4.5f, paint);
        c.drawLine(9f, 4.5f, 15f, 4.5f, paint);
        c.drawLine(15f, 4.5f, 15f, 6.5f, paint);
        c.restoreToCount(lid);
        c.restoreToCount(save);
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        paint.setColorFilter(cf);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
