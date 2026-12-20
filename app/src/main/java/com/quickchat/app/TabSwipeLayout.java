package com.quickchat.app;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/**
 * Two tabs (0 = Connect, 1 = Chats) that follow the finger when swiped left / right and glide sideways
 * when a navigation button is tapped. The tab views are the fragment views, so the fragments keep their
 * normal show / hide life cycle: the switch is committed only when the glide has finished.
 */
public class TabSwipeLayout extends FrameLayout {
    public interface Host {
        View tabView(int index);      // may be null before the fragments exist

        int current();

        /** Glide finished: really switch to [index] (show / hide the fragments). */
        void commit(int index);

        /** The user decided (swipe released): move the navigation indicator now. */
        void indicate(int index);

        /**
         * A touch starts at this screen position: false = do not use it for switching tabs (e.g. a chat row
         * that is swiped to delete it).
         */
        default boolean allowSwipe(float rawX, float rawY) {
            return true;
        }
    }

    private Host host;
    private boolean swipeEnabled = false;
    private final int slop;
    private final int minFling;
    private float downX, downY, lastX;
    private boolean dragging;
    private boolean blocked;
    private int dragTarget = -1;
    private VelocityTracker vt;
    private ValueAnimator anim;
    private int animTarget = -1;

    public TabSwipeLayout(Context c) {
        this(c, null);
    }

    public TabSwipeLayout(Context c, AttributeSet a) {
        super(c, a);
        ViewConfiguration vc = ViewConfiguration.get(c);
        slop = vc.getScaledTouchSlop();
        minFling = vc.getScaledMinimumFlingVelocity() * 4;
    }

    public void setHost(Host h) {
        host = h;
    }

    public void setSwipeEnabled(boolean on) {
        swipeEnabled = on;
    }

    // ------------------------------------------------------------------ gestures

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        if (!swipeEnabled || host == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = e.getY();
                dragging = false;
                blocked = !host.allowSwipe(e.getRawX(), e.getRawY());
                break;
            case MotionEvent.ACTION_MOVE:
                if (blocked) {
                    // a chat card: swipe left = delete (the card handles it); swipe right = previous tab (Connect)
                    if (anim != null || dragging) return dragging;
                    float bx = e.getX() - downX, by = e.getY() - downY;
                    int prev = host.current() - 1;
                    if (prev >= 0 && bx > slop * 1.5f && bx > Math.abs(by) * 1.5f) {
                        blocked = false;
                        startDrag(prev);
                        lastX = e.getX();
                        return true;
                    }
                    return false;
                }
                if (anim != null || dragging) return dragging;
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (Math.abs(dx) > slop * 1.5f && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    int cur = host.current();
                    int target = dx < 0 ? cur + 1 : cur - 1;
                    if (target < 0 || target > 1) return false;
                    startDrag(target);
                    lastX = e.getX();
                    return true;
                }
                break;
            default:
                break;
        }
        return false;
    }

    private void startDrag(int target) {
        dragging = true;
        dragTarget = target;
        if (vt != null) vt.recycle();
        vt = VelocityTracker.obtain();
        // park the incoming page off screen BEFORE it becomes visible, otherwise it shows at its normal
        // place (on top of the current page) for one frame and flashes
        final int cur = host.current();
        View other = host.tabView(target);
        if (other != null) {
            other.setTranslationX((target > cur ? 1 : -1) * getWidth());
            other.setAlpha(0.75f);
            other.setVisibility(VISIBLE);
        }
        getParent().requestDisallowInterceptTouchEvent(true);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!dragging) return swipeEnabled;
        if (vt != null) vt.addMovement(e);
        final int w = Math.max(1, getWidth());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - downX;
                int cur = host.current();
                // never drag past the first / last tab
                dx = dragTarget > cur ? Math.min(0, Math.max(-w, dx)) : Math.max(0, Math.min(w, dx));
                place(cur, dragTarget, Math.abs(dx) / w);
                lastX = e.getX();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                float vx = 0;
                if (vt != null) {
                    vt.computeCurrentVelocity(1000);
                    vx = vt.getXVelocity();
                    vt.recycle();
                    vt = null;
                }
                int cur = host.current();
                float frac = Math.abs(e.getX() - downX) / w;
                boolean towards = dragTarget > cur ? vx < -minFling : vx > minFling;
                boolean away = dragTarget > cur ? vx > minFling : vx < -minFling;
                boolean go = e.getActionMasked() == MotionEvent.ACTION_UP
                        && !away && (frac > 0.32f || towards);
                dragging = false;
                final int target = dragTarget;
                dragTarget = -1;
                float from = Math.min(1f, frac);
                if (go) {
                    host.indicate(target);
                    glide(cur, target, from, 1f, true);
                } else {
                    glide(cur, target, from, 0f, false);
                }
                return true;
            }
            default:
                return true;
        }
    }

    // ------------------------------------------------------------------ gliding

    /** Navigation button tapped: glide to [target] (no finger involved). */
    public void goTo(int target) {
        if (host == null) return;
        if (anim != null) anim.end();                 // finish the previous glide first
        int cur = host.current();
        if (target == cur) return;
        View curV = host.tabView(cur), otherV = host.tabView(target);
        if (curV == null || otherV == null || getWidth() == 0 || !isLaidOut()) {
            host.commit(target);
            return;
        }
        place(cur, target, 0f);                       // off screen first, then visible
        otherV.setVisibility(VISIBLE);
        glide(cur, target, 0f, 1f, true);
    }

    /** Places the two tab views for progress p (0 = [cur] fully shown, 1 = [target] fully shown). */
    private void place(int cur, int target, float p) {
        View a = host.tabView(cur), b = host.tabView(target);
        if (a == null || b == null) return;
        int w = getWidth();
        int dir = target > cur ? -1 : 1;              // going to the right tab: content moves left
        a.setTranslationX(dir * w * p);
        b.setTranslationX(dir * w * (p - 1f));
        // the incoming page rises out of a slight dim: keep it simple, just a soft fade at the edges
        a.setAlpha(1f - 0.25f * p);
        b.setAlpha(0.75f + 0.25f * p);
    }

    private void glide(final int cur, final int target, float from, final float to, final boolean commit) {
        if (anim != null) anim.cancel();
        animTarget = commit ? target : cur;
        place(cur, target, from);
        final ValueAnimator a = ValueAnimator.ofFloat(from, to);
        float dist = Math.abs(to - from);
        a.setDuration(Math.max(160, Math.round(360 * Math.max(0.35f, dist))));
        a.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        a.addUpdateListener(an -> place(cur, target, (float) an.getAnimatedValue()));
        a.addListener(new AnimatorListenerAdapter() {
            private boolean done;

            private void finish() {
                if (done) return;
                done = true;
                anim = null;
                View a1 = host.tabView(cur), b1 = host.tabView(target);
                if (commit) {
                    // old page goes away first (never shown again at its normal place), then the fragments follow
                    if (a1 != null) a1.setVisibility(GONE);
                    if (b1 != null) b1.setVisibility(VISIBLE);
                    host.commit(target);              // show / hide the fragments
                } else if (b1 != null) {
                    b1.setVisibility(GONE);           // it was never really shown
                }
                for (View v : new View[]{a1, b1}) {
                    if (v == null) continue;
                    v.setTranslationX(0f);
                    v.setAlpha(1f);
                }
            }

            @Override
            public void onAnimationEnd(Animator an) {
                finish();
            }

            @Override
            public void onAnimationCancel(Animator an) {
                finish();
            }
        });
        anim = a;
        a.start();
    }
}
