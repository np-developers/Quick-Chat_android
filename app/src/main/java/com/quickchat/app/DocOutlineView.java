package com.quickchat.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.PathInterpolator;

import androidx.core.graphics.ColorUtils;

import com.google.android.material.color.MaterialColors;

/** Outline drawn over the viewfinder around a document the camera has found. Corners glide to new places. */
public class DocOutlineView extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float[] cur = new float[8];
    private float[] target;
    private boolean shown;

    public DocOutlineView(Context c, AttributeSet a) {
        super(c, a);
        int col = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, 0xFFFFFFFF);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(ColorUtils.setAlphaComponent(col, 0x33));
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(Util.dp(c, 3));
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setColor(col);
        dot.setStyle(Paint.Style.FILL);
        dot.setColor(col);
        setAlpha(0f);
        setWillNotDraw(false);
    }

    /** [q]: TL, TR, BR, BL as 0..1 of this view, or null to hide. */
    public void setQuad(float[] q) {
        if (q == null) {
            target = null;
            if (shown) {
                shown = false;
                animate().cancel();
                animate().alpha(0f).setDuration(150).setInterpolator(new PathInterpolator(0.4f, 0f, 1f, 1f)).start();
            }
            return;
        }
        target = q;
        if (!shown) {
            shown = true;
            System.arraycopy(q, 0, cur, 0, 8);
            animate().cancel();
            animate().alpha(1f).setDuration(200).setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f)).start();
        }
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas cv) {
        if (target == null && !shown && getAlpha() == 0f) return;
        boolean moving = false;
        if (target != null) {
            for (int i = 0; i < 8; i++) {
                float d = target[i] - cur[i];
                if (Math.abs(d) > 0.001f) {
                    cur[i] += d * 0.3f;
                    moving = true;
                }
            }
        }
        float w = getWidth(), h = getHeight();
        path.reset();
        path.moveTo(cur[0] * w, cur[1] * h);
        for (int i = 1; i < 4; i++) path.lineTo(cur[i * 2] * w, cur[i * 2 + 1] * h);
        path.close();
        cv.drawPath(path, fill);
        cv.drawPath(path, line);
        float r = Util.dp(getContext(), 5);
        for (int i = 0; i < 4; i++) cv.drawCircle(cur[i * 2] * w, cur[i * 2 + 1] * h, r, dot);
        if (moving) postInvalidateOnAnimation();
    }
}
