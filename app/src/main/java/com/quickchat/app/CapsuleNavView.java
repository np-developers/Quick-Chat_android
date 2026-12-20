package com.quickchat.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.DrawableRes;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.color.MaterialColors;

/**
 * Floating capsule navigation. The open destination shows its icon AND its name inside a filled pill;
 * every other destination shows only its icon. Switching animates smoothly: the name grows out of the icon
 * of the new destination while the old one folds back into its icon.
 */
public class CapsuleNavView extends LinearLayout {
    public interface Listener {
        void onSelected(int index);
    }

    private static final long ANIM_MS = 360;

    private static class Item {
        LinearLayout box;
        ImageView icon;
        TextView label;
        GradientDrawable pill;
        float t;                 // 1 = open (icon + name), 0 = icon only
        int labelW;              // full width of the name
        ValueAnimator anim;
    }

    private final Item[] items = new Item[8];
    private int count = 0;
    private int selected = -1;
    private Listener listener;

    private final int colPill, colOnPill, colIdle;

    public CapsuleNavView(Context c) {
        this(c, null);
    }

    public CapsuleNavView(Context c, @Nullable AttributeSet a) {
        super(c, a);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        int pad = Util.dp(c, 6);
        setPadding(pad, pad, pad, pad);

        // the capsule itself
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Util.dp(c, 60));
        bg.setColor(MaterialColors.getColor(c, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0));
        setBackground(bg);
        setElevation(0f);
        setStateListAnimator(null);
        setClipToPadding(false);

        colPill = MaterialColors.getColor(c, com.google.android.material.R.attr.colorSecondaryContainer, 0);
        colOnPill = MaterialColors.getColor(c, com.google.android.material.R.attr.colorOnSecondaryContainer, 0);
        colIdle = MaterialColors.getColor(c, com.google.android.material.R.attr.colorOnSurfaceVariant, 0);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public int getSelectedIndex() {
        return selected;
    }

    public void addItem(@DrawableRes int icon, String title) {
        final Context c = getContext();
        final int index = count;
        Item it = new Item();

        it.box = new LinearLayout(c);
        it.box.setOrientation(HORIZONTAL);
        it.box.setGravity(Gravity.CENTER_VERTICAL);
        it.box.setMinimumHeight(Util.dp(c, 48));
        it.box.setPadding(Util.dp(c, 16), 0, Util.dp(c, 16), 0);
        it.box.setClickable(true);
        it.box.setFocusable(true);
        it.box.setContentDescription(title);
        it.pill = new GradientDrawable();
        it.pill.setCornerRadius(Util.dp(c, 60));
        it.pill.setColor(colPill);
        it.pill.setAlpha(0);
        it.box.setBackground(it.pill);

        it.icon = new ImageView(c);
        it.icon.setImageResource(icon);
        it.icon.setImageTintList(android.content.res.ColorStateList.valueOf(colIdle));
        it.icon.setLayoutParams(new LayoutParams(Util.dp(c, 24), Util.dp(c, 24)));
        it.icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        it.box.addView(it.icon);

        it.label = new TextView(c);
        it.label.setText(title);
        it.label.setSingleLine(true);
        it.label.setEllipsize(null);
        it.label.setTextSize(14f);
        it.label.setTypeface(it.label.getTypeface(), android.graphics.Typeface.BOLD);
        it.label.setTextColor(colOnPill);
        it.label.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        it.label.setAlpha(0f);
        it.labelW = (int) Math.ceil(it.label.getPaint().measureText(title)
                * 1.08f) + Util.dp(c, 2);       // bold text is a bit wider than the regular measure
        it.label.setLayoutParams(new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT));
        it.label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        it.box.addView(it.label);

        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (index > 0) lp.setMarginStart(Util.dp(c, 4));
        addView(it.box, lp);

        it.box.setOnClickListener(v -> {
            if (index == selected) return;
            select(index, true);
            if (listener != null) listener.onSelected(index);
        });
        items[count++] = it;
    }

    /** Opens destination [index]. [animate] false = jump (first draw / restore). */
    public void select(int index, boolean animate) {
        if (index < 0 || index >= count || index == selected) return;
        selected = index;
        for (int i = 0; i < count; i++) animateItem(items[i], i == index ? 1f : 0f, animate);
    }

    private void animateItem(final Item it, final float to, boolean animate) {
        if (it.anim != null) {
            it.anim.cancel();
            it.anim = null;
        }
        if (!animate || !isLaidOut()) {
            apply(it, to);
            return;
        }
        if (it.t == to) return;
        ValueAnimator a = ValueAnimator.ofFloat(it.t, to);
        a.setDuration(ANIM_MS);
        a.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        a.addUpdateListener(an -> apply(it, (float) an.getAnimatedValue()));
        it.anim = a;
        a.start();
    }

    /** t = 0: only the icon. t = 1: pill with icon + name. The name is revealed from the icon outwards. */
    private void apply(Item it, float t) {
        it.t = t;
        it.pill.setAlpha(Math.round(255 * t));
        // the name grows out of the icon: its box widens, its text fades in a little later
        ViewGroup.LayoutParams lp = it.label.getLayoutParams();
        int w = Math.round(it.labelW * t);
        if (lp.width != w) {
            lp.width = w;
            it.label.setLayoutParams(lp);
        }
        int gap = Math.round(Util.dp(getContext(), 8) * t);
        LayoutParams llp = (LayoutParams) it.label.getLayoutParams();
        if (llp.getMarginStart() != gap) {
            llp.setMarginStart(gap);
            it.label.setLayoutParams(llp);
        }
        it.label.setAlpha(Math.max(0f, Math.min(1f, (t - 0.25f) / 0.6f)));
        it.icon.setImageTintList(android.content.res.ColorStateList.valueOf(
                ColorUtils.blendARGB(colIdle, colOnPill, t)));
    }
}
