package com.quickchat.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;

/**
 * Material 3 segmented pill (PHOTO | VIDEO, .5 | 1x | 2x) in the app theme colours. The selected pill
 * (secondary container) slides under the chosen label with Material emphasized easing. It can be
 * tapped or dragged with a finger.
 */
public class PillSegmented extends FrameLayout {
    public interface Listener {
        /** The person chose [index] (tap or drag). Not called for select() from code. */
        void onSelected(int index);
    }

    private final LinearLayout row;
    private final View indicator;
    private final List<TextView> items = new ArrayList<>();
    private final int slop;
    private final Interpolator ease = new PathInterpolator(0.2f, 0f, 0f, 1f);
    private Listener listener;
    private int sel = 0;
    private ValueAnimator anim;
    private boolean dragging;
    private float downX, startLeft;

    public PillSegmented(Context c, AttributeSet a) {
        super(c, a);
        int pad = Util.dp(c, 3);
        setPadding(pad, pad, pad, pad);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        indicator = new View(c);
        addView(indicator, new LayoutParams(0, LayoutParams.MATCH_PARENT));
        row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        addView(row, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        applyColors();
    }

    private int attr(int a) {
        return MaterialColors.getColor(this, a);
    }

    private static GradientDrawable pill(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(10000f);
        d.setColor(color);
        return d;
    }

    private void applyColors() {
        // track: on the bar it is a plain surface container; over the viewfinder it is a little see-through
        setBackground(pill(ColorUtils.setAlphaComponent(
                attr(com.google.android.material.R.attr.colorSurfaceContainerHigh), 0xEB)));
        indicator.setBackground(pill(attr(com.google.android.material.R.attr.colorSecondaryContainer)));
        for (int i = 0; i < items.size(); i++) items.get(i).setTextColor(textColor(i == sel));
    }

    private int textColor(boolean selected) {
        return attr(selected ? com.google.android.material.R.attr.colorOnSecondaryContainer
                : com.google.android.material.R.attr.colorOnSurfaceVariant);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public int getSelected() {
        return sel;
    }

    public void setItems(String... labels) {
        row.removeAllViews();
        items.clear();
        for (String s : labels) {
            TextView t = new TextView(getContext());
            t.setText(s);
            t.setGravity(Gravity.CENTER);
            t.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge);
            t.setMinWidth(Util.dp(getContext(), 44));
            t.setPadding(Util.dp(getContext(), 14), 0, Util.dp(getContext(), 14), 0);
            row.addView(t, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
            items.add(t);
        }
        sel = Math.min(sel, Math.max(0, items.size() - 1));
        applyColors();
        post(this::snap);
    }

    public void setText(int i, String s) {
        TextView t = items.get(i);
        if (!s.contentEquals(t.getText())) t.setText(s);
    }

    public void setItemVisible(int i, boolean v) {
        TextView t = items.get(i);
        int vis = v ? View.VISIBLE : View.GONE;
        if (t.getVisibility() != vis) t.setVisibility(vis);
    }

    /** Selects [idx] from code (no listener call). */
    public void select(int idx, boolean animate) {
        if (idx < 0 || idx >= items.size()) return;
        sel = idx;
        for (int i = 0; i < items.size(); i++) items.get(i).setTextColor(textColor(i == sel));
        TextView t = items.get(idx);
        if (!animate || t.getWidth() == 0 || !isLaidOut()) {
            cancelAnim();
            snap();
        } else {
            animateTo(t.getLeft(), t.getWidth());
        }
    }

    private void cancelAnim() {
        if (anim != null) {
            anim.removeAllUpdateListeners();
            anim.cancel();
            anim = null;
        }
    }

    private void setInd(float left, float width, float squash) {
        LayoutParams lp = (LayoutParams) indicator.getLayoutParams();
        int w = Math.round(width);
        if (lp.width != w) {
            lp.width = w;
            indicator.setLayoutParams(lp);
        }
        indicator.setTranslationX(left);
        indicator.setScaleY(1f - squash);
    }

    /** Puts the drop exactly under the selected label. */
    private void snap() {
        if (items.isEmpty() || anim != null || dragging) return;
        TextView t = items.get(sel);
        if (t.getVisibility() != View.VISIBLE || t.getWidth() == 0) {
            indicator.setVisibility(View.INVISIBLE);
            return;
        }
        indicator.setVisibility(View.VISIBLE);
        setInd(t.getLeft(), t.getWidth(), 0f);
    }

    private void animateTo(final float tx, final float tw) {
        cancelAnim();
        indicator.setVisibility(View.VISIBLE);
        final float x0 = indicator.getTranslationX();
        final float w0 = Math.max(1, indicator.getLayoutParams().width);
        ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(300);
        va.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            float p = ease.getInterpolation(t);
            setInd(x0 + (tx - x0) * p, w0 + (tw - w0) * p, 0f);
        });
        va.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(android.animation.Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (cancelled) return;
                anim = null;
                snap();
            }
        });
        anim = va;
        va.start();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (anim == null && !dragging) post(this::snap);      // labels changed width / visibility
    }

    // ---------------------------------------------------------------- tap + drag

    private TextView firstVisible() {
        for (TextView t : items) if (t.getVisibility() == View.VISIBLE) return t;
        return null;
    }

    private TextView lastVisible() {
        for (int i = items.size() - 1; i >= 0; i--) if (items.get(i).getVisibility() == View.VISIBLE) return items.get(i);
        return null;
    }

    private int nearest(float x) {
        int best = sel;
        float bd = Float.MAX_VALUE;
        for (int i = 0; i < items.size(); i++) {
            TextView t = items.get(i);
            if (t.getVisibility() != View.VISIBLE) continue;
            float d = Math.abs(x - (t.getLeft() + t.getWidth() / 2f));
            if (d < bd) {
                bd = d;
                best = i;
            }
        }
        return best;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        TextView f = firstVisible(), l = lastVisible();
        if (f == null || l == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                dragging = false;
                startLeft = indicator.getTranslationX();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragging && Math.abs(e.getX() - downX) > slop) {
                    dragging = true;
                    cancelAnim();
                    startLeft = indicator.getTranslationX();
                    downX = e.getX();
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                if (dragging) {
                    float w = items.get(sel).getWidth();
                    float min = f.getLeft(), max = l.getLeft() + l.getWidth() - w;
                    setInd(Math.max(min, Math.min(max, startLeft + e.getX() - downX)), w, 0f);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                int idx;
                if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) idx = sel;
                else if (dragging) idx = nearest(indicator.getTranslationX() + indicator.getLayoutParams().width / 2f);
                else idx = nearest(e.getX() - row.getLeft());
                dragging = false;
                boolean changed = idx != sel;
                select(idx, true);
                if (changed && listener != null) listener.onSelected(idx);
                return true;
        }
        return super.onTouchEvent(e);
    }
}
