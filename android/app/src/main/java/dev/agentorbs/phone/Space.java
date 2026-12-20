package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The space look, as the laptop draws it (app/agent_orbs/space.py): each orb a little world (a sun, a moon, an
 * eclipse, a black hole, Saturn, Jupiter, the Earth), chosen with Bastien in December 2026. A world is drawn on a
 * small grid (its body 72 or 48 pixels across), then enlarged, from maps the laptop made, shipped in assets/space
 * (android/space_maps.py). The theme string is "space:design/variant", e.g. "space:moon/blood-crescent".
 */
final class Space {
    private Space() {
    }

    // the maps ------------------------------------------------------------------------------------------------
    static final class Map {
        final int w, h, c;
        final float[] v; // (row × w + column) × c + channel, 0..1

        Map(int w, int h, int c, float[] v) {
            this.w = w;
            this.h = h;
            this.c = c;
            this.v = v;
        }
    }

    private static final HashMap<String, Map> MAPS = new HashMap<>();
    private static final HashSet<String> ASKED = new HashSet<>();
    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor();

    /** The map if loaded, else null (it is then read in the background: the orb shows a plain ball meanwhile). */
    static Map map(Context context, String name, int channels) {
        synchronized (MAPS) {
            Map found = MAPS.get(name);
            if (found != null || !ASKED.add(name)) {
                return found;
            }
        }
        Context app = context.getApplicationContext();
        LOADER.execute(() -> {
            Map loaded = load(app, name, channels);
            if (loaded != null) {
                synchronized (MAPS) {
                    MAPS.put(name, loaded);
                }
            }
        });
        return null;
    }

