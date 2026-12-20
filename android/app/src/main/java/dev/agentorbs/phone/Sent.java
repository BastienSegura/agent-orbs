package dev.agentorbs.phone;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * What this phone sent to each orb (voice messages, text, photos), kept so a
 * chat shows them as sent, wherever they were sent from: the chat, the list,
 * the floating orb or the recording notification. Each message is
 * {at (epoch ms), kind voice|text|photo, text (the words), result, file, ms, peaks}.
 */
final class Sent {
    private static final int KEEP = 200; // more than the laptop's 40 exchanges hold

    private Sent() {
    }

    private static String key(String id) {
        return "sent-" + id;
    }

    static synchronized JSONArray json(Context c, String id) {
        try {
            return new JSONArray(Api.prefs(c).getString(key(id), "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** Oldest first. */
    static List<JSONObject> list(Context c, String id) {
        JSONArray all = json(c, id);
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject m = all.optJSONObject(i);
            if (m != null) {
                out.add(m);
            }
        }
        out.sort((a, b) -> Long.compare(a.optLong("at"), b.optLong("at")));
        return out;
    }

    static synchronized void remember(Context c, String id, JSONObject message) {
        JSONArray all = json(c, id);
        all.put(message);
        JSONArray kept = new JSONArray();
        for (int i = Math.max(0, all.length() - KEEP); i < all.length(); i++) {
            kept.put(all.opt(i));
        }
        Api.prefs(c).edit().putString(key(id), kept.toString()).apply();
    }

    /** words: the words the computer understood (null: unchanged); result: what became of it. */
    static synchronized void update(Context c, String id, long at, String words, String result) {
        JSONArray all = json(c, id);
        for (int i = 0; i < all.length(); i++) {
            JSONObject m = all.optJSONObject(i);
            if (m != null && m.optLong("at") == at) {
                try {
                    if (words != null) {
                        m.put("text", words);
                        m.put("wordsAt", System.currentTimeMillis());
                    }
                    m.put("result", result);
                    m.put("doneAt", System.currentTimeMillis()); // the laptop's answer: newer than what it said before
                } catch (Exception ignored) {
                    // left as it was
                }
            }
        }
        Api.prefs(c).edit().putString(key(id), all.toString()).apply();
    }

    /** One more thing about a message: its note's id on the laptop, its preview, its length. */
    static synchronized void put(Context c, String id, long at, String key, Object value) {
        JSONArray all = json(c, id);
        for (int i = 0; i < all.length(); i++) {
            JSONObject m = all.optJSONObject(i);
            if (m != null && m.optLong("at") == at) {
                try {
                    m.put(key, value);
                } catch (Exception ignored) {
                    // left as it was
                }
            }
        }
        Api.prefs(c).edit().putString(key(id), all.toString()).apply();
    }

    /** What a send's message ("Sent", "Queued…", a problem) is kept as. */
    static String result(String message) {
        if ("Sent".equals(message)) {
            return "sent";
        }
        if (message.startsWith("Queued")) {
            return "note";
        }
        if (Api.WAKING.equals(message)) {
            return "waking";
        }
        return message;
    }

    /** It reached the laptop (or is still on its way). */
    static boolean delivered(JSONObject m) {
        String r = m.optString("result");
        return r.isEmpty() || "sent".equals(r) || "note".equals(r) || "attached".equals(r) || "waking".equals(r);
    }
}
