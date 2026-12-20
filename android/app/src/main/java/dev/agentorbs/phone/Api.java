package dev.agentorbs.phone;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * The orb app on the computer (docs/phone.md), reached at its Tailscale
 * address. Tailscale tells the computer who is asking, so no token is needed;
 * every call carries the X-Orbs header the computer expects.
 */
final class Api {
    static final String PREFS = "orbs";

    private Api() {
    }

    /**
     * The laptop's clock minus the phone's (ms), from the last orb list: what the phone sent is
     * placed among the laptop's answers on the laptop's clock (two clocks a few seconds apart put
     * a voice message after the answer it got).
     */
    static volatile long skew;

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The computer's address, like https://laptop.tail1234.ts.net, or "". */
    static String base(Context c) {
        return prefs(c).getString("base", "");
    }

    static void setBase(Context c, String address) {
        String base = address.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (!base.isEmpty() && !base.contains("://")) {
            base = "https://" + base;
        }
        if (base.replaceFirst("^[a-z]+://", "").isEmpty()) {
            base = ""; // no host: not set
        }
        prefs(c).edit().putString("base", base).apply();
    }

    static String enc(String text) {
        try {
            return URLEncoder.encode(text, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    static final class Reply {
        final int status;
        final byte[] body;

        Reply(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }

        JSONObject json() throws Exception {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        }
    }

    static Reply call(Context c, String method, String path, byte[] body, String type, int readTimeoutMs)
            throws IOException {
        String base = base(c);
        if (base.isEmpty()) {
            throw new IOException("no address");
        }
        HttpURLConnection http = (HttpURLConnection) new URL(base + path).openConnection();
        try {
            http.setRequestMethod(method);
            http.setConnectTimeout(10_000);
            http.setReadTimeout(readTimeoutMs);
            http.setRequestProperty("X-Orbs", "1");
            if (body != null) {
                http.setDoOutput(true);
                http.setRequestProperty("Content-Type", type);
                http.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = http.getOutputStream()) {
                    out.write(body);
                }
            }
            int status = http.getResponseCode();
            InputStream in = status >= 400 ? http.getErrorStream() : http.getInputStream();
            return new Reply(status, in == null ? new byte[0] : readAll(in));
        } finally {
            http.disconnect();
        }
    }

    private static final int SURE_TRIES = 6; // about half a minute: an orb app restart takes a few seconds

    /**
     * A message, sent again while the laptop can't take it yet (its orb app restarting, the link coming
     * back): a refused connection or a gateway error means nothing arrived, so trying again can't send it
     * twice. A reply that is late is never sent again (it may have arrived).
     */
    static JSONObject postSure(Context c, String path, byte[] body, String type, int readTimeoutMs) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < SURE_TRIES; attempt++) {
            if (attempt > 0) {
                Thread.sleep(Math.min(6000L, 3000L * attempt));
            }
            try {
                Reply reply = call(c, "POST", path, body, type, readTimeoutMs);
                if (notThere(reply.status)) {
                    last = new IOException("HTTP " + reply.status);
                    continue;
                }
                try {
                    return reply.json();
                } catch (Exception e) {
                    return new JSONObject().put("result", "failed");
                }
            } catch (IOException e) {
                if (!neverArrived(e)) {
                    throw e;
                }
                last = e;
            }
        }
        throw last;
    }

