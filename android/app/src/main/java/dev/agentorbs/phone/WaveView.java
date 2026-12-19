package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** A voice message's shape: bars, the part already heard brighter. */
public class WaveView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int[] peaks = new int[0];
    private float progress; // 0..1 while it plays
    private int color = 0xFFEEF0F4;

    public WaveView(Context context) {
        super(context);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void set(int[] peaks, int color) {
        this.peaks = peaks == null ? new int[0] : peaks;
        this.color = color;
        invalidate();
    }

    void setProgress(float progress) {
        if (progress != this.progress) {
            this.progress = progress;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int n = Math.max(1, peaks.length);
        float w = getWidth();
        float h = getHeight();
        float step = w / n;
        paint.setStrokeWidth(Math.max(2f, step * 0.55f));
        for (int i = 0; i < peaks.length; i++) {
            float x = step * (i + 0.5f);
            float bar = Math.max(h * 0.12f, h * 0.9f * Math.min(100, peaks[i]) / 100f);
            boolean heard = progress > 0 && (i + 0.5f) / n <= progress;
            paint.setColor(heard ? color : (color & 0x00FFFFFF) | 0x77000000);
            canvas.drawLine(x, (h - bar) / 2f, x, (h + bar) / 2f, paint);
        }
    }
}
