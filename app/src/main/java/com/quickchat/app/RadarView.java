package com.quickchat.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import androidx.annotation.Nullable;
import androidx.appcompat.content.res.AppCompatResources;

import com.google.android.material.color.MaterialColors;

/** Ripple animation shown while scanning for nearby devices. */
public class RadarView extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint center = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Drawable icon;
    private float t = 0f;
    private ValueAnimator anim;

    public RadarView(Context c, @Nullable AttributeSet a) {
        super(c, a);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Util.dp(c, 2));
        icon = AppCompatResources.getDrawable(c, R.drawable.ic_connect);
        if (icon != null) icon = icon.mutate();
    }

    private void startAnim() {
        if (anim != null && anim.isRunning()) return;
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(2400);
        anim.setRepeatCount(ValueAnimator.INFINITE);
        anim.setInterpolator(new LinearInterpolator());
        anim.addUpdateListener(a -> {
            t = (float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
    }

    private void stopAnim() {
        if (anim != null) anim.cancel();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getVisibility() == VISIBLE) startAnim();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnim();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE && isAttachedToWindow()) startAnim();
        else stopAnim();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float maxR = Math.min(getWidth(), getHeight()) / 2f;
        int primary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary);
        int container = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer);
        int onContainer = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimaryContainer);

        for (int i = 0; i < 3; i++) {
            float p = (t + i / 3f) % 1f;
            float r = Util.dp(getContext(), 28) + (maxR - Util.dp(getContext(), 28)) * p;
            int alpha = (int) ((1f - p) * 255);
            fill.setColor(primary);
            fill.setAlpha((int) (alpha * 0.18f));
            canvas.drawCircle(cx, cy, r, fill);
            stroke.setColor(primary);
            stroke.setAlpha((int) (alpha * 0.5f));
            canvas.drawCircle(cx, cy, r, stroke);
        }
        center.setColor(container);
        canvas.drawCircle(cx, cy, Util.dp(getContext(), 28), center);
        if (icon != null) {
            int h = Util.dp(getContext(), 16);
            icon.setBounds((int) cx - h, (int) cy - h, (int) cx + h, (int) cy + h);
            icon.setTint(onContainer);
            icon.draw(canvas);
        }
    }
}