    private static Map load(Context context, String name, int channels) {
        try {
            int w = 0;
            int h = 0;
            int[][] parts = new int[(channels + 2) / 3][];
            for (int part = 0; part < parts.length; part++) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inScaled = false;
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap b;
                try (InputStream in = context.getAssets().open("space/" + name + (part == 0 ? "" : "." + part) + ".png")) {
                    b = BitmapFactory.decodeStream(in, null, options);
                }
                w = b.getWidth();
                h = b.getHeight();
                parts[part] = new int[w * h];
                b.getPixels(parts[part], 0, w, 0, 0, w, h);
                b.recycle();
            }
            float[] v = new float[w * h * channels];
            for (int i = 0; i < w * h; i++) {
                for (int k = 0; k < channels; k++) {
                    int p = parts[k / 3][i];
                    v[i * channels + k] = ((p >> (16 - 8 * (k % 3))) & 0xFF) / 255f;
                }
            }
            return new Map(w, h, channels, v);
        } catch (Exception e) {
            return null;
        }
    }

    // helpers -----------------------------------------------------------------------------------------------------
    private static final double PI = Math.PI;

    static float clamp(float x, float a, float b) {
        return x < a ? a : Math.min(x, b);
    }

    static float smoothstep(float a, float b, float x) {
        float t = clamp((x - a) / (b - a), 0f, 1f);
        return t * t * (3 - 2 * t);
    }

    private static double fmod(double x, double m) {
        return x - m * Math.floor(x / m);
    }

    private static float exp(float x) {
        return (float) Math.exp(x);
    }

    private static float sin(double x) {
        return (float) Math.sin(x);
    }

    /** A colour ramp of 256 entries (r, g, b) from stops at [0..1]. */
    static float[] lut(float[] at, int[] colours) {
        float[] out = new float[256 * 3];
        for (int i = 0; i < 256; i++) {
            float x = i / 255f;
            int k = 0;
            while (k < at.length && at[k] < x) {
                k++;
            }
            int a = Math.max(0, k - 1);
            int b = Math.min(at.length - 1, k);
            float t = (k <= 0 || k >= at.length) ? 0f : (x - at[a]) / Math.max(1e-6f, at[b] - at[a]);
            if (k >= at.length) {
                a = b;
            }
            for (int ch = 0; ch < 3; ch++) {
                int sh = 16 - 8 * ch;
                float ca = ((colours[a] >> sh) & 0xFF) / 255f;
                float cb = ((colours[b] >> sh) & 0xFF) / 255f;
                out[i * 3 + ch] = ca + (cb - ca) * t;
            }
        }
        return out;
    }

    private static int index(float v) {
        return Math.max(0, Math.min(255, (int) (v * 255)));
    }

    /** Bilinear sample of a sphere map at (lon, lat): channels k0 .. k0 + n - 1 into out. */
    static void sample(Map m, double lon, double lat, int k0, int n, float[] out) {
        double fx = fmod((lon + PI) / (2 * PI), 1.0) * m.w - 0.5;
        double fy = (PI / 2 - lat) / PI * m.h - 0.5;
        int x0 = (int) Math.floor(fx);
        float tx = (float) (fx - x0);
        int y0 = Math.max(0, Math.min(m.h - 1, (int) Math.floor(fy)));
        float ty = clamp((float) (fy - y0), 0f, 1f);
        x0 = Math.floorMod(x0, m.w);
        int x1 = (x0 + 1) % m.w;
        int y1 = Math.min(y0 + 1, m.h - 1);
        int a = (y0 * m.w + x0) * m.c;
        int b = (y0 * m.w + x1) * m.c;
        int c = (y1 * m.w + x0) * m.c;
        int d = (y1 * m.w + x1) * m.c;
        float[] v = m.v;
        for (int k = 0; k < n; k++) {
            int kk = k0 + k;
            float top = v[a + kk] * (1 - tx) + v[b + kk] * tx;
            float bottom = v[c + kk] * (1 - tx) + v[d + kk] * tx;
            out[k] = top * (1 - ty) + bottom * ty;
        }
    }

    /** Nearest sample of an (angle × radius) map. */
    static float polar(Map m, double angle, float r01) {
        int ia = ((int) (fmod(angle, 2 * PI) / (2 * PI) * m.h)) % m.h;
        int ir = Math.max(0, Math.min(m.w - 1, (int) (r01 * (m.w - 1))));
        return m.v[(ia * m.w + ir) * m.c];
    }

    static int argb(float a, float r, float g, float b) {
        return (Math.round(clamp(a, 0f, 1f) * 255) << 24) | (Math.round(clamp(r, 0f, 1f) * 255) << 16)
                | (Math.round(clamp(g, 0f, 1f) * 255) << 8) | Math.round(clamp(b, 0f, 1f) * 255);
    }

    /** A sphere's visible disc, d pixels across: each pixel's normal (y up) and an edge alpha. */
    static final class Disc {
        final float[] nx, ny, nz, alpha;

        Disc(int d) {
            int n = d * d;
            nx = new float[n];
            ny = new float[n];
            nz = new float[n];
            alpha = new float[n];
            for (int row = 0; row < d; row++) {
                for (int col = 0; col < d; col++) {
                    int i = row * d + col;
                    float x = (col + 0.5f) / d * 2 - 1;
                    float y = (row + 0.5f) / d * 2 - 1;
                    float rr = x * x + y * y;
                    alpha[i] = clamp((1 - (float) Math.sqrt(rr)) * d / 2f + 0.5f, 0f, 1f);
                    nx[i] = x;
                    ny[i] = -y;
                    nz[i] = (float) Math.sqrt(Math.max(0f, 1 - rr));
                }
            }
        }
    }

    /** A square of n pixels covering -extent .. extent (in R): x right, y down, radius, angle. */
    static final class Grid {
        final float[] x, y, rho, ang;

        Grid(int n, float extent) {
            int size = n * n;
            x = new float[size];
            y = new float[size];
            rho = new float[size];
            ang = new float[size];
            for (int row = 0; row < n; row++) {
                for (int col = 0; col < n; col++) {
                    int i = row * n + col;
                    float px = ((col + 0.5f) / n * 2 - 1) * extent;
                    float py = ((row + 0.5f) / n * 2 - 1) * extent;
                    x[i] = px;
                    y[i] = py;
                    rho[i] = (float) Math.sqrt(px * px + py * py);
                    ang[i] = (float) Math.atan2(py, px);
                }
            }
        }
    }

    private static final HashMap<Integer, Disc> DISCS = new HashMap<>();
    private static final HashMap<Long, Grid> GRIDS = new HashMap<>();

    static synchronized Disc disc(int d) {
        Disc found = DISCS.get(d);
        if (found == null) {
            found = new Disc(d);
            DISCS.put(d, found);
        }
        return found;
    }

    static synchronized Grid grid(int n, float extent) {
        long key = n * 100000L + Math.round(extent * 1000);
        Grid found = GRIDS.get(key);
        if (found == null) {
            found = new Grid(n, extent);
            GRIDS.put(key, found);
        }
        return found;
    }

    private static float[] unit(float[] l) {
        float n = (float) Math.sqrt(l[0] * l[0] + l[1] * l[1] + l[2] * l[2]);
        return new float[]{l[0] / n, l[1] / n, l[2] / n};
    }

    // the worlds ------------------------------------------------------------------------------------------------
    /**
     * What the orb needs from a world: its halo (colour, strength, reach), its body's radius in R, and a picture
     * on a square of side(px) pixels covering -extent .. extent R, the body px pixels across.
     */
    abstract static class World {
        int glow = 0xFF888888;
        float glowAlpha; // as tuned in the mocks; drawn at 60 % (Bastien found the first halos too strong)
        float reach = 1.5f;
        float body = 1f;
        float extent = 1f;
        final float[] scratch = new float[6];

        float haloAlpha(double t) {
            return glowAlpha * 0.6f;
        }

        /** In world radii: half as wide as the mocks' (Bastien, twice: less halo, more world). */
        float haloRadius() {
            return body * (1f + (reach - 1f) * 0.5f);
        }

        /** How much larger than the orb a world is drawn: 10 % (the room its halo gave up), less for an eclipse. */
        float scale() {
            return Math.max(1f, Math.min(1.1f, 1.8f / extent));
        }

        int side(int px) {
            return px;
        }

        /** Draws the world at time t into out (side × side, ARGB); false while its maps are being read. */
        abstract boolean render(Context context, double t, int px, int[] out);
    }

    static final class Sun extends World {
        private static final float[][] HAZE = {{-0.35f, 0.05f, 0.020f}, {-0.05f, 0.035f, 0.015f},
                {0.3f, 0.06f, 0.012f}, {0.55f, 0.04f, 0.018f}};
        final float[] table;
        final String map;
        final boolean giant;

        Sun(float[] at, int[] colours, String map, boolean giant, int glow, float glowAlpha) {
            this.table = lut(at, colours);
            this.map = map;
            this.giant = giant;
            this.glow = glow;
            this.glowAlpha = glowAlpha;
            reach = 1.7f;
        }

        @Override
        float haloAlpha(double t) {
            return glowAlpha * 0.6f * (0.85f + 0.15f * sin(t * 1.7));
        }

        @Override
        boolean render(Context context, double t, int px, int[] out) {
            Map m = map(context, map, 2);
            if (m == null) {
                return false;
            }
            Disc dc = disc(px);
            double spin = t * 0.06;
            double ct = Math.cos(0.25);
            double st = Math.sin(0.25);
            float w = 0.5f + 0.5f * sin(t * 0.5);
            float[] s = scratch;
            for (int i = 0; i < px * px; i++) {
                float al = dc.alpha[i];
                if (al <= 0f) {
                    out[i] = 0;
                    continue;
                }
                float nx = dc.nx[i];
                float ny = dc.ny[i];
                float nz = dc.nz[i];
                double y = ny * ct + nz * st;
                double z = -ny * st + nz * ct;
                double lon = Math.atan2(nx, z) + spin;
                double lat = Math.asin(Math.max(-1, Math.min(1, y)));
                sample(m, lon + t * 0.025, lat, 0, 1, s);
                float va = s[0];
                sample(m, lon - t * 0.018, lat, 1, 1, s);
                float v = clamp((va * w + s[0] * (1 - w) - 0.30f) / 0.42f, 0f, 1f);
                float limb = 0.42f + 0.58f * (float) Math.pow(nz, 0.55);
                float r;
                float g;
                float b;
                if (giant) { // big, slow cells
                    int k = index(v * 0.78f + 0.18f * limb) * 3;
                    r = table[k] * limb;
                    g = table[k + 1] * limb;
                    b = table[k + 2] * limb;
                } else { // a setting sun: warmer at the top, deeper at the foot, crossed by drifting haze
                    float base = 0.30f + 0.45f * (ny + 1) / 2 + 0.12f * (v - 0.5f) + 0.18f * limb;
                    int k = index(clamp(base, 0f, 1f)) * 3;
                    float f = 0.55f + 0.45f * limb;
                    r = table[k] * f;
                    g = table[k + 1] * f;
                    b = table[k + 2] * f;
                    float haze = 0f;
                    for (int q = 0; q < 4; q++) {
                        float yk = (float) fmod(HAZE[q][0] - t * HAZE[q][2] + 1, 2) - 1;
                        float wave = 0.02f * sin(nx * 5 + t * 0.4 + q);
                        float d = (ny - yk - wave) / HAZE[q][1];
                        haze += exp(-d * d) * (0.5f + 0.5f * sin(nx * 2.5 + q * 1.7 + t * 0.1));
                    }
                    haze = clamp(haze, 0f, 1f);
                    float keep = 1 - 0.22f * haze;
                    r = r * keep + 0.42f * 0.12f * haze;
                    g = g * keep + 0.12f * 0.12f * haze;
                    b = b * keep + 0.18f * 0.12f * haze;
                }
                out[i] = argb(al, r, g, b);
            }
            return true;
        }
    }

    static final class Moon extends World {
        private static final float[] SHINE = {0x9F / 255f, 0xB2 / 255f, 0xD9 / 255f}; // earthshine
        final float[] tint;
        final float[] light;
        final float ambient;

        Moon(float[] tint, float[] light, float ambient, int glow, float glowAlpha) {
            this.tint = tint;
            this.light = unit(light);
            this.ambient = ambient;
            this.glow = glow;
            this.glowAlpha = glowAlpha;
            reach = 1.55f;
        }

        @Override
        float haloAlpha(double t) {
            return glowAlpha * 0.6f * (0.9f + 0.1f * sin(t));
        }

        @Override
        boolean render(Context context, double t, int px, int[] out) {
            Map m = map(context, "moon", 1);
            if (m == null) {
                return false;
            }
            Disc dc = disc(px);
            double spin = 0.4 + t * 0.05;
            double ct = Math.cos(0.1);
            double st = Math.sin(0.1);
            float[] s = scratch;
            for (int i = 0; i < px * px; i++) {
                float al = dc.alpha[i];
                if (al <= 0f) {
                    out[i] = 0;
                    continue;
                }
                float nx = dc.nx[i];
                float ny = dc.ny[i];
                float nz = dc.nz[i];
                double y = ny * ct + nz * st;
                double z = -ny * st + nz * ct;
                sample(m, Math.atan2(nx, z) + spin, Math.asin(Math.max(-1, Math.min(1, y))), 0, 1, s);
                float lit = clamp(nx * light[0] + ny * light[1] + nz * light[2], 0f, 1f);
                lit = smoothstep(0f, 0.25f, lit) * (0.35f + 0.65f * lit);
                float v = s[0];
                out[i] = argb(al, v * (tint[0] * lit + SHINE[0] * ambient), v * (tint[1] * lit + SHINE[1] * ambient),
                        v * (tint[2] * lit + SHINE[2] * ambient));
            }
            return true;
        }
    }

    /** The moon's dark disc is the orb, the corona its aura (no halo of its own). */
    static final class Eclipse extends World {
        final float[] table;
        final boolean red;
        final boolean diamond;

        Eclipse(float[] at, int[] colours, boolean red, boolean diamond, int glow) {
            this.table = lut(at, colours);
            this.red = red;
            this.diamond = diamond;
            this.glow = glow;
            extent = 1.85f;
        }

        @Override
        int side(int px) {
            return (int) (px * extent);
        }

        @Override
        boolean render(Context context, double t, int px, int[] out) {
            Map m = map(context, red ? "corona-red" : "corona", 1);
            if (m == null) {
                return false;
            }
            int n = side(px);
            Grid gr = grid(n, extent);
            float flicker = 0.93f + 0.07f * sin(t * 1.4);
            double ba = -0.75 + 0.05 * Math.sin(t * 0.3);
            float bx = (float) Math.cos(ba);
            float by = (float) Math.sin(ba);
            float pulse = 0.75f + 0.25f * sin(t * 2.2);
            float cr = (float) Math.cos(t * 0.15);
            float sr = (float) Math.sin(t * 0.15);
            for (int i = 0; i < n * n; i++) {
                float r = gr.rho[i];
                float fade = 1 - smoothstep(extent * 0.8f, extent, r); // the corona dies out before the edge
                if (fade <= 0f) {
                    out[i] = 0;
                    continue;
                }
                float r01 = clamp((r - 1) / 0.85f, 0f, 1f);
                float s = 0.5f * polar(m, gr.ang[i] + t * 0.03, r01) + 0.5f * polar(m, -gr.ang[i] + 1.3 - t * 0.02, r01);
                float fall = exp(-Math.max(r - 1f, 0f) / (0.22f + 0.42f * s));
                float v = clamp(fall * (0.55f + 0.85f * s) * flicker, 0f, 1f);
                float dr = (r - 1f) / 0.018f;
                float chromo = exp(-dr * dr) * 0.9f;
                v = clamp(v + chromo * 0.6f, 0f, 1f);
                int k = index(v) * 3;
                float cR = table[k] + chromo * 0.4f;
                float cG = table[k + 1] + 0.35f * chromo * 0.4f;
                float cB = table[k + 2] + 0.45f * chromo * 0.4f;
                float a = clamp(v * 1.25f, 0f, 1f);
                if (r < 1f) { // a faint earthshine: the moon reads as a ball
                    float shade = 0.018f + 0.03f * (float) Math.sqrt(1 - r);
                    cR = shade;
                    cG = shade;
                    cB = shade * 1.25f;
                    a = 1f;
                }
                if (diamond) {
                    float dx = gr.x[i] - bx;
                    float dy = gr.y[i] - by;
                    float spot = exp(-(dx * dx + dy * dy) / (0.006f * pulse)) * 1.2f;
                    float ux = Math.abs(dx * cr + dy * sr);
                    float uy = Math.abs(-dx * sr + dy * cr);
                    float rays = exp(-uy / 0.008f) * exp(-ux / (0.3f * pulse)) + exp(-ux / 0.008f) * exp(-uy / (0.3f * pulse));
                    float glint = clamp(spot + rays * 0.8f, 0f, 1.5f);
                    cR += glint;
                    cG += glint;
                    cB += glint;
                    a = clamp(a + glint, 0f, 1f);
                }
                out[i] = argb(a * fade, cR, cG, cB);
            }
            return true;
        }
    }

    /** The shadow is most of the orb, the disc and its bent light around it (no halo of its own). */
    static final class BlackHole extends World {
        private static final float RSH = 0.58f, RIN = 0.84f, ROUT = 1.46f;
        final float[] table = lut(new float[]{0f, 0.3f, 0.6f, 0.85f, 1f},
                new int[]{0xFF000000, 0xFF5A1606, 0xFFE2701F, 0xFFFFD29A, 0xFFFFFFFF});
        final boolean faceOn;

        BlackHole(boolean faceOn) {
            this.faceOn = faceOn;
            glow = 0xFFE2701F;
            extent = 1.5f;
            body = 0.58f;
        }

        @Override
        int side(int px) {
            return (int) (px * extent);
        }

        @Override
        boolean render(Context context, double t, int px, int[] out) {
            Map m = map(context, "streaks", 1);
            if (m == null) {
                return false;
            }
            int n = side(px);
            Grid gr = grid(n, extent);
            float k = faceOn ? 1f : 0.24f;
            for (int i = 0; i < n * n; i++) {
                float X = gr.x[i];
                float Y = gr.y[i];
                float rho = gr.rho[i];
                float u = X;
                float v = Y / k;
                float rd = (float) Math.sqrt(u * u + v * v);
                double phd = Math.atan2(v, u);
                double omega = 0.55 * Math.pow(clamp(rd, RIN, ROUT) / RIN, -1.5);
                double twist = faceOn ? 1.6 * Math.log(Math.max(rd, 0.05f)) : 0.0;
                float st = polar(m, phd - omega * t + twist, clamp((rd - RIN) / (ROUT - RIN), 0f, 1f));
                float prof = smoothstep(RIN, RIN + 0.12f, rd) * (1 - smoothstep(ROUT - 0.45f, ROUT, rd))
                        * (float) Math.pow(RIN / Math.max(rd, RIN), 1.1);
                float doppler = faceOn ? 1f : 1 + 0.55f * (float) Math.cos(phd + PI);
                float disk = clamp(prof * (0.35f + 0.85f * st) * doppler, 0f, 1.4f);
                boolean front = !faceOn && v > 0;
                float diskBack = (front || rho < RSH * 1.04f) ? 0f : disk;
                float diskFront = front ? disk : 0f;
                float lens = 0f;
                if (!faceOn) { // the far side, bent up over the shadow (and faintly under it)
                    float lr = clamp((rho - RSH * 1.15f) / 0.5f, 0f, 1f);
                    float d1 = (rho - RSH * 1.42f) / 0.16f;
                    lens = exp(-d1 * d1) * smoothstep(0.05f, -0.35f, Y)
                            * (0.45f + 0.7f * polar(m, gr.ang[i] - t * 0.6, lr)) * 0.95f;
                    float d2 = (rho - RSH * 1.16f) / 0.06f;
                    lens += exp(-d2 * d2) * smoothstep(-0.05f, 0.3f, Y) * 0.5f;
                }
                float d3 = (rho - RSH * 1.03f) / 0.018f;
                float ring = exp(-d3 * d3) * 1.1f;
                boolean shadow = rho < RSH;
                float light = Math.max(shadow ? 0f : clamp(diskBack + lens + ring, 0f, 1.3f), diskFront);
                if (shadow && diskFront < 0.02f) {
                    out[i] = 0xFF000000;
                    continue;
                }
                int c = index(clamp(light / 1.2f, 0f, 1f)) * 3;
                out[i] = argb(clamp(light * 1.6f, 0f, 1f), table[c], table[c + 1], table[c + 2]);
            }
            return true;
        }
    }

    static final class Saturn extends World {
        private static final float RINGS = 1.85f; // planet radii: the rings, drawn nearer than they are
        final float[] light;
        final float opening = 0.40f;
        final float tilt = -0.32f;

        Saturn(float[] light) {
            this.light = unit(light);
            glow = 0xFFE2C48A;
            glowAlpha = 0.30f;
            reach = 1.5f;
            body = 0.78f; // the planet gets more of the orb
            extent = body * RINGS;
        }

        private static float rings(float r) {
            float c = smoothstep(1.14f, 1.18f, r) * (1 - smoothstep(1.30f, 1.32f, r)) * 0.35f;
            float b = smoothstep(1.32f, 1.35f, r) * (1 - smoothstep(1.57f, 1.59f, r)) * (0.85f + 0.15f * sin(r * 70));
            float a = smoothstep(1.63f, 1.65f, r) * (1 - smoothstep(1.79f, 1.81f, r)) * (0.65f + 0.1f * sin(r * 100));
            return clamp(c + b + a, 0f, 1f);
        }

        @Override
        int side(int px) {
            return (int) (px * body * RINGS);
        }

        @Override
        boolean render(Context context, double t, int px, int[] out) {
            Map m = map(context, "saturn", 3);
            if (m == null) {
                return false;
            }
            int n = side(px);
            Grid gr = grid(n, RINGS);
            float ct = (float) Math.cos(tilt);
            float st = (float) Math.sin(tilt);
            float[] L = light;
            float ringLit = 0.35f + 0.65f * Math.max(0.15f, Math.abs(L[0]) * 0.6f + Math.max(0f, L[2]) * 0.8f);
            float rr0 = 0.93f * ringLit;
            float rg0 = 0.85f * ringLit;
            float rb0 = 0.68f * ringLit;
            float sdx = L[0];
            float sdy = -L[1]; // the sun's direction on the screen
            float norm = (float) Math.hypot(sdx, sdy);
            boolean shadowed = norm > 0.05f;
            if (shadowed) {
                sdx /= norm;
                sdy /= norm;
            }
            float strength = 0.7f * clamp(1 - L[2], 0f, 1f);
            float[] s = scratch;
            for (int i = 0; i < n * n; i++) {
                float X = gr.x[i];
                float Y = gr.y[i];
                float rho = gr.rho[i];
                float xr = X * ct + Y * st;
                float yr = -X * st + Y * ct;
                float v = yr / opening;
                float rr = (float) Math.sqrt(xr * xr + v * v);
                float ring = rings(rr) * 0.95f * (0.92f + 0.08f * sin(rr * 40 - t * 0.6));
                boolean front = v > 0;
                float shade = 1f;
                if (shadowed && Math.abs(X * sdy - Y * sdx) < 1f && X * sdx + Y * sdy < 0 && rho > 0.98f) {
                    shade = 1 - strength; // the planet's shadow on the rings, away from the sun
                }
                float pa = clamp((1f - rho) * n / (2 * RINGS) + 0.5f, 0f, 1f);
                float pr = 0f;
                float pg = 0f;
                float pb = 0f;
                if (pa > 0f) {
                    float z = (float) Math.sqrt(Math.max(0f, 1 - rho * rho));
                    float lit = clamp(X * L[0] - Y * L[1] + z * L[2], 0f, 1f);
                    float f = (0.04f + 0.96f * smoothstep(0f, 0.3f, lit) * (0.6f + 0.4f * lit)) * (0.75f + 0.25f * z);
                    sample(m, Math.atan2(xr, z) + t * 0.1, Math.asin(clamp(-yr, -1f, 1f)), 0, 3, s);
                    pr = s[0] * f;
                    pg = s[1] * f;
                    pb = s[2] * f;
                }
                float back = front ? 0f : ring;
                float near = front ? ring : 0f;
                // painted back to front, premultiplied: the far rings, the planet, the near rings
                float cr = rr0 * shade * back;
                float cg = rg0 * shade * back;
                float cb = rb0 * shade * back;
                float a = back;
                cr = pr * pa + cr * (1 - pa);
                cg = pg * pa + cg * (1 - pa);
                cb = pb * pa + cb * (1 - pa);
                a = pa + a * (1 - pa);
                cr = rr0 * shade * near + cr * (1 - near);
                cg = rg0 * shade * near + cg * (1 - near);
                cb = rb0 * shade * near + cb * (1 - near);
                a = near + a * (1 - near);
                if (a <= 0f) {
                    out[i] = 0;
                    continue;
                }
                float inv = 1f / Math.max(a, 1e-4f);
                out[i] = argb(a, cr * inv, cg * inv, cb * inv);
            }
            return true;
        }
    }

    static final class Jupiter extends World {
        final String map;
        final float[] light;

        Jupiter(String map, float[] light) {
            this.map = map;
            this.light = unit(light);
            glow = 0xFFD9A46B;
            glowAlpha = 0.30f;
            reach = 1.5f;
        }

        @Override
        boolean render(Context context, double t, int px, int[] out) {
            Map m = map(context, map, 3);
            if (m == null) {
                return false;
            }
            Disc dc = disc(px);
            double spin = t * 0.16;
            double ct = Math.cos(0.05);
            double st = Math.sin(0.05);
            float[] s = scratch;
            for (int i = 0; i < px * px; i++) {
                float al = dc.alpha[i];
                if (al <= 0f) {
                    out[i] = 0;
                    continue;
                }
                float nx = dc.nx[i];
                float ny = dc.ny[i];
                float nz = dc.nz[i];
                double y = ny * ct + nz * st;
                double z = -ny * st + nz * ct;
                sample(m, Math.atan2(nx, z) + spin, Math.asin(Math.max(-1, Math.min(1, y))), 0, 3, s);
                float lit = clamp(nx * light[0] + ny * light[1] + nz * light[2], 0f, 1f);
                float f = (0.06f + 0.94f * smoothstep(0f, 0.35f, lit) * (0.55f + 0.45f * lit)) * (0.7f + 0.3f * nz);
                out[i] = argb(al, s[0] * f, s[1] * f, s[2] * f);
            }
            return true;
        }
    }

    static final class Earth extends World {
        final float[] light;
        final boolean lights;
        final boolean sunrise;

        Earth(float[] light, boolean lights, boolean sunrise) {
            this.light = unit(light);
            this.lights = lights;
            this.sunrise = sunrise;
            glow = 0xFF5FA8FF;
            glowAlpha = lights ? 0.18f : 0.30f;
            reach = 1.45f;
        }

        @Override
        boolean render(Context context, double t, int px, int[] out) {
            Map m = map(context, "earth", 6);
            if (m == null) {
                return false;
            }
            Disc dc = disc(px);
            double spin = t * 0.12;
            double ct = Math.cos(0.35);
            double st = Math.sin(0.35);
            float[] s = scratch;
            float[] cl = new float[1];
            for (int i = 0; i < px * px; i++) {
                float al = dc.alpha[i];
                if (al <= 0f) {
                    out[i] = 0;
                    continue;
                }
                float nx = dc.nx[i];
                float ny = dc.ny[i];
                float nz = dc.nz[i];
                double y = ny * ct + nz * st;
                double z = -ny * st + nz * ct;
                double lon = Math.atan2(nx, z) + spin;
                double lat = Math.asin(Math.max(-1, Math.min(1, y)));
                sample(m, lon, lat, 0, 5, s);
                sample(m, lon + t * 0.03, lat, 5, 1, cl);
                float raw = nx * light[0] + ny * light[1] + nz * light[2];
                float lit = clamp(raw, 0f, 1f);
                float day = smoothstep(-0.02f, 0.22f, lit);
                float f = (lights ? 0.08f : 0.04f) + 0.96f * day * (0.55f + 0.45f * lit);
                float c = cl[0];
                float white = (0.05f + 0.95f * day) * c;
                float r = s[0] * f * (1 - c) + white;
                float g = s[1] * f * (1 - c) + white;
                float b = s[2] * f * (1 - c) + white;
                if (lights) {
                    float city = s[4] * (1 - smoothstep(0f, 0.15f, lit)) * 1.3f;
                    r += city;
                    g += 0.78f * city;
                    b += 0.38f * city;
                }
                float atm = (float) Math.pow(1 - nz, 2.5);
                float air = atm * (0.15f + 0.85f * day) * 0.75f;
                r += 0.35f * air;
                g += 0.6f * air;
                b += air;
                if (sunrise) { // the terminator, warm
                    float d = (raw - 0.03f) / 0.13f;
                    float band = exp(-d * d) * (0.12f + 0.88f * atm) * 0.55f;
                    r += band;
                    g += 0.45f * band;
                    b += 0.15f * band;
                }
                out[i] = argb(al, r, g, b);
            }
            return true;
        }
    }

    // Bastien's choice of 20/12/2026: every variant he kept (on the laptop, an orb's second roll lands on one)
    private static final float[] AT5 = {0f, 0.35f, 0.65f, 0.88f, 1f};
    private static final int[] SUNSET = {0xFF3A0D06, 0xFF7E1E0C, 0xFFC24A16, 0xFFE07A2C, 0xFFF2A055};
    private static final float[] AT_GIANT = {0f, 0.4f, 0.75f, 1f};
    private static final int[] GIANT = {0xFF2A0504, 0xFF6E140C, 0xFFB8361C, 0xFFE98A55};
    private static final int[] DUSK = {0xFF24060A, 0xFF5E1210, 0xFFA8301A, 0xFFD2602C, 0xFFE8915A};
    private static final float[] AT_CORONA = {0f, 0.3f, 0.6f, 0.85f, 1f};
    private static final int[] CORONA = {0xFF000000, 0xFF3B2C1A, 0xFFC9A877, 0xFFF7E8C8, 0xFFFFFFFF};
    private static final float[] AT_RED = {0f, 0.35f, 0.65f, 0.9f, 1f};
    private static final int[] RED_CORONA = {0xFF000000, 0xFF3A0A04, 0xFFB23A10, 0xFFF2873A, 0xFFFFD2A0};
    private static final float[] CRESCENT = {-0.9f, 0.12f, -0.6f};
    private static final int MOONLIGHT = 0xFFC9D2E3;
    private static final int BLOOD = 0xFFB3361E;

    private static final HashMap<String, World> VARIANTS = new HashMap<>();

    /** Every world, a design to a row: the order an orb's profile shows them in. */
    static final String[][] ROWS = {
            {"sun/sunset", "sun/red-giant", "sun/dusk", "sun/red-sunset"},
            {"moon/crescent", "moon/blood-moon", "moon/blood-crescent", "moon/half-moon"},
            {"eclipse/total", "eclipse/diamond-ring", "eclipse/red-corona"},
            {"black-hole/accretion-disk", "black-hole/from-above"},
            {"saturn/night-side", "saturn/half-lit", "saturn/day-side"},
            {"jupiter/storms", "jupiter/crescent", "jupiter/stormy-crescent", "jupiter/half-lit-storms"},
            {"earth/blue-marble", "earth/night-lights", "earth/sunrise", "earth/twilight"},
    };

    static {
        VARIANTS.put("sun/sunset", new Sun(AT5, SUNSET, "sun-2.6", false, 0xFFC8501A, 0.50f));
        VARIANTS.put("sun/red-giant", new Sun(AT_GIANT, GIANT, "sun-2.2", true, 0xFFA82A1C, 0.55f));
        VARIANTS.put("sun/dusk", new Sun(AT5, DUSK, "sun-2.6", false, 0xFFA8301A, 0.50f));
        VARIANTS.put("sun/red-sunset", new Sun(AT_GIANT, GIANT, "sun-2.6", false, 0xFFA82A1C, 0.50f));
        VARIANTS.put("moon/crescent", new Moon(new float[]{0.95f, 0.95f, 0.97f}, CRESCENT, 0.10f, MOONLIGHT, 0.16f));
        VARIANTS.put("moon/blood-moon", new Moon(new float[]{0.80f, 0.30f, 0.18f}, new float[]{0.62f, 0.18f, 0.76f}, 0.05f, BLOOD, 0.35f));
        VARIANTS.put("moon/blood-crescent", new Moon(new float[]{0.85f, 0.32f, 0.20f}, CRESCENT, 0.08f, BLOOD, 0.22f));
        VARIANTS.put("moon/half-moon", new Moon(new float[]{0.93f, 0.93f, 0.96f}, new float[]{1.0f, 0.1f, 0.05f}, 0.06f, MOONLIGHT, 0.20f));
        VARIANTS.put("eclipse/total", new Eclipse(AT_CORONA, CORONA, false, false, 0xFFF3D9A4));
        VARIANTS.put("eclipse/diamond-ring", new Eclipse(AT_CORONA, CORONA, false, true, 0xFFF3D9A4));
        VARIANTS.put("eclipse/red-corona", new Eclipse(AT_RED, RED_CORONA, true, false, 0xFFC2481A));
        VARIANTS.put("black-hole/accretion-disk", new BlackHole(false));
        VARIANTS.put("black-hole/from-above", new BlackHole(true));
        VARIANTS.put("saturn/night-side", new Saturn(new float[]{0.9f, 0.25f, -0.35f}));
        VARIANTS.put("saturn/half-lit", new Saturn(new float[]{1.0f, 0.2f, 0.05f}));
        VARIANTS.put("saturn/day-side", new Saturn(new float[]{0.3f, 0.3f, 1.0f}));
        VARIANTS.put("jupiter/storms", new Jupiter("jupiter-2.4", new float[]{0.35f, 0.25f, 1.0f}));
        VARIANTS.put("jupiter/crescent", new Jupiter("jupiter-1.0", new float[]{0.95f, 0.2f, -0.25f}));
        VARIANTS.put("jupiter/stormy-crescent", new Jupiter("jupiter-2.4", new float[]{0.95f, 0.2f, -0.25f}));
        VARIANTS.put("jupiter/half-lit-storms", new Jupiter("jupiter-2.4", new float[]{1.0f, 0.15f, 0.05f}));
        VARIANTS.put("earth/blue-marble", new Earth(new float[]{0.45f, 0.3f, 1.0f}, false, false));
        VARIANTS.put("earth/night-lights", new Earth(new float[]{-0.9f, 0.1f, 0.1f}, true, false));
        VARIANTS.put("earth/sunrise", new Earth(new float[]{0.75f, 0.25f, 0.1f}, false, true));
        VARIANTS.put("earth/twilight", new Earth(new float[]{0.95f, 0.15f, -0.1f}, true, true));
    }

    /** The world of a theme "space:design/variant", or null for any other theme. */
    static World of(String theme) {
        if (theme == null || !theme.startsWith("space:")) {
            return null;
        }
        return VARIANTS.get(theme.substring(6));
    }
}
