package com.quickchat.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

import androidx.appcompat.widget.AppCompatImageView;

/** Image with pinch-zoom, drag and double-tap zoom (used by the in-app image viewer). */
public class ZoomImageView extends AppCompatImageView {
    private final Matrix m = new Matrix();
    private final float[] v = new float[9];
    private float minScale = 1f;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector tapDetector;
    private float lastX, lastY;
    private int activePointer = -1;
    private Runnable tapListener;

    /** One tap on the picture (not a double tap): the viewer shows / hides its top bar. */
    public void setOnTapListener(Runnable r) {
        tapListener = r;
    }

    public ZoomImageView(Context c, AttributeSet a) {
        super(c, a);
        setScaleType(ScaleType.MATRIX);
        scaleDetector = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                zoomBy(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        tapDetector = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (tapListener != null) tapListener.run();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (scale() > minScale * 1.05f) fit();
                else zoomBy(2.5f, e.getX(), e.getY());
                return true;
            }
        });
    }

    @Override
    public void setImageBitmap(Bitmap bm) {
        super.setImageBitmap(bm);
        fit();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        fit();
    }

    private float scale() {
        m.getValues(v);
        return v[Matrix.MSCALE_X];
    }

    private void fit() {
        Drawable d = getDrawable();
        if (d == null || getWidth() == 0 || getHeight() == 0) return;
        float dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        float s = Math.min(getWidth() / dw, getHeight() / dh);
        m.reset();
        m.postScale(s, s);
        m.postTranslate((getWidth() - dw * s) / 2f, (getHeight() - dh * s) / 2f);
        minScale = s;
        setImageMatrix(m);
    }

    private void disallowParent(boolean on) {
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(on);
    }

    /** true when a drag by [dx] would move past the left / right edge of the (zoomed) picture. */
    private boolean atEdge(float dx) {
        Drawable d = getDrawable();
        if (d == null) return true;
        RectF r = new RectF(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
        m.mapRect(r);
        return (dx > 0 && r.left >= -1f) || (dx < 0 && r.right <= getWidth() + 1f);
    }

    private void zoomBy(float f, float px, float py) {
        float cur = scale();
        float target = Math.max(minScale, Math.min(cur * f, minScale * 6f));
        f = target / cur;
        m.postScale(f, f, px, py);
        keepInside();
    }

    private void keepInside() {
        Drawable d = getDrawable();
        if (d == null) return;
        RectF r = new RectF(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
        m.mapRect(r);
        float dx = 0, dy = 0;
        if (r.width() <= getWidth()) dx = (getWidth() - r.width()) / 2f - r.left;
        else if (r.left > 0) dx = -r.left;
        else if (r.right < getWidth()) dx = getWidth() - r.right;
        if (r.height() <= getHeight()) dy = (getHeight() - r.height()) / 2f - r.top;
        else if (r.top > 0) dy = -r.top;
        else if (r.bottom < getHeight()) dy = getHeight() - r.bottom;
        m.postTranslate(dx, dy);
        setImageMatrix(m);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        scaleDetector.onTouchEvent(e);
        tapDetector.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                activePointer = e.getPointerId(0);
                lastX = e.getX();
                lastY = e.getY();
                disallowParent(true);
                break;
            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() > 1 || scaleDetector.isInProgress()) disallowParent(true);
                if (!scaleDetector.isInProgress() && e.getPointerCount() == 1) {
                    int idx = e.findPointerIndex(activePointer);
                    if (idx >= 0) {
                        float x = e.getX(idx), y = e.getY(idx);
                        // gallery: not zoomed, or dragged against an edge of the picture -> the pager swipes
                        disallowParent(scale() > minScale * 1.02f && !atEdge(x - lastX));
                        m.postTranslate(x - lastX, y - lastY);
                        keepInside();
                        lastX = x;
                        lastY = y;
                    }
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                int up = e.getActionIndex();
                if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP || e.getPointerCount() > 1) {
                    int keep = up == 0 ? 1 : 0;
                    activePointer = e.getPointerId(keep);
                    lastX = e.getX(keep);
                    lastY = e.getY(keep);
                } else {
                    activePointer = -1;
                }
                break;
        }
        return true;
    }
}
