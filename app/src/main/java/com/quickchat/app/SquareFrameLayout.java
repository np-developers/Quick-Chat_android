package com.quickchat.app;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** FrameLayout whose height always equals its width (grid thumbnails). */
public class SquareFrameLayout extends FrameLayout {
    public SquareFrameLayout(Context c) {
        super(c);
    }

    public SquareFrameLayout(Context c, AttributeSet a) {
        super(c, a);
    }

    @Override
    protected void onMeasure(int w, int h) {
        super.onMeasure(w, w);
    }
}
