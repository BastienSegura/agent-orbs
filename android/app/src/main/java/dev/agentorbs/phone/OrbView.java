package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/** An orb in its own colours: a glow, a lit sphere, a turning arc while it works. */
public class OrbView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final long born = System.currentTimeMillis();
    private Orb orb;

    public OrbView(Context context) {
        this(context, null);
    }

    public OrbView(Context context, AttributeSet attrs) {
        super(context, attrs);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeCap(Paint.Cap.ROUND);
    }

    void setOrb(Orb orb) {
        this.orb = orb;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (orb == null) {
            return;
        }
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float half = Math.min(w, h) / 2f;
        float r = half * 0.72f;
        double t = (System.currentTimeMillis() - born) / 1000.0;
        if (orb.hasNews()) {
            r *= 1f + 0.04f * (float) Math.sin(t * 2.6); // breathing: something to hear
        }
        int deep = orb.colors[0];
        int mid = orb.colors[1];
        int light = orb.colors[2];
        int cloud = orb.colors[3];

        paint.setShader(new RadialGradient(cx, cy, half,
                new int[]{withAlpha(mid, 120), withAlpha(mid, 120), withAlpha(mid, 0)},
                new float[]{0f, r / half, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, half, paint);
        paint.setShader(new RadialGradient(cx - r * 0.32f, cy - r * 0.4f, r * 1.35f,
                new int[]{cloud, light, mid, deep}, new float[]{0f, 0.22f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r, paint);
        paint.setShader(null);

        if ("working".equals(orb.state)) {
            arc.setColor(light);
            arc.setStrokeWidth(Math.max(2f, r * 0.07f));
            float pad = r + arc.getStrokeWidth() * 1.8f;
            float start = (float) ((t * 220) % 360);
            canvas.drawArc(cx - pad, cy - pad, cx + pad, cy + pad, start, 100, false, arc);
        }
        if ("working".equals(orb.state) || orb.hasNews()) {
            postInvalidateOnAnimation();
        }
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }
}
