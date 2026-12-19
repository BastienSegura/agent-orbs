package dev.agentorbs.phone;

import android.graphics.Bitmap;

/**
 * The texture inside an orb, as the laptop draws it (docs/look.md): drifting
 * clouds, or for the spiral theme the clouds wound into a slow vortex. Same
 * noise, seed and colouring as the laptop's (clouds.py, spiral.py), so each
 * orb shows the same sky on both. Computed on a small grid, then enlarged.
 */
final class Sky {
    private static final int TABLE = 1024; // the laptop's lattice wraps every 1024 cells

    final String id;
    final boolean spiral;
    final int grid;
    final Bitmap bitmap;
    private final float seed;
    private final boolean broad;
    private final int arms;
    private final float twist;
    private final float turn;
    private final float[] x, y, sx, sy, grain;
    private final int[] pixels;

    Sky(String id, boolean spiral, int grid) {
        this.id = id;
        this.spiral = spiral;
        this.grid = grid;
        long h = djb2(id);
        seed = seedOf(id);
        broad = (h / 7) % 20 == 0; // one orb in 20: broad, softer clouds
        arms = 2 + (int) ((h >> 5) % 2);
        twist = 2.6f + 0.8f * ((h >> 9) % 100) / 99f;
        turn = ((h >> 3) % 2) == 1 ? 1f : -1f;
        int n = grid * grid;
        x = new float[n];
        y = new float[n];
        sx = new float[n];
        sy = new float[n];
        grain = new float[n];
        pixels = new int[n];
        for (int row = 0; row < grid; row++) {
            for (int col = 0; col < grid; col++) {
                int i = row * grid + col;
                float px = (col + 0.5f) / grid * 2 - 1;
                float py = -((row + 0.5f) / grid * 2 - 1); // y points up
                x[i] = px;
                y[i] = py;
                float z = (float) Math.sqrt(Math.max(0f, 1 - Math.min(px * px + py * py, 0.99f)));
                float dome = spiral ? 1.18f - 0.25f * z : 1.25f - 0.35f * z; // tighter at the centre
                sx[i] = px * dome;
                sy[i] = py * dome;
                // the laptop's grain is per cell of its 72 grid: the same cells, whatever this grid
                int gx = col * 72 / grid;
                int gy = row * 72 / grid;
                grain[i] = (spiral ? hash(gx + 311, gy + 97) : hash(gx, gy)) - 0.5f;
                grain[i] *= 0.018f;
            }
        }
        bitmap = Bitmap.createBitmap(grid, grid, Bitmap.Config.ARGB_8888);
    }

    static long djb2(String id) {
        long h = 5381;
        for (byte b : id.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            h = (h * 33 + (b & 0xFF)) & 0xFFFFFFFFL;
        }
        return h;
    }

    /** The orb's seed, as on the laptop: djb2(session id) mod 997 × 0.13. */
    static float seedOf(String id) {
        return (djb2(id) % 997) * 0.13f;
    }

    private static float hash(int ix, int iy) {
        int n = ix * 374761393 + iy * 668265263;
        n = (n ^ (n >>> 13)) * 1274126177;
        n ^= n >>> 16;
        return (n & 0xFFFFFF) / (float) 0xFFFFFF;
    }

