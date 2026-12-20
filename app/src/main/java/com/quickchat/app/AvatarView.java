package com.quickchat.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.color.MaterialColors;

/**
 * My own avatar: the profile photo if one is set, otherwise a circle with the first letter of my name.
 * Call {@link #refresh()} after the name or photo changes.
 */
public class AvatarView extends FrameLayout {
    private static Bitmap cached;
    private static long cachedVersion = -1;

    private final ImageView photo;
    private final TextView letter;

    public AvatarView(@NonNull Context c) {
        this(c, null);
    }

    public AvatarView(@NonNull Context c, @Nullable AttributeSet a) {
        super(c, a);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(MaterialColors.getColor(c, com.google.android.material.R.attr.colorPrimaryContainer, 0));
        setBackground(g);

        letter = new TextView(c);
        letter.setGravity(Gravity.CENTER);
        letter.setIncludeFontPadding(false);
        letter.setTextColor(MaterialColors.getColor(c, com.google.android.material.R.attr.colorOnPrimaryContainer, 0));
        addView(letter, new LayoutParams(-1, -1));

        photo = new ImageView(c);
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        addView(photo, new LayoutParams(-1, -1));
        setClipToOutline(true);
        setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(android.view.View v, android.graphics.Outline o) {
                o.setOval(0, 0, v.getWidth(), v.getHeight());
            }
        });
        if (!isInEditMode()) refresh();
        else letter.setText("A");
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        letter.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.min(w, h) * 0.42f);
    }

    public void refresh() {
        Context c = getContext();
        letter.setText(Util.initial(Prefs.myName(c)));
        Bitmap b = load(c);
        photo.setImageBitmap(b);
        photo.setVisibility(b == null ? GONE : VISIBLE);
        invalidate();
    }

    private static Bitmap load(Context c) {
        if (!Prefs.hasPhoto(c)) {
            cached = null;
            cachedVersion = -1;
            return null;
        }
        long v = Prefs.photoVersion(c);
        if (cached != null && cachedVersion == v) return cached;
        Bitmap b = BitmapFactory.decodeFile(Prefs.photoFile(c).getAbsolutePath());
        cached = b;
        cachedVersion = v;
        return b;
    }
}
