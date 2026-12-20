package dev.agentorbs.phone;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * What the laptop last said, kept on the phone: the orb list, each chat's latest exchanges and the
 * files each orb sent. With the laptop away (off, asleep, Tailscale down), the app shows these
 * instead of nothing, so every conversation still reads; the voices kept by {@link Voices} play.
 */
final class Offline {
    private Offline() {
    }

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "offline");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private static File file(Context c, String name) {
        return new File(dir(c), name.replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
    }

    /** Kept whole or not at all: written aside, then put in place. */
    static void save(Context c, String name, byte[] json) {
        File target = file(c, name);
        File part = new File(target.getPath() + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(json);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        part.renameTo(target);
    }

    /** What was kept under that name, or null. */
    static JSONObject load(Context c, String name) {
        File f = file(c, name);
        if (!f.exists()) {
            return null;
        }
        try {
            return new JSONObject(new String(Api.readAll(new java.io.FileInputStream(f)), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /** When it was kept (epoch ms), 0 if never. */
    static long when(Context c, String name) {
        File f = file(c, name);
        return f.exists() ? f.lastModified() : 0;
    }

    static String orbs() {
        return "orbs";
    }

    static String history(String id) {
        return "history-" + id;
    }

    static String artifacts(String orbId) {
        return "artifacts-" + (orbId == null || orbId.isEmpty() ? "all" : orbId);
    }

    /** "since 07:47" (today) or "since 19 Dec, 20:59": how old what is shown is. */
    static String since(long at) {
        if (at <= 0) {
            return "";
        }
        java.util.Calendar then = java.util.Calendar.getInstance();
        then.setTimeInMillis(at);
        java.util.Calendar now = java.util.Calendar.getInstance();
        boolean today = then.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR)
                && then.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR);
        String pattern = today ? "HH:mm" : "d MMM, HH:mm";
        return new java.text.SimpleDateFormat(pattern, java.util.Locale.ENGLISH).format(new java.util.Date(at));
    }
}
