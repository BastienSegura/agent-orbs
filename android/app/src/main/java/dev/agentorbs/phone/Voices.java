package dev.agentorbs.phone;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Answers' voices kept on the phone. When an orb has a new answer, the
 * background link fetches its voice ahead (without counting it as heard), so
 * a tap plays at once; playing it then tells the computer it was heard.
 */
final class Voices {
    private static final int KEEP = 40;

    private Voices() {
    }

    static File file(Context c, String orbId, String voice) {
        String safe = orbId.replaceAll("[^A-Za-z0-9-]", "");
        return new File(new File(c.getCacheDir(), "voices"), safe + "-" + voice + ".wav");
    }

    static File ready(Context c, Orb orb) {
        if (orb == null || orb.voice.isEmpty()) {
            return null;
        }
        File f = file(c, orb.id, orb.voice);
        return f.exists() ? f : null;
    }

    /** Fetches the orb's current voice ahead (the computer may still be making it). Blocking. */
    static boolean fetch(Context c, String orbId, String voice) throws InterruptedException {
        File target = file(c, orbId, voice);
        if (target.exists()) {
            return true;
        }
        for (int i = 0; i < 150; i++) { // up to five minutes: George can take a while
            Api.Reply reply;
            try {
                reply = Api.call(c, "GET", "/api/orbs/" + Api.enc(orbId) + "/audio?prefetch=1", null, null, 30_000);
            } catch (Exception e) {
                return false;
            }
            if (reply.status == 200) {
                try {
                    File dir = target.getParentFile();
                    dir.mkdirs();
                    File part = new File(dir, target.getName() + ".part");
                    try (FileOutputStream out = new FileOutputStream(part)) {
                        out.write(reply.body);
                    }
                    if (!part.renameTo(target)) {
                        return false;
                    }
                    tidy(dir);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }
            if (reply.status != 202) {
                return false;
            }
            Thread.sleep(2000);
        }
        return false;
    }

    /** The voice was played from the phone: the answer is heard (in the background). */
    static void heard(Context c, String orbId, String voice) {
        mark(c, orbId, voice, "heard");
    }

    /** Its chat was opened on the phone: the answer is read, which counts as heard. */
    static void read(Context c, String orbId, String voice) {
        mark(c, orbId, voice, "read");
    }

    private static void mark(Context c, String orbId, String voice, String how) {
        new Thread(() -> {
            try {
                byte[] body = new JSONObject().put("voice", voice).toString().getBytes(StandardCharsets.UTF_8);
                Api.call(c, "POST", "/api/orbs/" + Api.enc(orbId) + "/" + how, body, "application/json", 20_000);
            } catch (Exception ignored) {
                // the computer will show it as new a little longer
            }
        }, "orb-" + how).start();
    }

    private static void tidy(File dir) {
        File[] all = dir.listFiles((d, name) -> name.endsWith(".wav"));
        if (all == null || all.length <= KEEP) {
            return;
        }
        Arrays.sort(all, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
        for (int i = 0; i < all.length - KEEP; i++) {
            all[i].delete();
        }
    }
}
