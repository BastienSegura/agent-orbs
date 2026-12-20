package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** An image to look at closely: pinch to zoom, drag to move, double tap to zoom in or back. */
public class ZoomImageView extends ImageView {
    private static final float MAX = 6f;

    private final Matrix matrix = new Matrix();
    private final ScaleGestureDetector pinch;
    private final GestureDetector gestures;
    private float base = 1f; // the scale that fits the image to the view
    private float zoom = 1f; // on top of it

    /** Zoomed in: a sideways drag moves the picture, it doesn't go to the next file. */
    boolean zoomed() {
        return zoom > 1.05f;
    }
    private int imageW;
    private int imageH;

    public ZoomImageView(Context context) {
        super(context);
        setScaleType(ScaleType.MATRIX);
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                float next = Math.max(1f, Math.min(MAX, zoom * d.getScaleFactor()));
                float f = next / zoom;
                zoom = next;
                matrix.postScale(f, f, d.getFocusX(), d.getFocusY());
                settle();
                return true;
            }
        });
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (zoom > 1f) {
                    matrix.postTranslate(-dx, -dy);
                    settle();
                }
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (zoom > 1.01f) {
                    fit();
                } else {
                    zoom = 2.5f;
                    matrix.postScale(2.5f, 2.5f, e.getX(), e.getY());
                    settle();
                }
                return true;
            }
        });
    }

    @Override
    public void setImageBitmap(Bitmap bitmap) {
        super.setImageBitmap(bitmap);
        imageW = bitmap == null ? 0 : bitmap.getWidth();
        imageH = bitmap == null ? 0 : bitmap.getHeight();
        post(this::fit);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        fit();
    }

    private void fit() {
        if (imageW == 0 || getWidth() == 0) {
            return;
        }
        base = Math.min(getWidth() / (float) imageW, getHeight() / (float) imageH);
        zoom = 1f;
        matrix.reset();
        matrix.postScale(base, base);
        matrix.postTranslate((getWidth() - imageW * base) / 2f, (getHeight() - imageH * base) / 2f);
        setImageMatrix(matrix);
    }

    /** Keeps the image on screen: centred while smaller than the view, its edges never inside it. */
    private void settle() {
        RectF r = new RectF(0, 0, imageW, imageH);
        matrix.mapRect(r);
        float dx = 0;
        float dy = 0;
        if (r.width() <= getWidth()) {
            dx = (getWidth() - r.width()) / 2f - r.left;
        } else if (r.left > 0) {
            dx = -r.left;
        } else if (r.right < getWidth()) {
            dx = getWidth() - r.right;
        }
        if (r.height() <= getHeight()) {
            dy = (getHeight() - r.height()) / 2f - r.top;
        } else if (r.top > 0) {
            dy = -r.top;
        } else if (r.bottom < getHeight()) {
            dy = getHeight() - r.bottom;
        }
        matrix.postTranslate(dx, dy);
        setImageMatrix(matrix);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        pinch.onTouchEvent(event);
        gestures.onTouchEvent(event);
        return true;
    }
}
