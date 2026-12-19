package dev.agentorbs.phone;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.util.TypedValue;

/**
 * The app's appearance: a palette of colours (themes.xml, Palette.*) laid over
 * each screen's theme before it is drawn. Screens take every colour from it
 * (R.attr.o…), so a new appearance is one more palette and one more line
 * here. "Match the phone" follows the phone's dark mode.
 */
final class Look {
    static final String[] IDS = {"dark", "light", "system"};
    static final String[] NAMES = {"Dark", "Light", "Match the phone"};

    private Look() {
    }

    static String chosen(Context c) {
        return Api.prefs(c).getString("look", "dark");
    }

    static void choose(Context c, String id) {
        Api.prefs(c).edit().putString("look", id).apply();
    }

    /** The palette to use now. */
    static int palette(Context c) {
        String id = chosen(c);
        if ("system".equals(id)) {
            int night = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            id = night == Configuration.UI_MODE_NIGHT_YES ? "dark" : "light";
        }
        return "light".equals(id) ? R.style.Palette_Light : R.style.Palette_Dark;
    }

    /** Before setContentView: the chosen appearance over the screen's theme; what was applied. */
    static int apply(Activity a) {
        int palette = palette(a);
        a.getTheme().applyStyle(palette, true);
        return palette;
    }

    /** The appearance changed since the screen was drawn (in the settings, or the phone's dark mode): draw it again. */
    static void refresh(Activity a, int applied) {
        if (palette(a) != applied) {
            a.recreate();
        }
    }

    static int color(Context c, int attr) {
        TypedValue v = new TypedValue();
        c.getTheme().resolveAttribute(attr, v, true);
        return v.data;
    }

    static boolean light(Context c) {
        TypedValue v = new TypedValue();
        return c.getTheme().resolveAttribute(R.attr.oLight, v, true) && v.data != 0;
    }

    /**
     * The app's one accent (links, play buttons, waves, the spinner, what's new): the same for
     * every orb, so a chat looks the same whichever orb it is with; the orb itself carries its colour.
     */
    static int accent(Context c) {
        return color(c, R.attr.oAccent);
    }

    /**
     * An answer's wave: its orb's colour, darkened on light screens, lightened on dark ones until
     * it reads well (the deep tone of an executive palette is near black).
     */
    static int waveColor(Context c, int[] colors) {
        boolean light = light(c);
        int ink = light ? mix(colors[0], 0xFF000000, 0.35f) : colors[1];
        for (int i = 0; i < 6 && (light ? lum(ink) > 0.12 : lum(ink) < 0.25); i++) {
            ink = mix(ink, light ? 0xFF000000 : 0xFFFFFFFF, 0.18f);
        }
        return ink;
    }

    private static double lum(int color) {
        double r = ((color >> 16) & 0xFF) / 255.0, g = ((color >> 8) & 0xFF) / 255.0, b = (color & 0xFF) / 255.0;
        r = r <= 0.03928 ? r / 12.92 : Math.pow((r + 0.055) / 1.055, 2.4);
        g = g <= 0.03928 ? g / 12.92 : Math.pow((g + 0.055) / 1.055, 2.4);
        b = b <= 0.03928 ? b / 12.92 : Math.pow((b + 0.055) / 1.055, 2.4);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    /** A wave's bars not heard yet. */
    static int restBars(Context c) {
        return (color(c, R.attr.oText) & 0x00FFFFFF) | 0x4D000000;
    }

    /** Between two colours, t from 0 (a) to 1 (b). */
    static int mix(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
        int g = Math.round(((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
        int bl = Math.round((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }
}
