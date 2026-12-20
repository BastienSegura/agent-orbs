package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * An orb as the laptop draws it (docs/look.md): a soft droplet that wobbles
 * and breathes, with its own sky inside (drifting clouds, or a slow spiral),
 * the same for each orb on both; or, for the space theme, a little world
 * (Space). It glows, sends out ripples while an answer
 * waits, turns an arc while it works (or while your words are being read),
 * livens up while it speaks and turns coral while it listens to you.
 */
public class OrbView extends View {
    private static final int[] CORAL = {0xFFEB3D6B, 0xFFFF758F, 0xFFFFCCD6, 0xFFFFF7FA};
    private static final int CORAL_GLOW = 0xFFFF708A;
    private static final float LISTEN_MIX = 0.78f;
    private static final float BURST_S = 2.1f;
    private static final float EVERY_S = 5.5f;
    private static final int SEGMENTS = 80;

    // per state, as on the laptop (look.STATES): spin, drift, warp, wobble, swell (base, amp, freq),
    // breath (base, amp, freq), glow alpha (base, amp), glow radius (× R)
    private static final String[] MODES = {"idle", "working", "ready", "playing", "listening"};
    private static final float[][] STATES = {
            {0.30f, 0.24f, 1.25f, 0.048f, 0.70f, 0.30f, 0.85f, 1.00f, 0.028f, 0.70f, 0.30f, 0.12f, 1.46f},
            {0.75f, 0.30f, 1.32f, 0.052f, 0.72f, 0.28f, 1.05f, 1.00f, 0.030f, 0.85f, 0.34f, 0.14f, 1.48f},
            {0.45f, 0.26f, 1.28f, 0.050f, 0.72f, 0.28f, 0.95f, 1.00f, 0.028f, 0.80f, 0.28f, 0.10f, 1.44f},
            {1.05f, 0.38f, 1.42f, 0.068f, 0.76f, 0.24f, 1.45f, 1.00f, 0.042f, 1.30f, 0.48f, 0.20f, 1.60f},
            {1.15f, 0.34f, 1.38f, 0.060f, 0.74f, 0.26f, 1.80f, 1.06f, 0.040f, 1.70f, 0.56f, 0.22f, 1.66f},
    };
    private static final int SPIN = 0, DRIFT = 1, WARP = 2, WOBBLE = 3, SW0 = 4, SW1 = 5, SWF = 6,
            BR0 = 7, BR1 = 8, BRF = 9, GA0 = 10, GA1 = 11, GR = 12;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path drop = new Path();
    private final RectF box = new RectF();
    private final float[] params = STATES[0].clone();
    private Orb orb;
    private Sky sky;
    private Space.World world; // the space theme's world, or null
    private String worldTheme;
    private Bitmap worldImage;
    private int[] worldPixels;
    private double worldT; // the world's own clock: it turns while it is drawn
    private long worldAt;
    private boolean playing;
    private boolean listening;
    private boolean busy;
    private int level;
    private float coral; // eased toward 1 while listening
    private int restFps = 60; // when nothing happens, this often (floating orbs: rarely, for the battery)

    // phases accumulate, so a change of speed never jumps (every sine also gets + seed)
    private float seed;
    private long last;
    private float cloudT, spinT, phSwell, phBreath, phP, spinAngle, spinSpeed;
    private long skyAt; // when the texture was last computed
    private float born = -1; // when ripples began: the first burst at once

    public OrbView(Context context) {
        this(context, null);
    }

    public OrbView(Context context, AttributeSet attrs) {
        super(context, attrs);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
    }

