package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.Color;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A file an orb sent to the phone (its session's orb_send): an image, audio,
 * video, a PDF, text or any other file. The computer serves it; the phone
 * streams audio and video, and keeps what it downloaded in a cache of its own.
 */
final class Artifact {
    private static final long CACHE_BYTES = 400L * 1024 * 1024;

    String id = "";
    String orb = ""; // the session it came from
    String title = ""; // its orb's name
    String name = "";
    String caption = "";
    String kind = "file"; // image, audio, video, pdf, text, file
    String mime = "application/octet-stream";
    long size;
    long at; // epoch ms
    final int[] colors = {0xFF0D7DFF, 0xFF47B8FF, 0xFFBDEDFF, 0xFFFAFCFA};

    static Artifact from(JSONObject o) {
        Artifact a = new Artifact();
        if (o == null) {
            return a;
        }
        a.id = o.optString("id");
        a.orb = o.optString("sid");
        a.title = o.optString("title");
        a.name = o.optString("name");
        a.caption = o.optString("caption");
        a.kind = o.optString("kind", "file");
        a.mime = o.optString("mime", "application/octet-stream");
        a.size = o.optLong("size");
        a.at = o.optLong("at");
        JSONArray colors = o.optJSONArray("colors");
        if (colors != null) {
            for (int k = 0; k < Math.min(4, colors.length()); k++) {
                try {
                    a.colors[k] = Color.parseColor(colors.getString(k));
                } catch (Exception ignored) {
                    // keep the default
                }
            }
        }
        return a;
    }

    static List<Artifact> list(Context c, String orbId) throws Exception {
        String path = "/api/artifacts" + (orbId == null || orbId.isEmpty() ? "" : "?orb=" + Api.enc(orbId));
        Api.Reply reply = Api.call(c, "GET", path, null, null, 20_000);
        if (reply.status != 200) {
            throw new IOException("HTTP " + reply.status);
        }
        Offline.save(c, Offline.artifacts(orbId), reply.body); // shown while the laptop is away
        return parse(reply.json());
    }

    /** The files the laptop last listed (one orb's, or all), or an empty list. */
    static List<Artifact> saved(Context c, String orbId) {
        org.json.JSONObject json = Offline.load(c, Offline.artifacts(orbId));
        return json == null ? new ArrayList<>() : parse(json);
    }

    private static List<Artifact> parse(org.json.JSONObject reply) {
        JSONArray items = reply.optJSONArray("artifacts");
        List<Artifact> out = new ArrayList<>();
        for (int i = 0; items != null && i < items.length(); i++) {
            out.add(from(items.optJSONObject(i)));
        }
        return out;
    }

    String fileUrl(Context c) {
        return Api.base(c) + "/api/artifacts/" + Api.enc(id) + "/file";
    }

    String icon() {
        switch (kind) {
            case "image":
                return "🖼";
            case "audio":
                return "🎵";
            case "video":
                return "🎬";
            case "pdf":
                return "📄";
            case "text":
                return "📝";
            default:
                return "📦";
        }
    }

    String what() {
        switch (kind) {
            case "image":
                return "an image";
            case "audio":
                return "a recording";
            case "video":
                return "a video";
            case "pdf":
                return "a PDF";
            case "text":
                return "a document";
            default:
                return "a file";
        }
    }

    static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return Math.round(bytes / 1024.0) + " KB";
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    // the phone's copies ---------------------------------------------------------------------
    static File dir(Context c) {
        File dir = new File(c.getCacheDir(), "artifacts");
        dir.mkdirs();
        return dir;
    }

    File local(Context c) {
        String safe = name.replaceAll("[^A-Za-z0-9 ._()-]", "_");
        return new File(dir(c), id + "-" + (safe.isEmpty() ? "file" : safe));
    }

    interface Progress {
        void at(long done, long total);
    }

    private static final java.util.Map<String, Object> LOCKS = new java.util.HashMap<>();

    /** The file on the phone, downloaded once (blocking); two screens asking wait for the same download. */
    File download(Context c, Progress progress) throws IOException {
        Object lock;
        synchronized (LOCKS) {
            lock = LOCKS.computeIfAbsent(id, k -> new Object());
        }
        synchronized (lock) {
            return fetchOnce(c, progress);
        }
    }

    private File fetchOnce(Context c, Progress progress) throws IOException {
        File target = local(c);
        if (target.isFile() && target.length() == size) {
            target.setLastModified(System.currentTimeMillis()); // opened: kept longest
            return target;
        }
        File part = new File(target.getPath() + ".part");
        HttpURLConnection http = (HttpURLConnection) new URL(fileUrl(c)).openConnection();
        try {
            http.setConnectTimeout(10_000);
            http.setReadTimeout(60_000);
            http.setRequestProperty("X-Orbs", "1");
            if (http.getResponseCode() != 200) {
                throw new IOException("HTTP " + http.getResponseCode());
            }
            long total = http.getContentLengthLong() > 0 ? http.getContentLengthLong() : size;
            try (InputStream in = http.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                long done = 0;
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    done += n;
                    if (progress != null) {
                        progress.at(done, total);
                    }
                }
            }
        } catch (IOException e) {
            part.delete(); // a cut-off download never stays
            throw e;
        } finally {
            http.disconnect();
        }
        if (size > 0 && part.length() != size) {
            part.delete();
            throw new IOException("cut off");
        }
        if (!part.renameTo(target)) {
            part.delete();
            throw new IOException("could not keep it");
        }
        tidy(c);
        return target;
    }

    private static final android.util.LruCache<String, android.graphics.Bitmap> THUMBS = new android.util.LruCache<>(60);

    /** An image's small preview (the computer makes it), kept on the phone; blocking. */
    android.graphics.Bitmap thumb(Context c) {
        if (!"image".equals(kind)) {
            return null;
        }
        android.graphics.Bitmap hit = THUMBS.get(id);
        if (hit != null) {
            return hit;
        }
        File file = new File(new File(dir(c), "thumbs"), id + ".jpg");
        try {
            if (!file.isFile()) {
                Api.Reply reply = Api.call(c, "GET", "/api/artifacts/" + Api.enc(id) + "/thumb", null, null, 20_000);
                if (reply.status != 200) {
                    return null;
                }
                file.getParentFile().mkdirs();
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(reply.body);
                }
            }
            android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeFile(file.getPath());
            if (bitmap != null) {
                THUMBS.put(id, bitmap);
            }
            return bitmap;
        } catch (Exception e) {
            return null;
        }
    }

    /** The headers a player sends for it: the computer answers only the Orbs app. */
    static Map<String, String> headers() {
        Map<String, String> h = new HashMap<>();
        h.put("X-Orbs", "1");
        return h;
    }

    /** The phone's copies stay under CACHE_BYTES: the oldest go first. */
    private static void tidy(Context c) {
        File[] all = dir(c).listFiles();
        if (all == null) {
            return;
        }
        Arrays.sort(all, Comparator.comparingLong(File::lastModified));
        long total = 0;
        for (File f : all) {
            total += f.length();
        }
        for (File f : all) {
            if (total <= CACHE_BYTES) {
                break;
            }
            total -= f.length();
            f.delete();
        }
    }
}
