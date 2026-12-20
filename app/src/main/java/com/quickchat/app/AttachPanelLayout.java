package com.quickchat.app;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;

/** The "+" panel: swiping it down (from the capsule or anywhere on it) reports the drag so it can be closed. */
public class AttachPanelLayout extends LinearLayout {
    public interface Listener {
        /** @param dy how far the finger moved down (px, >= 0) */
        void onDrag(float dy);

        /** @param vy downward speed in px / second */
        void onRelease(float dy, float vy);
    }

    private Listener listener;
    private final int slop;
    private float downX, downY, lastY, vy;
    private long lastT;
    private boolean dragging;

    public AttachPanelLayout(Context c, AttributeSet a) {
        super(c, a);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
    }

    public void setListener(Listener l) {
        listener = l;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int act = ev.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            downX = ev.getRawX();
            downY = lastY = ev.getRawY();
            lastT = ev.getEventTime();
            vy = 0;
            dragging = false;
        } else if (act == MotionEvent.ACTION_MOVE) {
            long t = ev.getEventTime();
            if (t > lastT) {
                float v = (ev.getRawY() - lastY) * 1000f / (t - lastT);
                vy = vy == 0 ? v : vy * 0.6f + v * 0.4f;
                lastY = ev.getRawY();
                lastT = t;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_MOVE && checkDrag(ev)) return true;
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return true;       // free spots of the panel take part in the swipe too
            case MotionEvent.ACTION_MOVE:
                if (checkDrag(ev) && listener != null) listener.onDrag(Math.max(0, ev.getRawY() - downY));
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging && listener != null) {
                    dragging = false;
                    listener.onRelease(Math.max(0, ev.getRawY() - downY),
                            ev.getActionMasked() == MotionEvent.ACTION_UP ? vy : 0);
                }
                return true;
        }
        return super.onTouchEvent(ev);
    }

    private boolean checkDrag(MotionEvent ev) {
        if (dragging) return true;
        float dy = ev.getRawY() - downY, dx = ev.getRawX() - downX;
        if (dy > slop && dy > Math.abs(dx)) {
            dragging = true;
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        return dragging;
    }
}