    private static int floor(float v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    private static float noise(float px, float py) {
        int fx = floor(px);
        int fy = floor(py);
        float ux = px - fx;
        float uy = py - fy;
        ux = ux * ux * ux * (ux * (ux * 6 - 15) + 10); // quintic fade
        uy = uy * uy * uy * (uy * (uy * 6 - 15) + 10);
        int ix = fx & (TABLE - 1);
        int iy = fy & (TABLE - 1);
        int ix1 = (ix + 1) & (TABLE - 1);
        int iy1 = (iy + 1) & (TABLE - 1);
        float a = hash(ix, iy);
        float b = hash(ix1, iy);
        float c = hash(ix, iy1);
        float d = hash(ix1, iy1);
        float ab = a + (b - a) * ux;
        float cd = c + (d - c) * ux;
        return ab + (cd - ab) * uy;
    }

    /** 4 octaves: amplitude 0.52 then halved; each octave turned about 34° and doubled. */
    private static float fbm4(float px, float py) {
        float total = 0;
        float amp = 0.52f;
        for (int o = 0; o < 4; o++) {
            total += amp * noise(px, py);
            float nx = 1.68f * px - 1.12f * py + 11.3f;
            py = 1.12f * px + 1.68f * py + 7.1f;
            px = nx;
            amp *= 0.5f;
        }
        return total;
    }

    /** 3 octaves: amplitude 0.62 then × 0.38. */
    private static float fbm3(float px, float py) {
        float total = 0;
        float amp = 0.62f;
        for (int o = 0; o < 3; o++) {
            total += amp * noise(px, py);
            float nx = 1.62f * px - 1.05f * py + 9.3f;
            py = 1.05f * px + 1.62f * py + 5.7f;
            px = nx;
            amp *= 0.38f;
        }
        return total;
    }

    private static float smooth(float e0, float e1, float v) {
        float t = Math.max(0f, Math.min(1f, (v - e0) / (e1 - e0)));
        return t * t * (3 - 2 * t);
    }

    private static float clamp(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    /**
     * This frame's texture. t: the clouds' own time (drift); phase: the spiral's
     * spin; warp: how rough; stops: deep, mid, light, cloud.
     */
    Bitmap render(float t, float phase, float warp, int[] stops) {
        if (spiral) {
            vortex(phase, t, warp);
        } else {
            clouds(t, warp);
        }
        colour(stops);
        bitmap.setPixels(pixels, 0, grid, 0, 0, grid, grid);
        return bitmap;
    }

    private final float[] values = new float[72 * 72];

    private void clouds(float t, float warp) {
        float dx = 0.85f * t + seed;
        float dy = -0.55f * t + 0.7f * seed;
        float a = 0.25f * t + seed;
        int n = grid * grid;
        if (broad) {
            float lx = -0.38f + 0.14f * (float) Math.sin(0.4f * a);
            float ly = 0.78f;
            for (int i = 0; i < n; i++) {
                float k = 0.65f;
                float wx = fbm3(k * sx[i] + dx, k * sy[i] + dy) - 0.5f;
                float wy = fbm3(k * sx[i] + (-0.8f * dy + 5.2f), k * sy[i] + (0.6f * dx + 1.9f)) - 0.5f;
                float nn = fbm3(0.78f * sx[i] + warp * wx + 0.40f * dx, 0.78f * sy[i] + warp * wy - 0.30f * dy);
                float sun = clamp(0.48f + 0.52f * (x[i] * lx + y[i] * ly));
                values[i] = clamp(smooth(0.16f, 0.86f, clamp(0.72f * sun + 0.58f * nn - 0.14f)) + grain[i]);
            }
        } else {
            float lx = -0.42f * (float) Math.cos(0.35f * a) + 0.12f * (float) Math.sin(0.35f * a);
            float ly = 0.72f;
            for (int i = 0; i < n; i++) {
                float k = 1.15f;
                float wx = fbm4(k * sx[i] + dx, k * sy[i] + dy) - 0.5f;
                float wy = fbm4(k * sx[i] + (-0.8f * dy + 5.2f), k * sy[i] + (0.6f * dx + 1.9f)) - 0.5f;
                float nn = fbm4(1.45f * sx[i] + warp * wx + 0.45f * dx, 1.45f * sy[i] + warp * wy - 0.35f * dy);
                float sun = clamp(0.50f + 0.48f * (x[i] * lx + y[i] * ly));
                values[i] = clamp(smooth(0.12f, 0.88f, clamp(0.64f * sun + 0.72f * nn - 0.16f)) + grain[i]);
            }
        }
    }

    private void vortex(float phase, float drift, float warp) {
        float s = seed;
        // the eye wanders slowly, off centre and a little high
        float ex = 0.16f * (float) Math.cos(0.11f * drift + s) + 0.06f * (float) Math.sin(0.23f * drift + 2 * s);
        float ey = 0.10f + 0.08f * (float) Math.sin(0.13f * drift + 1.3f * s);
        float lx = -0.40f + 0.10f * (float) Math.sin(0.3f * drift + s);
        float ly = 0.75f;
        int n = grid * grid;
        for (int i = 0; i < n; i++) {
            float dx = sx[i] - ex;
            float dy = sy[i] - ey;
            float r = (float) Math.sqrt(dx * dx + dy * dy) + 1e-3f;
            float theta = (float) Math.atan2(dy, dx);
            float logr = (float) Math.log(r);
            float rough = fbm3(1.3f * sx[i] + 0.35f * drift + s, 1.3f * sy[i] - 0.25f * drift) - 0.5f;
            float a = -(twist * logr + phase) / arms * turn;
            float ca = (float) Math.cos(a);
            float sa = (float) Math.sin(a);
            float fine = fbm4(2.4f * (dx * ca - dy * sa) + s, 2.4f * (dx * sa + dy * ca) + 0.15f * drift) - 0.5f;
            float band = arms * theta * turn + twist * logr + phase;
            float armsV = 0.5f + 0.5f * (float) Math.cos(band + 2.1f * warp * rough);
            armsV = (float) Math.pow(armsV, 1.5);
            float rim = clamp(1.15f - r); // the arms soften toward the edge
            float eye = (float) Math.exp(-((r / 0.24f) * (r / 0.24f)));
            float sun = clamp(0.5f + 0.45f * (x[i] * lx + y[i] * ly));
            float v = 0.24f * sun + 0.58f * armsV * (0.45f + 0.55f * rim) + 0.50f * eye + 0.12f * rough + 0.30f * fine;
            values[i] = clamp(smooth(0.10f, 0.92f, clamp(v)) + grain[i]);
        }
    }

    private void colour(int[] stops) {
        float[][] c = new float[4][3];
        for (int k = 0; k < 4; k++) {
            c[k][0] = (stops[k] >> 16) & 0xFF;
            c[k][1] = (stops[k] >> 8) & 0xFF;
            c[k][2] = stops[k] & 0xFF;
        }
        int n = grid * grid;
        for (int i = 0; i < n; i++) {
            float v = values[i];
            float[] lo;
            float[] hi;
            float u;
            if (v < 0.34f) {
                lo = c[0];
                hi = c[1];
                u = v / 0.34f;
            } else if (v < 0.68f) {
                lo = c[1];
                hi = c[2];
                u = (v - 0.34f) / 0.34f;
            } else {
                lo = c[2];
                hi = c[3];
                u = (v - 0.68f) / 0.32f;
            }
            int r = (int) (lo[0] + (hi[0] - lo[0]) * u + 0.5f);
            int g = (int) (lo[1] + (hi[1] - lo[1]) * u + 0.5f);
            int b = (int) (lo[2] + (hi[2] - lo[2]) * u + 0.5f);
            pixels[i] = 0xFF000000 | (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
        }
    }
}
