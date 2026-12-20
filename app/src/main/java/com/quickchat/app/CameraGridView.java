package com.quickchat.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/** Rule-of-thirds grid drawn over the camera viewfinder. */
public class CameraGridView extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    public CameraGridView(Context c, AttributeSet a) {
        super(c, a);
        p.setColor(0x80FFFFFF);
        p.setStrokeWidth(Util.dp(c, 1));
    }

    @Override
    protected void onDraw(Canvas cv) {
        float w = getWidth(), h = getHeight();
        for (int i = 1; i <= 2; i++) {
            cv.drawLine(w * i / 3f, 0, w * i / 3f, h, p);
            cv.drawLine(0, h * i / 3f, w, h * i / 3f, p);
        }
    }
}
