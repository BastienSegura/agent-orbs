package dev.agentorbs.phone;

import android.graphics.Color;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One orb as the computer describes it (GET /api/orbs). */
final class Orb {
    String id = "";
    String title = "";
    String state = "idle"; // new, working, waiting, idle
    String summary = "";
    String lastPrompt = "";
    JSONObject promptVoice; // the turn's prompt, dictated on the laptop: its voice (promptVoice, promptMs, promptPeaks)
    String theme = "clouds"; // or spiral: the texture inside, as on the laptop
    long promptAt; // when the prompt of the turn under way came (epoch ms), 0 if unknown
    int staged;
    long active; // epoch seconds: when it last did something
    String voice = ""; // its current answer's voice, as the phone keeps it
    boolean notes; // it works: what is sent waits as a note
    String name = ""; // the name I gave it ("" : its session's title)
    String palette = ""; // its colour's name on the laptop
    String folder = ""; // its project folder
    String agent = ""; // claude-code, codex, ...
    long since; // epoch seconds: when its session started
    Artifact artifact; // the newest file it sent to the phone, or null
    String step = ""; // while it works: the step of its task list under way ("": none)
    int stepNumber, steps; // that step's number, of how many
    String action = ""; // while it works: the last thing it did, in words
    String[] planText = new String[0]; // while it works: its whole task list
    String[] planState = new String[0]; // each step: "done", "now" or "todo"
    boolean asleep; // its thread is closed on the laptop: its chat reads as any other, a message wakes it
    boolean preparing; // its answer is in but its voice is still being made: shown as still at work
    final int[] colors = {0xFF0D7DFF, 0xFF47B8FF, 0xFFBDEDFF, 0xFFFAFCFA}; // deep, mid, light, cloud

    /** Each orb's state as last read, wherever: what you send it now can tell it will wait. */
    private static final java.util.Map<String, String> seen = new java.util.concurrent.ConcurrentHashMap<>();

    /** It works on a turn: what you send it now waits for your next prompt, as a note. */
    static boolean working(String id) {
        return id != null && "working".equals(seen.get(id));
    }

    static List<Orb> parse(JSONArray array) throws JSONException {
        List<Orb> orbs = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject o = array.getJSONObject(i);
            Orb orb = new Orb();
            orb.id = o.optString("id");
            orb.title = o.optString("title");
            orb.state = o.optString("state", "idle");
            orb.summary = o.optString("summary");
            orb.lastPrompt = o.optString("lastPrompt");
            orb.promptVoice = o.optString("promptVoice").isEmpty() ? null : o;
            orb.theme = o.optString("theme", "clouds");
            orb.promptAt = o.optLong("promptAt"); // epoch ms, 0 if unknown
            orb.staged = o.optInt("staged");
            orb.notes = o.optBoolean("notes");
            orb.active = o.optLong("active");
            orb.voice = o.optString("voice");
            // its answer is in, its voice not yet: shown as still at work until it can be heard, so its
            // voice message plays at once when it shows (not for long: an answer from two minutes ago shows)
            if ("new".equals(orb.state) && !o.optBoolean("voiceReady", true)
                    && System.currentTimeMillis() / 1000 - orb.active < 120) {
                orb.state = "working";
                orb.preparing = true;
            }
            orb.name = o.optString("name");
            orb.palette = o.optString("palette");
            orb.folder = o.optString("folder");
            orb.agent = o.optString("agent");
            orb.since = o.optLong("since");
            JSONObject doing = o.optJSONObject("doing");
            if (orb.preparing) {
                orb.action = "Preparing the voice…";
            } else if (doing != null) {
                orb.step = doing.optString("step");
                orb.stepNumber = doing.optInt("number");
                orb.steps = doing.optInt("steps");
                orb.action = doing.optString("action");
                JSONArray plan = doing.optJSONArray("plan");
                if (plan != null) {
                    orb.planText = new String[plan.length()];
                    orb.planState = new String[plan.length()];
                    for (int k = 0; k < plan.length(); k++) {
                        JSONObject p = plan.optJSONObject(k);
                        orb.planText[k] = p == null ? "" : p.optString("text");
                        orb.planState[k] = p == null ? "todo" : p.optString("state", "todo");
                    }
                }
            }
            JSONObject sent = o.optJSONObject("artifact");
            if (sent != null) {
                orb.artifact = Artifact.from(sent);
            }
            JSONArray colors = o.optJSONArray("colors");
            if (colors != null) {
                for (int k = 0; k < Math.min(4, colors.length()); k++) {
                    try {
                        orb.colors[k] = Color.parseColor(colors.getString(k));
                    } catch (IllegalArgumentException ignored) {
                        // keep the default
                    }
                }
            }
            if (orb.artifact != null) {
                System.arraycopy(orb.colors, 0, orb.artifact.colors, 0, 4);
                orb.artifact.title = orb.title;
            }
            orbs.add(orb);
            seen.put(orb.id, orb.preparing ? "new" : orb.state); // what the laptop will do with a message
        }
        return orbs;
    }

    /**
     * Every orb the laptop knows, awake or asleep (thread closed): all chats alike. A sleeping one
     * is "idle", or "waking" while its thread reopens.
     */
    static List<Orb> parseAll(JSONObject reply) throws JSONException {
        List<Orb> all = parse(reply.getJSONArray("orbs"));
        JSONArray sleeping = reply.optJSONArray("asleep");
        if (sleeping != null) {
            List<Orb> asleep = parse(sleeping);
            for (int i = 0; i < asleep.size(); i++) {
                Orb o = asleep.get(i);
                o.asleep = true;
                o.state = sleeping.getJSONObject(i).optBoolean("waking") ? "waking" : "idle";
                seen.put(o.id, o.state);
                all.add(o);
            }
        }
        return all;
    }

    static Orb find(List<Orb> orbs, String id) {
        for (Orb orb : orbs) {
            if (orb.id.equals(id)) {
                return orb;
            }
        }
        return null;
    }

    /** As the phone saved it, with the laptop away: nothing is known to be under way. */
    void saved() {
        if ("working".equals(state) || "waking".equals(state)) {
            state = "idle";
        }
        step = "";
        action = "";
        planText = new String[0];
        planState = new String[0];
    }

    boolean hasNews() {
        return "new".equals(state) || "waiting".equals(state);
    }

    String stateLine() {
        return stateLine(true);
    }

    /** While it works: the step under way ("Test it · 3 of 4"), else what it last did; "" if unknown. */
    String doingLine() {
        if (!"working".equals(state)) {
            return "";
        }
        if (!step.isEmpty()) {
            return steps > 1 ? step + " · " + stepNumber + " of " + steps : step;
        }
        return action;
    }

    /** Without "New answer" in the list, where the unread dot says it. */
    String stateLine(boolean withNew) {
        String label;
        switch (state) {
            case "new":
                label = withNew ? "New answer" : "";
                break;
            case "working":
                label = "Working…";
                break;
            case "waiting":
                label = "Waiting for you";
                break;
            case "waking":
                label = "Waking on the laptop…";
                break;
            default:
                label = "";
        }
        return label;
    }
}
