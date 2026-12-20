package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import java.util.function.IntSupplier;

/**
 * Your voice while you record: bars scrolling from right to left, one every
 * 50 ms, as tall as you are loud. Proof the microphone hears you.
 */
public class LiveWaveView extends View {
    private static final int BARS = 48;
    private static final long STEP_MS = 50;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] levels = new int[BARS];
    private int head; // where the next level goes
    private IntSupplier source;
    private boolean whole; // the whole message so far, squeezed to fit, rather than the last seconds
    private int[] all = new int[0];
    private int color = 0xFFFF6F8A;

    private final Runnable step = new Runnable() {
        @Override
        public void run() {
            if (source == null && !whole) {
                return;
            }
            if (whole) {
                all = Audio.levelsSoFar();
            } else {
                levels[head] = Math.max(0, Math.min(100, source.getAsInt()));
                head = (head + 1) % BARS;
            }
            invalidate();
            postDelayed(this, STEP_MS);
        }
    };

    public LiveWaveView(Context context) {
        this(context, null);
    }

    public LiveWaveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void setColor(int color) {
        this.color = color;
    }

    /** Draws the whole message being recorded, from its first word, squeezed to fit; false stops and clears. */
    void listenWhole(boolean on) {
        removeCallbacks(step);
        source = null;
        whole = on;
        all = new int[0];
        invalidate();
        if (on) {
            post(step);
        }
    }

    /** Starts drawing the levels this gives (0..100); null stops and clears. */
    void listen(IntSupplier levels) {
        removeCallbacks(step);
        whole = false;
        source = levels;
        java.util.Arrays.fill(this.levels, 0);
        head = 0;
        invalidate();
        if (levels != null) {
            post(step);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(step);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (whole) {
            drawWhole(canvas, all, color, getWidth(), getHeight(), paint);
            return;
        }
        float w = getWidth();
        float h = getHeight();
        float gap = w / BARS;
        paint.setStrokeWidth(Math.max(2f, gap * 0.55f));
        for (int i = 0; i < BARS; i++) {
            int level = levels[(head + i) % BARS]; // oldest on the left, newest on the right
            float x = gap * (i + 0.5f);
            float bar = Math.max(h * 0.08f, h * 0.95f * (float) Math.sqrt(level / 100f));
            paint.setColor(level > 2 ? color : (color & 0x00FFFFFF) | 0x55000000);
            canvas.drawLine(x, (h - bar) / 2f, x, (h + bar) / 2f, paint);
        }
    }

    /**
     * A whole recording's levels as bars: one per level while they fit (it grows from the left), then
     * squeezed, each bar the loudest of its share, so the start of the message stays in view.
     */
    static void drawWhole(Canvas canvas, int[] levels, int color, float w, float h, Paint paint) {
        float step = Math.max(4f, h / 7f);
        int fit = Math.max(1, (int) (w / step));
        int bars = Math.min(fit, levels.length);
        paint.setStrokeWidth(Math.max(2f, step * 0.55f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        for (int b = 0; b < bars; b++) {
            int level = 0;
            if (levels.length <= fit) {
                level = levels[b];
            } else {
                int from = (int) ((long) b * levels.length / fit);
                int to = (int) ((long) (b + 1) * levels.length / fit);
                for (int i = from; i < Math.max(to, from + 1); i++) {
                    level = Math.max(level, levels[i]);
                }
            }
            float x = step * (b + 0.5f);
            float bar = Math.max(h * 0.1f, h * 0.95f * (float) Math.sqrt(Math.min(100, level) / 100f));
            paint.setColor(level > 2 ? color : (color & 0x00FFFFFF) | 0x55000000);
            canvas.drawLine(x, (h - bar) / 2f, x, (h + bar) / 2f, paint);
        }
    }
}
