package dev.agentorbs.phone;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * A voice or typed message that didn't reach the laptop, sent again on a tap of its "Not sent": the same
 * message, kept on the phone, as it was meant (a note for the next prompt if it was queued, else a prompt).
 */
final class Resend {
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private Resend() {
    }

    /** It can go again: a voice message whose recording is still on the phone, or typed words. */
    static boolean can(JSONObject m) {
        if (Sent.delivered(m)) {
            return false;
        }
        String kind = m.optString("kind");
        if ("voice".equals(kind)) {
            File clip = new File(m.optString("file"));
            return clip.isFile() && clip.length() > 44;
        }
        return "text".equals(kind) && !m.optString("text").trim().isEmpty();
    }

    /** Sends it again; after runs on the main thread once it shows "Sending…", and again when it is done. */
    static void send(Context context, String orbId, JSONObject m, Runnable after) {
        Context c = context.getApplicationContext();
        long at = m.optLong("at");
        boolean note = m.optBoolean("queued");
        Sent.update(c, orbId, at, null, ""); // "Sending…" again
        UI.post(after);
        Tasks.run(Tasks.SENDS, () -> {
            String words = null;
            String result;
            try {
                JSONObject reply;
                if ("voice".equals(m.optString("kind"))) {
                    byte[] wav = java.nio.file.Files.readAllBytes(new File(m.optString("file")).toPath());
                    byte[] pcm = java.util.Arrays.copyOfRange(wav, 44, wav.length); // its kept WAV, without its header
                    reply = Api.postSure(c, "/api/orbs/" + Api.enc(orbId) + "/say?end=resend" + (note ? "&note=1" : ""),
                            pcm, "application/octet-stream", 180_000 + pcm.length / 32);
                    words = reply.optString("text");
                    result = Sent.result(Api.describe(reply));
                } else {
                    byte[] body = new JSONObject().put("text", m.optString("text")).put("note", note).toString()
                            .getBytes(StandardCharsets.UTF_8);
                    reply = Api.postSure(c, "/api/orbs/" + Api.enc(orbId) + "/text", body, "application/json", 30_000);
                    String r = reply.optString("result");
                    result = "sent".equals(r) || "note".equals(r) || "waking".equals(r) ? r : Api.describe(reply);
                }
                if (!reply.optString("noteId").isEmpty()) {
                    Sent.put(c, orbId, at, "noteId", reply.optString("noteId")); // its card's ✕ removes it
                }
            } catch (Exception e) {
                result = "Not sent: laptop unreachable";
            }
            Sent.update(c, orbId, at, words, result);
            UI.post(after);
        });
    }
}
