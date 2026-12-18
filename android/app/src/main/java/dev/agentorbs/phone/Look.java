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

    /** An orb's colour for text: its light tone on dark screens, its deep tone on light ones. */
    static int orbText(Context c, int[] colors) {
        return light(c) ? colors[0] : colors[2];
    }
}