    void setOrb(Orb orb) {
        boolean other = this.orb == null || !this.orb.id.equals(orb.id);
        this.orb = orb;
        if (other) {
            seed = Sky.seedOf(orb.id);
            long h = Sky.djb2(orb.id);
            cloudT = 0;
            spinT = phSwell = phBreath = phP = seed;
            spinAngle = ((h >> 18) % 360) * (float) Math.PI / 180f;
            spinSpeed = 0.48f + 0.40f * ((h >> 7) % 100) / 99f; // its own pace, 7 to 13 s a lap
            worldT = (h % 1000) * 0.1; // each world at its own point of its turn, as on the laptop
        }
        if (orb.theme == null ? worldTheme != null : !orb.theme.equals(worldTheme)) {
            worldTheme = orb.theme;
            world = Space.of(orb.theme);
            worldImage = null;
        }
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

    private int mode(boolean news) {
        if (listening) {
            return 4;
        }
        if (playing) {
            return 3;
        }
        if ("working".equals(orb.state) || busy) {
            return 1;
        }
        return news ? 2 : 0;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (orb == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        float dt = last == 0 ? 0f : Math.min(0.25f, (now - last) / 1000f);
        last = now;
        float t = now / 1000f;
        boolean news = orb.hasNews() && !playing && !listening;
        boolean working = "working".equals(orb.state) || busy;

        // the state's motion, eased in like the laptop's
        float[] target = STATES[mode(news)];
        float ease = 1f - (float) Math.exp(-4f * dt);
        for (int k = 0; k < params.length; k++) {
            params[k] += (target[k] - params[k]) * ease;
        }
        cloudT += params[DRIFT] * dt;
        spinT += params[SPIN] * dt;
        phSwell += params[SWF] * dt;
        phBreath += params[BRF] * dt;
        phP += (playing ? 1.5f : 1.1f) * dt;
        spinAngle += spinSpeed * dt;
        worldT += dt;
        coral += ((listening ? 1f : 0f) - coral) * (1f - (float) Math.exp(-6f * dt));

        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float half = Math.min(w, h) / 2f;
        float R = half * 0.6f; // room around it for the glow and the ripples

        // a ripple burst every few seconds while an answer waits
        float burst = 0f;
        float u = -1f;
        if (news) {
            if (born < 0) {
                born = t;
            }
            u = ((t - born) % EVERY_S) / BURST_S;
            if (u <= 1f) {
                burst = (float) Math.pow(Math.sin(Math.PI * u), 0.85);
            }
        } else {
            born = -1;
        }

        float pp = 0.5f + 0.5f * (float) Math.sin(phP);
        float swell = params[SW0] + params[SW1] * (float) Math.sin(phSwell);
        float breath = params[BR0] + params[BR1] * (float) Math.sin(phBreath) + 0.042f * burst;
        if (listening) {
            breath += level / 100f * 0.05f; // your voice swells it
        }
        float glowAlpha = Math.min(0.88f, params[GA0] + params[GA1] * pp + 0.42f * burst);
        float glowR = Math.min(half / breath, (params[GR] + 0.30f * burst) * R);

        int[] c = new int[4];
        for (int i = 0; i < 4; i++) {
            c[i] = mix(orb.colors[i], CORAL[i], coral * LISTEN_MIX);
        }
        int mid = c[1];
        Space.World world = this.world;
        float Rw = R; // a world: its whole picture inside the view (an eclipse's corona is wide)
        if (world != null) {
            Rw = Math.min(R * world.scale(), half * 0.98f / (world.extent * 1.04f));
            mid = mix(world.glow, CORAL[1], coral * LISTEN_MIX); // ripples and the arc in the world's colour
            c[2] = mix(mid, 0xFFFFFFFF, 0.55f);
        }

        canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(breath, breath);

        if (world == null) {
            // 1. glow: the mid colour, from 0.62 R to the glow radius
            float start = Math.min(0.95f, 0.62f * R / glowR);
            int ga = (int) (255 * glowAlpha);
            paint.setShader(new RadialGradient(0, 0, glowR,
                    new int[]{withAlpha(mid, ga), withAlpha(mid, ga), withAlpha(mid, ga),
                            withAlpha(mid, (int) (ga * 0.26f)), withAlpha(mid, 0)},
                    new float[]{0f, start, start + 0.46f * (1 - start), start + 0.78f * (1 - start), 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawCircle(0, 0, glowR, paint);
            paint.setShader(null);
        } else {
            // 1. a world: its own quiet halo, stronger with the state (as the glow), coral while listening
            float strength = (params[GA0] + params[GA1] * pp) / 0.36f;
            float alpha = Math.min(0.88f, world.haloAlpha(worldT) * strength + 0.30f * burst + 0.45f * coral);
            float reach = world.haloRadius() * Rw;
            reach += (Math.max(reach, 1.75f * Rw) - reach) * coral; // listening reaches past coronas and discs
            float radius = Math.min(half / breath, reach * glowR / (1.46f * R));
            int colour = mix(world.glow, CORAL_GLOW, coral);
            int ga = (int) (255 * alpha);
            paint.setShader(new RadialGradient(0, 0, Math.max(1f, radius),
                    new int[]{withAlpha(colour, ga), withAlpha(colour, ga), withAlpha(colour, 0)},
                    new float[]{0f, 0.6f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(0, 0, radius, paint);
            paint.setShader(null);
            R = Rw * world.body; // the ripples and the arc go round the body
        }

        // 2. ripples during a burst
        if (u >= 0f && u <= 1f) {
            float[][] rings = {{0f, 0.82f, 0.643f, 0.76f}, {0.2f, 1f, 0.536f, 0.48f}};
            for (float[] ring : rings) {
                if (u >= ring[0] && u <= ring[1]) {
                    float l = (u - ring[0]) / (ring[1] - ring[0]);
                    float radius = Math.min(half / breath - 2f, R + ring[2] * R * (1f - (float) Math.pow(1f - l, 2.2)));
                    float alpha = ring[3] * Math.min(1f, l / 0.14f) * (float) Math.pow(1f - l, 1.35);
                    line.setStrokeWidth(R * (0.068f - 0.025f * l));
                    line.setColor(withAlpha(mid, (int) (255 * alpha)));
                    canvas.drawCircle(0, 0, radius, line);
                }
            }
        }

        if (world == null) {
            // 3. the droplet, filled with the mid colour
            droplet(R, params[WOBBLE] * swell, t);
            paint.setColor(mid);
            canvas.drawPath(drop, paint);

            // 4. its sky, enlarged into a square 8% larger than the orb, clipped to the droplet
            Bitmap image = sky(now, R, c, working || playing || listening || news);
            if (image != null) {
                canvas.save();
                canvas.clipPath(drop);
                float side = R * 1.08f;
                box.set(-side, -side, side, side);
                canvas.drawBitmap(image, null, box, paint);
                canvas.restore();
            }
        } else {
            // 3-4. the world: a rigid ball (no wobble), drawn small and enlarged, unclipped (coronas, rings)
            Bitmap image = world(now, world, Rw, working || playing || listening || news);
            if (image != null) {
                float side = Rw * world.extent;
                box.set(-side, -side, side, side);
                canvas.drawBitmap(image, null, box, paint);
            } else { // its maps are being read (a moment, the first time): a plain ball in its colour
                paint.setShader(new RadialGradient(-R * 0.35f, -R * 0.4f, R * 1.5f,
                        mix(world.glow, 0xFFFFFFFF, 0.25f), mix(world.glow, 0xFF000000, 0.7f), Shader.TileMode.CLAMP));
                canvas.drawCircle(0, 0, R, paint);
                paint.setShader(null);
            }
        }

        // 5. working: a thin arc just outside, turning clockwise
        if (working) {
            float pad = R + Math.max(3f, R * 0.11f);
            box.set(-pad, -pad, pad, pad);
            float deg = (float) Math.toDegrees(spinAngle) % 360f;
            line.setColor(withAlpha(mid, 70));
            line.setStrokeWidth(Math.max(4f, R * 0.22f));
            canvas.drawArc(box, deg, 100, false, line);
            line.setColor(withAlpha(c[2], 230));
            line.setStrokeWidth(Math.max(2f, R * 0.08f));
            canvas.drawArc(box, deg, 100, false, line);
        }
        canvas.restore();

        boolean moving = working || playing || listening || news;
        if (moving || restFps >= 60) {
            postInvalidateOnAnimation(); // it is never quite still, like the orbs on the computer
        } else {
            postInvalidateDelayed(1000 / restFps);
        }
    }

    /** The texture, computed again at most this often: big orbs smoothly, small ones less, for the battery. */
    private Bitmap sky(long now, float R, int[] stops, boolean lively) {
        boolean big = R > 70f * getResources().getDisplayMetrics().density / 2f;
        int grid = big ? 72 : 48;
        boolean spiral = "spiral".equals(orb.theme);
        if (sky == null || !sky.id.equals(orb.id) || sky.spiral != spiral || sky.grid != grid) {
            sky = new Sky(orb.id, spiral, grid);
            skyAt = 0;
        }
        long every = restFps < 60 ? Math.max(150, 1000 / restFps) : big ? 40 : lively ? 80 : 125;
        if (now - skyAt >= every) {
            skyAt = now;
            sky.render(cloudT, spinT, params[WARP], stops);
        }
        return sky.bitmap;
    }

    /** The world's picture, drawn again at most as often as a sky; null until its maps are read. */
    private Bitmap world(long now, Space.World world, float R, boolean lively) {
        boolean big = R > 70f * getResources().getDisplayMetrics().density / 2f;
        int px = 72; // as on the laptop, whatever the size: finer, Saturn's rings shimmer
        int side = world.side(px);
        if (worldImage == null || worldImage.getWidth() != side) {
            worldImage = null;
            worldPixels = new int[side * side];
            worldAt = 0;
        }
        long every = restFps < 60 ? Math.max(150, 1000 / restFps) : big ? 40 : lively ? 80 : 125;
        if (now - worldAt >= every || worldImage == null) {
            if (world.render(getContext(), worldT, px, worldPixels)) {
                worldAt = now;
                if (worldImage == null) {
                    worldImage = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
                }
                worldImage.setPixels(worldPixels, 0, side, 0, 0, side, side);
            }
        }
        return worldImage;
    }

    /** An 80-segment droplet: r(θ) = R (1 + w · 0.5 · (three slow waves)). */
    private void droplet(float R, float wob, float phi) {
        drop.reset();
        float s = seed;
        for (int i = 0; i < SEGMENTS; i++) {
            double th = 2 * Math.PI * i / SEGMENTS;
            double wave = Math.sin(2 * th + 0.42 * phi + s)
                    + 0.60 * Math.sin(3 * th - 0.30 * phi + 1.7 * s)
                    + 0.28 * Math.cos(4 * th + 0.22 * phi - 0.9 * s);
            float rr = (float) (R * (1 + wob * 0.5 * wave));
            float px = (float) (rr * Math.cos(th));
            float py = (float) (-rr * Math.sin(th));
            if (i == 0) {
                drop.moveTo(px, py);
            } else {
                drop.lineTo(px, py);
            }
        }
        drop.close();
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
