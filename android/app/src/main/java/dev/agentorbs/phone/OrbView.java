package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * An orb in its own colours, moving as on the computer: it breathes, sends
 * out ripples while an answer waits, turns an arc while it works (or while
 * your words are being read), glows while it speaks, and turns coral while
 * it listens to you.
 */
public class OrbView extends View {
    private static final int[] CORAL = {0xFFEB3D6B, 0xFFFF758F, 0xFFFFCCD6, 0xFFFFF7FA};
    private static final float BURST_S = 2.1f;
    private static final float EVERY_S = 5.5f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final long born = System.currentTimeMillis();
    private final float seed = (float) Math.random() * 10f; // orbs never move in step
    private Orb orb;
    private boolean playing;
    private boolean listening;
    private boolean busy;
    private int level;
    private float coral; // eased toward 1 while listening
    private int restFps = 60; // when nothing happens, this often (floating orbs: rarely, for the battery)

    public OrbView(Context context) {
        this(context, null);
    }

    public OrbView(Context context, AttributeSet attrs) {
        super(context, attrs);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
    }

    void setOrb(Orb orb) {
        this.orb = orb;
        invalidate();
    }

    /** How often a quiet orb redraws; a working, speaking or listening one always moves smoothly. */
    void setRestFps(int fps) {
        restFps = Math.max(1, Math.min(60, fps));
    }

    /** What the phone is doing with this orb right now. */
    void setLive(boolean playing, boolean listening, boolean busy, int level) {
        this.playing = playing;
        this.listening = listening;
        this.busy = busy;
        this.level = level;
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
        float r = half * 0.62f;
        float t = (System.currentTimeMillis() - born) / 1000f + seed;
        boolean news = orb.hasNews() && !playing && !listening;

        coral += ((listening ? 1f : 0f) - coral) * 0.18f;
        int[] c = new int[4];
        for (int i = 0; i < 4; i++) {
            c[i] = mix(orb.colors[i], CORAL[i], coral * 0.78f);
        }
        int deep = c[0], mid = c[1], light = c[2], cloud = c[3];

        float breath = 1f + 0.025f * (float) Math.sin(t * 0.9f);
        if (playing) {
            breath += 0.03f + 0.025f * (float) Math.sin(t * 4.2f);
        }
        if (listening) {
            breath += 0.04f + level / 100f * 0.08f;
        }
        float burst = 0f; // 0..1 while a ripple goes out
        if (news) {
            float u = (t % EVERY_S) / BURST_S;
            if (u <= 1f) {
                burst = (float) Math.pow(Math.sin(Math.PI * u), 0.85);
            }
            breath += 0.04f * burst;
        }
        r *= breath;

        int glow = playing || listening ? 175 : 120;
        glow = Math.min(230, glow + (int) (90 * burst));
        paint.setShader(new RadialGradient(cx, cy, half,
                new int[]{withAlpha(mid, glow), withAlpha(mid, glow), withAlpha(mid, 0)},
                new float[]{0f, Math.min(0.95f, r / half), 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, half, paint);
        paint.setShader(null);

        if (news) { // ripples, as when an answer arrives on the computer
            float u = (t % EVERY_S) / BURST_S;
            for (float[] wave : new float[][]{{0f, 0.82f, 0.76f}, {0.2f, 1f, 0.48f}}) {
                if (u >= wave[0] && u <= wave[1]) {
                    float l = (u - wave[0]) / (wave[1] - wave[0]);
                    float radius = r + (half - r - 2f) * (1f - (float) Math.pow(1f - l, 2.2));
                    float alpha = wave[2] * Math.min(1f, l / 0.14f) * (float) Math.pow(1f - l, 1.35);
                    line.setColor(withAlpha(mid, (int) (255 * alpha)));
                    line.setStrokeWidth(half * 0.025f);
                    canvas.drawCircle(cx, cy, radius, line);
                }
            }
        }

        paint.setShader(new RadialGradient(cx - r * 0.32f, cy - r * 0.4f, r * 1.35f,
                new int[]{cloud, light, mid, deep}, new float[]{0f, 0.22f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, r, paint);
        paint.setShader(null);

        if ("working".equals(orb.state) || busy) {
            line.setColor(light);
            line.setStrokeWidth(Math.max(2f, r * 0.06f));
            float pad = r + line.getStrokeWidth() * 2f;
            float start = (t * 220f) % 360f;
            canvas.drawArc(cx - pad, cy - pad, cx + pad, cy + pad, start, 100, false, line);
        }
        boolean busyNow = "working".equals(orb.state) || busy || playing || listening || news;
        if (busyNow || restFps >= 60) {
            postInvalidateOnAnimation(); // it is never quite still, like the orbs on the computer
        } else {
            postInvalidateDelayed(1000 / restFps);
        }
    }

    private static int mix(int a, int b, float k) {
        int r = (int) (((a >> 16) & 0xFF) + ((((b >> 16) & 0xFF) - ((a >> 16) & 0xFF)) * k));
        int g = (int) (((a >> 8) & 0xFF) + ((((b >> 8) & 0xFF) - ((a >> 8) & 0xFF)) * k));
        int bl = (int) ((a & 0xFF) + (((b & 0xFF) - (a & 0xFF)) * k));
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (Math.max(0, Math.min(255, alpha)) << 24);
    }
}
