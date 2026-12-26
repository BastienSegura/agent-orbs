package dev.agentorbs.phone;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.OverScroller;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * A PDF's pages to look at closely: pinch to zoom, double tap to zoom in or
 * back, and zoomed in, one finger moves the pages any way (the list scrolls
 * on once the zoomed view reaches its top or bottom), with a fling. At its
 * own size the list scrolls as before. The pages are drawn at the screen's
 * width; zoomed in, once still, the part on screen is drawn again over them
 * at the screen's own resolution, so the text stays sharp.
 */
public class ZoomPages extends FrameLayout {
    private static final float MAX = 5f;
    private static final float DOUBLE_TAP = 2.5f;
    private static final long SHARPEN_AFTER = 160; // ms still before the part on screen is drawn again

    /** Draws one page (off the main thread), mapped from its place in the list to the screen, only in clip. */
    interface Renderer {
        void render(int page, RectF inList, Matrix toScreen, Rect clip, Bitmap into) throws Exception;
    }

    private final ListView list;
    private final Executor io;
    private final Handler ui;
    private final Renderer renderer;
    private final ScaleGestureDetector pinch;
    private final GestureDetector taps;
    private final OverScroller fling;
    private final int slop;
    private final Paint white = new Paint();

    private float s = 1f; // the zoom
    private float tx = 0f; // where the zoomed list sits (its pivot is its top left corner)
    private float ty = 0f;
    private float listRest = 0f; // a scroll of under a pixel, kept for the next move
    private float downX, downY, lastX, lastY;
    private boolean dragging;
    private VelocityTracker velocity;
    private int flingX, flingY;
    private ValueAnimator zooming;

    private int generation; // any move makes the sharp drawing out of date
    private Bitmap sharp;
    private int sharpFor = -1;
    private final Runnable sharpen = this::sharpen;