    /** As postSure, a file. */
    static JSONObject uploadSure(Context c, String path, java.io.File file, String type, int readTimeoutMs) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < SURE_TRIES; attempt++) {
            if (attempt > 0) {
                Thread.sleep(Math.min(6000L, 3000L * attempt));
            }
            try {
                Reply reply = uploadOnce(c, path, file, type, readTimeoutMs);
                if (notThere(reply.status)) {
                    last = new IOException("HTTP " + reply.status);
                    continue;
                }
                try {
                    return reply.json();
                } catch (Exception e) {
                    return new JSONObject().put("result", "failed");
                }
            } catch (IOException e) {
                if (!neverArrived(e)) {
                    throw e;
                }
                last = e;
            }
        }
        throw last;
    }

    /** The gateway answered for the laptop: its orb app isn't there right now. */
    private static boolean notThere(int status) {
        return status == 502 || status == 503 || status == 504;
    }

    /** Failed before anything reached the laptop. */
    private static boolean neverArrived(IOException e) {
        String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return e instanceof java.net.ConnectException || e instanceof java.net.UnknownHostException
                || e instanceof java.net.NoRouteToHostException
                || (e instanceof java.net.SocketTimeoutException && m.contains("connect"));
    }

    /** A file sent as it is read, never whole in memory (videos: up to 200 MB). */
    static JSONObject upload(Context c, String path, java.io.File file, String type, int readTimeoutMs) throws Exception {
        return uploadOnce(c, path, file, type, readTimeoutMs).json();
    }

    private static Reply uploadOnce(Context c, String path, java.io.File file, String type, int readTimeoutMs) throws IOException {
        String base = base(c);
        if (base.isEmpty()) {
            throw new IOException("no address");
        }
        HttpURLConnection http = (HttpURLConnection) new URL(base + path).openConnection();
        try {
            http.setRequestMethod("POST");
            http.setConnectTimeout(10_000);
            http.setReadTimeout(readTimeoutMs);
            http.setRequestProperty("X-Orbs", "1");
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type", type);
            http.setFixedLengthStreamingMode(file.length());
            try (OutputStream out = http.getOutputStream(); InputStream in = new java.io.FileInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                }
            }
            int status = http.getResponseCode();
            InputStream in = status >= 400 ? http.getErrorStream() : http.getInputStream();
            return new Reply(status, in == null ? new byte[0] : readAll(in));
        } finally {
            http.disconnect();
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        try (InputStream input = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = input.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** The orb list; with a signature, only once it changed (or after about 25 s). */
    static JSONObject orbs(Context c, String waitFor) throws Exception {
        String path = "/api/orbs" + (waitFor == null || waitFor.isEmpty() ? "" : "?wait=" + enc(waitFor));
        Reply reply = call(c, "GET", path, null, null, 45_000);
        if (reply.status != 200) {
            throw new IOException("HTTP " + reply.status);
        }
        JSONObject json = reply.json();
        long now = json.optLong("now");
        if (now > 0) {
            long s = now - System.currentTimeMillis();
            if (Math.abs(s - skew) > 1500) { // steady: a few ms of network either way change nothing
                skew = s;
            }
        }
        Offline.save(c, Offline.orbs(), reply.body); // read while the laptop is away
        return json;
    }

    /** The orb list the laptop last gave, or null: what the app shows while it can't be reached. */
    static JSONObject savedOrbs(Context c) {
        return Offline.load(c, Offline.orbs());
    }

    /** The orb's recent exchanges, oldest first. */
    /** The orb's latest exchanges (at most limit), with "total" and "before" (when the one before them was). */
    static JSONObject historyPage(Context c, String id, int limit) throws Exception {
        Reply reply = call(c, "GET", "/api/orbs/" + enc(id) + "/history?limit=" + limit, null, null, 20_000);
        if (reply.status != 200) {
            throw new IOException("HTTP " + reply.status);
        }
        JSONObject json = reply.json();
        Offline.save(c, Offline.history(id), reply.body); // the chat reads while the laptop is away
        return json;
    }

    static org.json.JSONArray history(Context c, String id) throws Exception {
        Reply reply = call(c, "GET", "/api/orbs/" + enc(id) + "/history", null, null, 20_000);
        if (reply.status != 200) {
            throw new IOException("HTTP " + reply.status);
        }
        return reply.json().getJSONArray("items");
    }

    static boolean autospeak(Context c, String id) {
        return prefs(c).getBoolean("autospeak-" + id, false);
    }

    static final String WAKING = "Waking on the laptop…";

    /** Hidden from the list on this phone (archived), with the answer it had then; a newer one brings it back. */
    static boolean archived(Context c, String id) {
        return prefs(c).contains("archived-" + id);
    }

    static void archive(Context c, String id, String voice, boolean on) {
        if (on) {
            prefs(c).edit().putString("archived-" + id, voice == null ? "" : voice).putBoolean("float-" + id, false).apply();
        } else {
            prefs(c).edit().remove("archived-" + id).apply();
        }
    }

    static String archivedVoice(Context c, String id) {
        return prefs(c).getString("archived-" + id, "");
    }

    /** No notification for this orb's answers (its profile's switch). */
    static boolean muted(Context c, String id) {
        return prefs(c).getBoolean("mute-" + id, false);
    }

    static JSONObject post(Context c, String path, byte[] body, String type, int readTimeoutMs) throws Exception {
        Reply reply = call(c, "POST", path, body, type, readTimeoutMs);
        try {
            return reply.json();
        } catch (Exception e) {
            return new JSONObject().put("result", "failed");
        }
    }

    /** What the computer said about a message, in words. */
    static String describe(JSONObject reply) {
        switch (reply.optString("result")) {
            case "sent":
                return "Sent";
            case "note":
                return "Queued for your next prompt";
            case "empty":
                return "Nothing heard";
            case "gone":
                return "That orb is gone";
            case "unsupported":
                return "This session can't take messages";
            case "attached":
                return "Queued for your next prompt";
            case "waking":
                return WAKING;
            case "cannot wake":
                return "Its thread is closed on the laptop, and it can't be reopened from here";
            default:
                return "Not sent";
        }
    }
}
