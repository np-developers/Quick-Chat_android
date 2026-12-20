package com.quickchat.app;

import android.content.Context;
import android.graphics.Color;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

/**
 * WhatsApp style picture / video block inside one chat bubble.
 * 2 items: side by side. 3 items: one wide on top, two below. 4 items: 2 x 2.
 * More than 4 items: only the first 4 are shown and the 4th tile carries a dark "+N" cover.
 * The bubble (MaterialCardView) clips the outer corners, so the tiles themselves are plain rectangles.
 */
public class MediaGridView extends ViewGroup {
    public static final int MAX_TILES = 4;

    private final ImageView[] tiles = new ImageView[MAX_TILES];
    private final ImageView[] plays = new ImageView[MAX_TILES];
    private final TextView more;
    private final int gap;
    private int gridWidth;
    private int count = 0;

    public MediaGridView(Context c) {
        this(c, null);
    }

    public MediaGridView(Context c, AttributeSet a) {
        super(c, a);
        gap = Math.max(1, Math.round(c.getResources().getDisplayMetrics().density * 2.5f));
        gridWidth = Math.round(c.getResources().getDisplayMetrics().density * 240);
        int bg = 0xFF9E9E9E;
        for (int i = 0; i < MAX_TILES; i++) {
            ImageView t = new ImageView(c);
            t.setScaleType(ImageView.ScaleType.CENTER_CROP);
            t.setBackgroundColor(bg);
            t.setVisibility(GONE);
            addView(t);
            tiles[i] = t;
        }
        int pad = Math.round(c.getResources().getDisplayMetrics().density * 10);
        for (int i = 0; i < MAX_TILES; i++) {
            ImageView p = new ImageView(c);
            p.setImageResource(R.drawable.ic_play);
            p.setBackgroundResource(R.drawable.bg_play_overlay);
            p.setColorFilter(Color.WHITE);
            p.setPadding(pad, pad, pad, pad);
            p.setVisibility(GONE);
            p.setClickable(false);
            addView(p);
            plays[i] = p;
        }
        more = new TextView(c);
        more.setGravity(Gravity.CENTER);
        more.setTextColor(Color.WHITE);
        more.setTextSize(26f);
        more.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        more.setBackgroundColor(0x88000000);
        more.setVisibility(GONE);
        more.setClickable(false);
        addView(more);
    }

    /** Colour of the split lines between the tiles (the gap shows the grid's own background). */
    public void setLineColor(int color) {
        setBackgroundColor(color);
    }

    /** Width of the whole block in pixels (set before the first measure). */
    public void setGridWidth(int px) {
        if (px != gridWidth) {
            gridWidth = px;
            requestLayout();
        }
    }

    /**
     * @param shown  number of tiles to show (2..4)
     * @param extra  how many more items are hidden behind the 4th tile (0 = none)
     */
    public void setCount(int shown, int extra) {
        shown = Math.max(0, Math.min(MAX_TILES, shown));
        if (shown != count) {
            count = shown;
            requestLayout();
        }
        for (int i = 0; i < MAX_TILES; i++) tiles[i].setVisibility(i < shown ? VISIBLE : GONE);
        if (extra > 0 && shown == MAX_TILES) {
            more.setText("+" + extra);
            more.setVisibility(VISIBLE);
        } else {
            more.setVisibility(GONE);
        }
    }

    public ImageView tile(int i) {
        return tiles[i];
    }

    public void setPlay(int i, boolean show) {
        plays[i].setVisibility(show && i < count && !(i == MAX_TILES - 1 && more.getVisibility() == VISIBLE)
                ? VISIBLE : GONE);
    }

    /** Tile rectangles for the current count: {left, top, right, bottom}. */
    private int[][] rects(int w) {
        int[][] r = new int[count][];
        int half = (w - gap) / 2;
        switch (count) {
            case 2: {
                int h = Math.round(half * 1.3f);
                r[0] = new int[]{0, 0, half, h};
                r[1] = new int[]{half + gap, 0, w, h};
                break;
            }
            case 3: {
                int top = Math.round(w * 0.66f);
                int low = Math.round(half * 0.9f);
                r[0] = new int[]{0, 0, w, top};
                r[1] = new int[]{0, top + gap, half, top + gap + low};
                r[2] = new int[]{half + gap, top + gap, w, top + gap + low};
                break;
            }
            default: {
                r[0] = new int[]{0, 0, half, half};
                r[1] = new int[]{half + gap, 0, w, half};
                r[2] = new int[]{0, half + gap, half, half * 2 + gap};
                r[3] = new int[]{half + gap, half + gap, w, half * 2 + gap};
            }
        }
        return r;
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = gridWidth;
        int[][] r = count == 0 ? new int[0][] : rects(w);
        int h = 0;
        for (int[] t : r) h = Math.max(h, t[3]);
        for (int i = 0; i < r.length; i++) {
            int tw = r[i][2] - r[i][0], th = r[i][3] - r[i][1];
            tiles[i].measure(MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(th, MeasureSpec.EXACTLY));
            if (i == MAX_TILES - 1) {
                more.measure(MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(th, MeasureSpec.EXACTLY));
            }
            plays[i].measure(MeasureSpec.makeMeasureSpec(Math.round(getResources().getDisplayMetrics().density * 44),
                    MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(
                    Math.round(getResources().getDisplayMetrics().density * 44), MeasureSpec.EXACTLY));
        }
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int rr, int b) {
        if (count == 0) return;
        int[][] r = rects(rr - l);
        for (int i = 0; i < r.length; i++) {
            tiles[i].layout(r[i][0], r[i][1], r[i][2], r[i][3]);
            int cx = (r[i][0] + r[i][2]) / 2, cy = (r[i][1] + r[i][3]) / 2;
            View p = plays[i];
            p.layout(cx - p.getMeasuredWidth() / 2, cy - p.getMeasuredHeight() / 2,
                    cx + p.getMeasuredWidth() / 2, cy + p.getMeasuredHeight() / 2);
            if (i == MAX_TILES - 1) more.layout(r[i][0], r[i][1], r[i][2], r[i][3]);
        }
    }
}
