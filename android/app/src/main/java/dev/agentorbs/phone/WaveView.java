package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * A voice message's shape: bars, the part already heard brighter, and while it plays (or is
 * paused) a dot where it is. Drag along it to move there, as in WhatsApp; a tap is a tap on the
 * message, and a finger crossing it while scrolling does nothing.
 */
public class WaveView extends View {
    interface OnSeek {
        void seek(float fraction);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int[] peaks = new int[0];
    private float progress; // 0..1 while it plays
    private boolean active; // playing or paused: the dot shows
    private int color = 0xFFEEF0F4; // heard, and the dot
    private int rest = 0x77EEF0F4; // not heard yet
    private int dotColor = 0xFFEEF0F4; // where it is: the app's accent, whoever speaks
    private OnSeek onSeek;
    private boolean showDot = true; // a voice card's small wave goes without: its colour alone shows where it is
    private boolean dragging;
    private float dragAt;
    private float downX, downY;
    private boolean moved;
    private final float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();

    public WaveView(Context context) {
        super(context);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void set(int[] peaks, int color, int rest, int dot) {
        this.peaks = peaks == null ? new int[0] : peaks;
        this.color = color;
        this.rest = rest;
        this.dotColor = dot;
        invalidate();
    }

    void setProgress(float progress) {
        setProgress(progress, progress > 0);
    }

    void setProgress(float progress, boolean active) {
        if (progress != this.progress || active != this.active) {
            this.progress = progress;
            this.active = active;
            invalidate();
        }
    }

    /** No dot: the part heard is coloured, nothing more (a voice card). */
    void hideDot() {
        showDot = false;
        invalidate();
    }

    void setOnSeek(OnSeek onSeek) {
        this.onSeek = onSeek;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (onSeek == null || getWidth() == 0) {
            return super.onTouchEvent(e);
        }
        float at = Math.max(0f, Math.min(1f, e.getX() / getWidth()));
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: // nothing yet: a finger crossing it while scrolling must not move it
                downX = e.getX();
                downY = e.getY();
                moved = false;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = Math.abs(e.getX() - downX);
                float dy = Math.abs(e.getY() - downY);
                if (!dragging && (dx > slop || dy > slop)) {
                    moved = true;
                    if (dx > dy) { // sideways: along the wave, as WhatsApp's dot
                        dragging = true;
                        getParent().requestDisallowInterceptTouchEvent(true);
                    } else {
                        return false; // up or down: the chat scrolls, the wave does nothing
                    }
                }
                if (dragging) {
                    dragAt = at;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    dragging = false;
                    onSeek.seek(at);
                    invalidate();
                } else if (!moved && getParent() instanceof View) {
                    ((View) getParent()).performClick(); // a tap: as on the rest of the message (play, pause)
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                invalidate();
                return true;
            default:
                return true;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int n = Math.max(1, peaks.length);
        float w = getWidth();
        float h = getHeight();
        float step = w / n;
        float at = dragging ? dragAt : progress;
        boolean dot = showDot; // always, at the start until it plays, as in WhatsApp
        paint.setStrokeWidth(Math.max(2f, step * 0.55f));
        for (int i = 0; i < peaks.length; i++) {
            float x = step * (i + 0.5f);
            float bar = Math.max(h * 0.12f, h * 0.9f * Math.min(100, peaks[i]) / 100f);
            boolean heard = (dragging || active) && (i + 0.5f) / n <= at;
            paint.setColor(heard ? color : rest);
            canvas.drawLine(x, (h - bar) / 2f, x, (h + bar) / 2f, paint);
        }
        if (dot) { // where it is: drag it like WhatsApp's
            paint.setColor(dotColor);
            canvas.drawCircle(Math.max(h * 0.18f, Math.min(w - h * 0.18f, at * w)), h / 2f, h * 0.18f, paint);
        }
    }
}