    ZoomPages(Context context, ListView list, Executor io, Handler ui, Renderer renderer) {
        super(context);
        this.list = list;
        this.io = io;
        this.ui = ui;
        this.renderer = renderer;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        fling = new OverScroller(context);
        white.setColor(Color.WHITE);
        addView(list, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int state) {
                changed();
            }

            @Override
            public void onScroll(AbsListView view, int first, int visible, int total) {
                if (zoomed()) {
                    changed();
                }
            }
        });
        pinch = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector d) {
                stopMoving();
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector d) {
                scaleAround(s * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false); // a double tap is ours (taps below): its quick scale undid the zoom in
        taps = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                animateTo(zoomed() ? 1f : DOUBLE_TAP, e.getX(), e.getY());
                return true;
            }
        });
    }

    /** Zoomed in: a sideways drag moves the pages, it doesn't go to the next file. */
    boolean zoomed() {
        return s > 1.02f;
    }

    // moving ------------------------------------------------------------------------------

    private float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private void scaleAround(float next, float fx, float fy) {
        next = clamp(next, 1f, MAX);
        float f = next / s;
        tx = fx - (fx - tx) * f;
        ty = fy - (fy - ty) * f;
        s = next;
        apply();
    }

    /** The pages follow the finger by dx, dy: sideways within the zoomed width, up and down within the
     *  zoomed height, then the list scrolls on. */
    private void move(float dx, float dy) {
        tx += dx;
        float wanted = ty + dy;
        float lowest = getHeight() - s * getHeight();
        if (wanted > 0) {
            ty = 0;
            scrollList(-wanted / s);
        } else if (wanted < lowest) {
            ty = lowest;
            scrollList(-(wanted - lowest) / s);
        } else {
            ty = wanted;
        }
        apply();
    }

    private void scrollList(float by) {
        listRest += by;
        int whole = (int) listRest;
        if (whole != 0) {
            list.scrollListBy(whole);
            listRest -= whole;
        }
    }

    private void apply() {
        tx = clamp(tx, getWidth() - s * getWidth(), 0);
        ty = clamp(ty, getHeight() - s * getHeight(), 0);
        list.setPivotX(0);
        list.setPivotY(0);
        list.setScaleX(s);
        list.setScaleY(s);
        list.setTranslationX(tx);
        list.setTranslationY(ty);
        changed();
    }

    private void animateTo(float target, float fx, float fy) {
        stopMoving();
        zooming = ValueAnimator.ofFloat(s, target);
        zooming.setDuration(220);
        zooming.addUpdateListener(a -> scaleAround((float) a.getAnimatedValue(), fx, fy));
        zooming.start();
    }

    private void stopMoving() {
        fling.forceFinished(true);
        if (zooming != null) {
            zooming.cancel();
            zooming = null;
        }
    }

    @Override
    public void computeScroll() {
        if (!fling.isFinished() && fling.computeScrollOffset()) {
            int x = fling.getCurrX();
            int y = fling.getCurrY();
            move(x - flingX, y - flingY);
            flingX = x;
            flingY = y;
            postInvalidateOnAnimation();
        }
    }

    // touch -------------------------------------------------------------------------------

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            stopMoving(); // a finger stops a fling or a zoom under way, before a double tap starts its own
        }
        pinch.onTouchEvent(ev);
        taps.onTouchEvent(ev);
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = ev.getX();
                downY = lastY = ev.getY();
                dragging = false;
                track(ev, true);
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                return true; // two fingers: a pinch, not the list's scroll
            case MotionEvent.ACTION_MOVE:
                track(ev, false);
                if (pinch.isInProgress()) {
                    return true;
                }
                if (zoomed() && Math.hypot(ev.getX() - downX, ev.getY() - downY) > slop) {
                    dragging = true;
                    lastX = ev.getX();
                    lastY = ev.getY();
                    return true; // zoomed in, one finger moves the pages any way
                }
                return false;
            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        track(ev, ev.getActionMasked() == MotionEvent.ACTION_DOWN);
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (ev.getPointerCount() == 1 && !pinch.isInProgress() && zoomed()) {
                    move(ev.getX() - lastX, ev.getY() - lastY);
                }
                lastX = ev.getX();
                lastY = ev.getY();
                break;
            case MotionEvent.ACTION_POINTER_UP: { // the finger left on the glass carries on
                int left = ev.getActionIndex() == 0 ? 1 : 0;
                lastX = ev.getX(left);
                lastY = ev.getY(left);
                break;
            }
            case MotionEvent.ACTION_UP:
                if (zoomed() && velocity != null && !pinch.isInProgress()) {
                    velocity.computeCurrentVelocity(1000);
                    int vx = (int) velocity.getXVelocity();
                    int vy = (int) velocity.getYVelocity();
                    if (Math.hypot(vx, vy) > ViewConfiguration.get(getContext()).getScaledMinimumFlingVelocity()) {
                        flingX = flingY = 0;
                        fling.fling(0, 0, vx, vy, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE);
                        postInvalidateOnAnimation();
                    }
                }
                // fall through
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                if (velocity != null) {
                    velocity.recycle();
                    velocity = null;
                }
                changed();
                break;
            default:
                break;
        }
        return true;
    }

    private void track(MotionEvent ev, boolean fresh) {
        if (fresh && velocity != null) {
            velocity.clear();
        }
        if (velocity == null) {
            velocity = VelocityTracker.obtain();
        }
        velocity.addMovement(ev);
    }

    // sharp -------------------------------------------------------------------------------

    /** Something moved: the sharp drawing is out of date, a new one comes once still. */
    private void changed() {
        generation++;
        invalidate();
        removeCallbacks(sharpen);
        if (zoomed()) {
            postDelayed(sharpen, SHARPEN_AFTER);
        }
    }

    private static final class Part {
        final int page;
        final RectF inList;
        final Matrix toScreen;
        final Rect clip;

        Part(int page, RectF inList, Matrix toScreen, Rect clip) {
            this.page = page;
            this.inList = inList;
            this.toScreen = toScreen;
            this.clip = clip;
        }
    }

    private void sharpen() {
        if (!zoomed()) {
            return;
        }
        if (dragging || pinch.isInProgress() || !fling.isFinished() || (zooming != null && zooming.isRunning())) {
            postDelayed(sharpen, SHARPEN_AFTER);
            return;
        }
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        List<Part> parts = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (!(child.getTag() instanceof Integer)) {
                continue;
            }
            RectF inList = new RectF(child.getLeft(), child.getTop(), child.getRight(), child.getBottom());
            RectF onScreen = new RectF(tx + s * inList.left, ty + s * inList.top, tx + s * inList.right, ty + s * inList.bottom);
            Rect clip = new Rect();
            onScreen.roundOut(clip);
            if (!clip.intersect(0, 0, w, h)) {
                continue;
            }
            Matrix toScreen = new Matrix();
            toScreen.setScale(s, s);
            toScreen.postTranslate(tx, ty);
            parts.add(new Part((Integer) child.getTag(), inList, toScreen, clip));
        }
        if (parts.isEmpty()) {
            return;
        }
        int asked = generation;
        io.execute(() -> {
            Bitmap into;
            try {
                into = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            } catch (Throwable e) {
                return; // no memory for it: the pages stay as drawn
            }
            Canvas canvas = new Canvas(into);
            for (Part p : parts) {
                canvas.drawRect(p.clip, white);
                try {
                    renderer.render(p.page, p.inList, p.toScreen, p.clip, into);
                } catch (Throwable e) {
                    into.recycle();
                    return; // the file was closed meanwhile, or the page can't be drawn: as drawn
                }
            }
            ui.post(() -> {
                if (asked != generation || !isAttachedToWindow()) {
                    into.recycle();
                    return;
                }
                if (sharp != null) {
                    sharp.recycle();
                }
                sharp = into;
                sharpFor = asked;
                invalidate();
            });
        });
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (sharp != null && sharpFor == generation && zoomed()) {
            canvas.drawBitmap(sharp, 0, 0, null);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        removeCallbacks(sharpen);
        stopMoving();
        if (sharp != null) {
            sharp.recycle();
            sharp = null;
        }
    }
}
