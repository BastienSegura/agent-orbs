package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/**
 * A voice as it is heard now: its last few seconds, bars sliding from right to left, the newest growing
 * in at the right edge, the oldest fading out at the left. What you record (the microphone's levels), or
 * what plays (its file's levels, at the player's position). A bar keeps its height as it slides: each
 * stands for its own stretch of time, so nothing twitches.
 */
public class LiveWaveView extends View {
    static final int SLOT_MS = 90; // one bar: this long a stretch of voice
    private static final float PITCH_DP = 4.5f; // one bar and its gap

    private enum Source { NONE, RECORDING, PLAYING }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Source source = Source.NONE;
    private int color = 0xFFFF6F8A;

    public LiveWaveView(Context context) {
        this(context, null);
    }

    public LiveWaveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void setColor(int color) {
        this.color = color;
        invalidate();
    }

    /** Follows the message being recorded; false stops and clears. */
    void listenRecording(boolean on) {
        follow(on ? Source.RECORDING : Source.NONE);
    }

    /** Follows what plays, at the player's position; false stops and clears. */
    void listenPlaying(boolean on) {
        follow(on ? Source.PLAYING : Source.NONE);
    }

    private void follow(Source s) {
        source = s;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (source == Source.NONE) {
            return;
        }
        float w = getWidth();
        float h = getHeight();
        canvas.save();
        canvas.clipRect(0, 0, w, h);
        float pitch = PITCH_DP * getResources().getDisplayMetrics().density;
        if (source == Source.RECORDING) {
            draw(canvas, paint, w, h, pitch, color, Audio.recordedMs(), Audio.recordedCount(), Audio::recordedLevel);
        } else {
            int[] levels = Audio.playLevels();
            if (levels != null && Audio.now() != null) {
                draw(canvas, paint, w, h, pitch, color, Audio.times()[0], levels.length, i -> levels[i]);
            }
        }
        canvas.restore();
        if (source == Source.PLAYING && Audio.nowPaused() && !Audio.scrubbing()) {
            postInvalidateDelayed(250); // paused: it stays where it is
        } else {
            postInvalidateOnAnimation(); // every frame: it slides smoothly, not in steps
        }
    }

    /**
     * The last w / pitch bars up to nowMs. levelAt gives the 50 ms levels (0..100) known so far (count): a bar
     * is the loudest of its stretch; the newest, still being heard, grows in as it slides into view.
     */
    static void draw(Canvas canvas, Paint paint, float w, float h, float pitch, int color, long nowMs, int count,
                     java.util.function.IntUnaryOperator levelAt) {
        int bars = Math.max(1, (int) (w / pitch));
        long base = Math.max(0, nowMs) / SLOT_MS;
        float frac = (Math.max(0, nowMs) % SLOT_MS) / (float) SLOT_MS; // how far the newest has slid in
        float stroke = pitch * 0.52f;
        paint.setStrokeWidth(stroke);
        paint.setStrokeCap(Paint.Cap.ROUND);
        float fadeOver = w * 0.28f;
        for (int k = 0; k <= bars + 1; k++) {
            long slot = base - k;
            if (slot < 0) {
                break; // before the start: nothing yet, the bars come in from the right
            }
            float x = w - pitch * 0.5f - (k + frac - 1) * pitch;
            if (x < -pitch) {
                break;
            }
            int from = (int) (slot * SLOT_MS / 50);
            int to = (int) (((slot + 1) * SLOT_MS - 1) / 50);
            int level = 0;
            for (int i = from; i <= to && count > 0; i++) {
                level = Math.max(level, levelAt.applyAsInt(Math.min(i, count - 1))); // not in yet: the latest
            }
            if (k == 0) {
                level = (int) (level * Math.min(1f, frac * 1.6f));
            }
            float bar = Math.max(stroke * 1.05f, h * 0.95f * (float) Math.sqrt(Math.min(100, level) / 100f));
            float alpha = Math.max(0f, Math.min(1f, x / fadeOver));
            paint.setColor((color & 0x00FFFFFF) | (Math.round(alpha * (color >>> 24)) << 24));
            float half = (bar - stroke) / 2f;
            canvas.drawLine(x, h / 2f - half, x, h / 2f + half, paint);
        }
    }
}
