package dev.agentorbs.phone;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hearing an orb and talking to it, as on the computer: one answer plays at a
 * time; the microphone records 16 kHz mono for the computer's speech model,
 * and sending hands the words to the orb's session (or keeps them as a note).
 */
final class Audio {
    interface Listener {
        /** what: "preparing", "playing", "stopped", or a problem in words. */
        void onPlay(String id, String what);

        void onRecord(String id, boolean on);

        /** After a send: what happened, and the words the computer read. */
        void onSent(String id, String message, String words);
    }

    static final int RATE = 16_000;
    static final int ASK_MIC = 2;

    private final Context context;
    private final Activity activity; // null in the background service (the floating orbs)
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2);

    // One player for the whole app: every screen, the floating orbs and auto speak play through it,
    // so one thing plays at a time, it goes on while you move around the app (the bar at the top
    // of each screen shows it), and talking pauses it.
    private static MediaPlayer player;
    private static volatile String playingId; // what plays, or is paused: "orb", "orb#entry", "clip:/path"
    private static boolean paused;
    private static String seekKey; // something to start where its wave was touched
    private static float seekTo;
    private static String fetchingId;
    private static Audio owner; // the screen that started it: it hears what becomes of it
    private static String nowOrb = "", nowTitle = "";
    private static volatile int[] playLevels; // what plays, read from its file: its live wave
    private static volatile String levelsOf; // what they are of
    private static final ExecutorService LEVELS_READER = Executors.newSingleThreadExecutor();
    private static int[] nowColors;
    private static final java.util.ArrayDeque<String> next = new java.util.ArrayDeque<>(); // answers to play after
    private static final java.util.List<Runnable> watchers = new java.util.ArrayList<>();
    private static final ExecutorService FETCH = Executors.newCachedThreadPool(); // a new tap needn't wait for the last
    // a voice message on its way outlives the screen that recorded it (it may close, or the 10-minute limit send it)
    private static final ExecutorService SENDS = Tasks.SENDS;
    private static Context app; // for audio focus and the headphones receiver, held while something plays
    private static android.media.AudioFocusRequest focus;
    private static android.content.BroadcastReceiver noisy;
    static final int KEEP_PLAYED = 400;

    // One recording for the whole app, whichever screen started it: it goes on while you move
    // around the app (or leave it), and any screen can show it, send it or drop it.
    static final long MAX_RECORDING_MS = 10 * 60_000; // then it is sent, should it be forgotten
    private static AudioRecord recorder;
    private static Thread thread;
    private static volatile boolean recording;
    private static volatile int level;
    // the message's levels, one every 50 ms (ten minutes at most): its live wave shows the last seconds
    private static final int[] LEVELS = new int[(int) (MAX_RECORDING_MS / 50) + 40];
    private static int levelCount;
    private static ByteArrayOutputStream pcm;
    private static long started;
    private static String recordingId;
    private static String sendingId; // the last message on its way
    private static int sendsOnTheWay; // you can record the next one meanwhile
    private String wantMic; // an orb waiting for the microphone permission
    // the last voice message, kept on the phone to hear it again in the chat
    File lastClip;
    long lastClipMs;
    int[] lastPeaks = new int[0];

    Audio(Activity activity, Listener listener) {
        this(activity, activity, listener);
    }

    Audio(Context context, Activity activity, Listener listener) {
        this.context = context;
        this.activity = activity;
        this.listener = listener;
    }

    /** What you hear now (null while paused). */
    String playing() {
        return paused ? null : playingId;
    }

    /** What plays or is paused. */
    String current() {
        return playingId;
    }

    static String now() {
        return playingId;
    }

    static boolean nowPaused() {
        return paused;
    }

    /** The orb of what plays ("" for none), its title and colours: the bar at the top shows them. */
    static String nowOrb() {
        return nowOrb;
    }

    static String nowTitle() {
        return nowTitle;
    }

    static int[] nowColors() {
        return nowColors;
    }

    boolean paused() {
        return paused;
    }

    /** Screens and the bar follow the player: called on the main thread at each change. */
    static void watch(Runnable r) {
        watchers.add(r);
    }

    static void unwatch(Runnable r) {
        watchers.remove(r);
    }

    private static void tell(String key, String what) {
        Audio o = owner;
        if (o != null && key != null) {
            o.listener.onPlay(key, what);
        }
        for (Runnable r : new java.util.ArrayList<>(watchers)) {
            r.run();
        }
    }

    // the speed voices play at, as in WhatsApp: 1×, 1.5× or 2×, kept on the phone for every voice after
    private static final float[] SPEEDS = {1f, 1.5f, 2f};
    private static float speed; // 0 until read

    static float speed(Context c) {
        if (speed == 0f) {
            speed = Api.prefs(c).getFloat("speed", 1f);
        }
        return speed;
    }

    static String speedLabel(Context c) {
        float s = speed(c);
        return (s == 1.5f ? "1.5" : s == 2f ? "2" : "1") + "×";
    }

    /** The next speed (1×, 1.5×, 2×, then 1× again): what plays takes it at once; paused, it takes it when it goes on. */
    static void nextSpeed(Context c) {
        float now = speed(c);
        float next = SPEEDS[0];
        for (int i = 0; i < SPEEDS.length; i++) {
            if (SPEEDS[i] == now) {
                next = SPEEDS[(i + 1) % SPEEDS.length];
            }
        }
        speed = next;
        Api.prefs(c).edit().putFloat("speed", next).apply();
        if (!paused && !scrubbing) {
            atSpeed(c, player);
        }
        for (Runnable r : new java.util.ArrayList<>(watchers)) {
            r.run();
        }
    }

    /** A player that plays goes at the chosen speed, the voice's pitch kept (on a stopped one it would start it). */
    static void atSpeed(Context c, MediaPlayer p) {
        try {
            if (p != null && p.isPlaying() && p.getPlaybackParams().getSpeed() != speed(c)) {
                p.setPlaybackParams(p.getPlaybackParams().setSpeed(speed(c)));
            }
        } catch (Exception ignored) {
            // released meanwhile, or this phone can't: it plays at its own speed
        }
    }

    /** Pause: it stays where it is, ▶ goes on from there. */
    static void pause() {
        if (player != null && !paused) {
            try {
                player.pause();
                paused = true;
                tell(playingId, "paused");
            } catch (Exception ignored) {
                // released meanwhile
            }
        }
    }

    static void resume() {
        if (player != null && paused) {
            if (recording || !holdFocus()) {
                return; // never into the microphone; not over a call
            }
            try {
                player.start();
                atSpeed(app, player); // changed while it was paused
                paused = false;
                tell(playingId, "playing");
            } catch (Exception e) {
                stopPlay();
            }
        }
    }

    /** Moves what plays (or is paused) to this point, 0 to 1. */
    static void seek(float fraction) {
        try {
            if (player != null && player.getDuration() > 0) {
                player.seekTo((int) (Math.max(0f, Math.min(1f, fraction)) * player.getDuration()));
            }
        } catch (Exception ignored) {
            // released meanwhile
        }
    }

    private static boolean scrubbing; // held and dragged: silent meanwhile, on from there when let go
    private static int scrubMs;

    /** Held: what plays goes quiet while the finger moves it (paused, it stays paused afterwards). */
    static void startScrub() {
        if (player == null || scrubbing) {
            return;
        }
        try {
            scrubMs = player.getCurrentPosition();
            scrubbing = true;
            if (!paused) {
                player.pause(); // not "paused": the mini player still shows it playing
            }
        } catch (Exception ignored) {
            scrubbing = false;
        }
    }

    /** Where the finger has moved it to, in ms. */
    static void scrubTo(int ms) {
        try {
            if (scrubbing && player != null) {
                scrubMs = Math.max(0, Math.min(player.getDuration(), ms));
            }
        } catch (Exception ignored) {
            // released meanwhile
        }
    }

    static int scrubStart() {
        return scrubMs;
    }

    static boolean scrubbing() {
        return scrubbing;
    }

    /** Let go: on from there (or still paused there). */
    static void endScrub() {
        if (!scrubbing) {
            return;
        }
        scrubbing = false;
        try {
            if (player != null) {
                player.seekTo(scrubMs, MediaPlayer.SEEK_CLOSEST);
                if (!paused) {
                    if (recording || !holdFocus()) {
                        pause();
                    } else {
                        player.start();
                        atSpeed(app, player);
                    }
                }
            }
        } catch (Exception ignored) {
            // released meanwhile
        }
    }

    /** The next time this starts, it starts at this point (its wave was touched). */
    void startAt(String key, float fraction) {
        seekKey = key;
        seekTo = fraction;
    }

    /** After this answer, the ones that follow it (entries of the same orb), each in turn. */
    void then(String orbId, java.util.List<String> entries) {
        next.clear();
        for (String e : entries) {
            next.add(orbId + "#" + e);
        }
    }

    String fetching() {
        return fetchingId;
    }

    static float progress() {
        try {
            if (player != null && player.getDuration() > 0) {
                return Math.min(1f, player.getCurrentPosition() / (float) player.getDuration());
            }
        } catch (Exception ignored) {
            // released meanwhile
        }
        return 0f;
    }

    /** Where it is and how long it is, in ms: the bar's "0:07 / 0:18". */
    static int[] times() {
        try {
            if (player != null) {
                return new int[]{scrubbing ? scrubMs : player.getCurrentPosition(), player.getDuration()};
            }
        } catch (Exception ignored) {
            // released meanwhile
        }
        return new int[]{0, 0};
    }

    /** Answers already heard on this phone (the next one plays by itself only if it wasn't). */
    static boolean played(Context c, String key) {
        return Api.prefs(c).getString("played", "").contains("|" + key + "|");
    }

    static void markPlayed(Context c, String key) {
        String all = Api.prefs(c).getString("played", "|");
        if (all.contains("|" + key + "|")) {
            return;
        }
        String[] keys = (all + key + "|").split("\\|");
        StringBuilder kept = new StringBuilder("|");
        for (int k = Math.max(0, keys.length - KEEP_PLAYED); k < keys.length; k++) {
            if (!keys[k].isEmpty()) {
                kept.append(keys[k]).append('|');
            }
        }
        Api.prefs(c).edit().putString("played", kept.toString()).apply();
    }

    String recording() {
        return recording ? recordingId : null;
    }

    /** A voice message still on its way to the laptop (an update now would cut it off). */
    static boolean sendingNow() {
        return sendsOnTheWay > 0;
    }

    /** The orb a voice message is being recorded for, from any screen; null when none. */
    static String recordingNow() {
        return recording ? recordingId : null;
    }

    String sending() {
        return sendingId;
    }

    /** How many levels (one every 50 ms) the message being recorded has so far. */
    static int recordedCount() {
        synchronized (LEVELS) {
            return levelCount;
        }
    }

    /** One of its levels (0..100), the i-th 50 ms from its start. */
    static int recordedLevel(int i) {
        synchronized (LEVELS) {
            return i >= 0 && i < levelCount ? LEVELS[i] : 0;
        }
    }

    /** What plays, as levels (0..100) one every 50 ms, for its live wave; null until read (or for none). */
    static int[] playLevels() {
        String key = playingId;
        return key != null && key.equals(levelsOf) ? playLevels : null;
    }

    /** How long the message being recorded is so far (0 when none). */
    static long recordedMs() {
        return recording ? SystemClock.elapsedRealtime() - started : 0;
    }

    int level() {
        return level;
    }

    /** How loud you are now (0..100) while recording, from anywhere. */
    static int levelNow() {
        return recording ? level : 0;
    }

    long elapsedMs() {
        return recording ? SystemClock.elapsedRealtime() - started : 0;
    }

    /** The screen closes: what plays goes on (the bar shows it), and so does a recording. */
    void release() {
        if (owner == this) {
            owner = null;
        }
        io.shutdown(); // a message on its way still goes (the screen turned, the chat closed)
    }

    // hearing ---------------------------------------------------------------------
    /** Plays the orb's latest answer; again while it plays: stops it. */
    void play(String id) {
        play(id, null);
    }

    /** The orb's latest answer: at once if its voice was fetched ahead, else from the computer. */
    void play(Orb orb) {
        File kept = Voices.ready(context, orb);
        if (kept != null && !orb.id.equals(playingId) && !recording) {
            fetchingId = null; // a voice still on its way for another message: this one plays instead
            stopPlay();
            playingFor(orb.id, orb.title, orb.colors);
            start(orb.id, kept);
            if (orb.id.equals(playingId)) {
                Voices.heard(context, orb.id, orb.voice);
            }
            return;
        }
        play(orb.id, null, orb.title, orb.colors);
    }

    void play(String id, String entry) {
        play(id, entry, "", null);
    }

    /**
     * Plays an answer from the orb's history (entry: its id), or the latest
     * (null). The key the listener gets is the orb's id, with "#entry" for an
     * older answer. An older answer's voice is kept on the phone: played again, it plays at once.
     */
    void play(String id, String entry, String title, int[] colors) {
        String key = entry == null ? id : id + "#" + entry;
        if (key.equals(playingId)) {
            stopPlay();
            return;
        }
        if (recording) {
            return;
        }
        // another message's voice still on its way (the laptop may be making it): this tap takes over;
        // the earlier one is still kept on the phone when it comes, but doesn't play
        stopPlay();
        playingFor(id, title, colors);
        File wav = entry == null ? new File(context.getCacheDir(), "answer" + (activity == null ? "-float" : "") + ".wav")
                : Voices.entryFile(context, id, entry);
        if (entry != null && wav.exists()) { // kept from before: at once
            fetchingId = null;
            start(key, wav);
            return;
        }
        fetchingId = key;
        tell(key, "preparing");
        String path = "/api/orbs/" + Api.enc(id) + (entry == null ? "" : "/history/" + Api.enc(entry)) + "/audio";
        Context c = context;
        Tasks.run(FETCH, () -> {
            String problem = null;
            try {
                for (int i = 0; ; i++) { // the computer makes the voice if it hasn't yet
                    Api.Reply reply = Api.call(c, "GET", path, null, null, 30_000);
                    if (reply.status == 200) {
                        Voices.keep(wav, reply.body);
                        break;
                    }
                    if (reply.status != 202 || i >= 90) {
                        problem = "Nothing to hear yet";
                        break;
                    }
                    Thread.sleep(1000);
                }
            } catch (Exception e) {
                problem = "Laptop unreachable";
            }
            String failed = problem;
            ui.post(() -> {
                if (!key.equals(fetchingId)) {
                    return; // another tap came since: that one plays
                }
                fetchingId = null;
                if (failed != null) {
                    if (key.equals(seekKey)) {
                        seekKey = null; // a later tap starts from the start
                    }
                    tell(key, failed);
                } else if (!recording && playingId == null) {
                    start(key, wav);
                }
            });
        });
    }

    /**
     * You replied to this orb (a prompt, not a note): its answer you were hearing, or had paused to answer,
     * is done with: it closes, and the mini player with it.
     */
    static void closeAnswered(String orbId) {
        if (orbId != null && orbId.equals(nowOrb) && (playingId != null || fetchingId != null)) {
            stopAll();
        }
    }

    static volatile String lastFinished; // what last played to its end: auto speak counts it heard then

    /**
     * Auto speak: the orb's latest answer, from its file, through the one player like a tap on it,
     * so its wave moves in the chat, the mini player shows it and it pauses like any other.
     */
    void speak(Orb orb, File wav) {
        if (recording) {
            return;
        }
        lastFinished = null;
        fetchingId = null;
        stopPlay();
        next.clear();
        playingFor(orb.id, orb.title, orb.colors);
        start(orb.id, wav);
    }

    /** A voice still on its way for something else no longer plays when it comes. */
    private static void dropFetch() {
        String was = fetchingId;
        fetchingId = null;
        if (was != null) {
            tell(was, "stopped");
        }
    }

    /** Your own voice message (its file), from a point (0 to 1); again: pause, then on from there. */
    void playClip(String file, float from, String orbId, String title, int[] colors) {
        String key = "clip:" + file;
        if (key.equals(playingId) && player != null) {
            if (paused) {
                resume();
            } else {
                pause();
            }
            return;
        }
        if (recording) {
            return;
        }
        dropFetch();
        next.clear();
        stopPlay();
        if (file.isEmpty() || !new File(file).exists()) {
            listener.onPlay(key, "This voice message is no longer on the phone");
            return;
        }
        playingFor(orbId, title, colors);
        startAt(key, from);
        start(key, new File(file));
    }

    private void playingFor(String orbId, String title, int[] colors) {
        owner = this;
        nowOrb = orbId == null ? "" : orbId;
        nowTitle = title == null ? "" : title;
        nowColors = colors;
    }

    /** Audio focus for an answer: music pauses meanwhile, a call or other audio pauses the answer. */
    private static boolean holdFocus() {
        Context c = app;
        android.media.AudioManager am = c == null ? null : c.getSystemService(android.media.AudioManager.class);
        if (am == null) {
            return true;
        }
        if (focus == null) {
            focus = new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener(change -> {
                        if (change < 0) { // lost, for a while or for good: paused, ▶ goes on from there
                            pause();
                        }
                    })
                    .build();
        }
        if (am.requestAudioFocus(focus) != android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            return false;
        }
        if (noisy == null) { // headphones pulled out: paused rather than out loud
            noisy = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context context, android.content.Intent intent) {
                    pause();
                }
            };
            c.registerReceiver(noisy, new android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        }
        return true;
    }

    private static void dropFocus() {
        Context c = app;
        if (c == null) {
            return;
        }
        android.media.AudioManager am = c.getSystemService(android.media.AudioManager.class);
        if (am != null && focus != null) {
            am.abandonAudioFocusRequest(focus);
        }
        if (noisy != null) {
            try {
                c.unregisterReceiver(noisy);
            } catch (Exception ignored) {
                // not registered
            }
            noisy = null;
        }
    }

    private void start(String id, File wav) {
        app = context.getApplicationContext();
        if (!holdFocus()) {
            stopPlay();
            tell(id, "Can't play during a call");
            return;
        }
        try {
            owner = this;
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setWakeMode(context, android.os.PowerManager.PARTIAL_WAKE_LOCK); // to its end, screen off
            player.setDataSource(wav.getPath());
            player.setOnCompletionListener(p -> finished(id));
            player.prepare();
            if (id.equals(seekKey) && player.getDuration() > 0) {
                player.seekTo((int) (Math.max(0f, Math.min(1f, seekTo)) * player.getDuration()));
            }
            seekKey = null;
            player.start();
            atSpeed(context, player);
            paused = false;
            playingId = id;
            readLevels(id, wav);
            if (!id.startsWith("clip:")) {
                markPlayed(context, id);
            }
            tell(id, "playing");
        } catch (Exception e) {
            stopPlay();
            tell(id, "Could not play it");
        }
    }

    /** The levels of a file that plays (16-bit PCM WAV, as the laptop and the microphone make them). */
    private static void readLevels(String id, File wav) {
        playLevels = null; // read each time: the latest answer's file is the same, its voice a new one
        levelsOf = id;
        Tasks.run(LEVELS_READER, () -> {
            int[] levels = levelsOfWav(wav);
            if (id.equals(levelsOf)) {
                playLevels = levels;
            }
        });
    }

    /** Every 50 ms of a WAV file (0..100), its loud parts near the top; null if not readable. */
    static int[] levelsOfWav(File wav) {
        try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(wav, "r")) {
            byte[] head = new byte[12];
            in.readFully(head);
            if (head[0] != 'R' || head[1] != 'I' || head[2] != 'F' || head[3] != 'F') {
                return null;
            }
            int rate = RATE;
            int channels = 1;
            int bits = 16;
            byte[] chunk = new byte[8];
            while (true) { // its chunks: the format, then the samples
                in.readFully(chunk);
                int size = (chunk[4] & 0xFF) | (chunk[5] & 0xFF) << 8 | (chunk[6] & 0xFF) << 16 | (chunk[7] & 0xFF) << 24;
                String name = new String(chunk, 0, 4, java.nio.charset.StandardCharsets.US_ASCII);
                if ("fmt ".equals(name)) {
                    byte[] fmt = new byte[size];
                    in.readFully(fmt);
                    channels = (fmt[2] & 0xFF) | (fmt[3] & 0xFF) << 8;
                    rate = (fmt[4] & 0xFF) | (fmt[5] & 0xFF) << 8 | (fmt[6] & 0xFF) << 16 | (fmt[7] & 0xFF) << 24;
                    bits = (fmt[14] & 0xFF) | (fmt[15] & 0xFF) << 8;
                } else if ("data".equals(name)) {
                    if (bits != 16 || channels < 1 || rate <= 0) {
                        return null;
                    }
                    long left = Math.min(size & 0xFFFFFFFFL, in.length() - in.getFilePointer());
                    int frame = 2 * channels;
                    int per = Math.max(1, rate / 20) * frame; // 50 ms of samples
                    int[] out = new int[(int) (left / per) + 1];
                    byte[] buf = new byte[per];
                    int n = 0;
                    while (left > 0 && n < out.length) {
                        int got = (int) Math.min(per, left);
                        in.readFully(buf, 0, got);
                        left -= got;
                        long sum = 0;
                        int count = 0;
                        for (int i = 0; i + 1 < got; i += frame * 4) { // every fourth sample is enough
                            int sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                            sum += (long) sample * sample;
                            count++;
                        }
                        double rms = Math.sqrt(sum / Math.max(1.0, count)) / 32768.0;
                        out[n++] = (int) Math.min(100, rms * 400);
                    }
                    int[] levels = java.util.Arrays.copyOf(out, n);
                    int[] sorted = levels.clone();
                    java.util.Arrays.sort(sorted);
                    int loud = n == 0 ? 0 : sorted[Math.min(n - 1, (int) (n * 0.95))];
                    float gain = loud <= 0 ? 1f : Math.max(0.5f, Math.min(3f, 65f / loud)); // a voice made loud
                    for (int i = 0; i < n; i++) { // or soft reads the same: its loud parts near the top, not all of it
                        levels[i] = Math.min(100, Math.round(levels[i] * gain));
                    }
                    return levels;
                } else {
                    in.seek(in.getFilePointer() + size + (size & 1));
                }
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** It played to the end: the next answer that follows it, if any, else nothing. */
    private void finished(String id) {
        lastFinished = id;
        String following = next.poll();
        stopPlay();
        if (following != null && !recording && !id.startsWith("clip:")) {
            int hash = following.indexOf('#');
            play(following.substring(0, hash), following.substring(hash + 1), nowTitle, nowColors);
        } else {
            next.clear();
        }
    }

    static void stopPlay() {
        String id = playingId;
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
                // already gone
            }
            player = null;
        }
        playingId = null;
        paused = false;
        scrubbing = false;
        dropFocus();
        if (id != null) {
            tell(id, "stopped");
        }
    }

    /** The bar's ✕: stops it, and what was to follow. */
    static void stopAll() {
        next.clear();
        dropFetch();
        stopPlay();
    }

    // talking ---------------------------------------------------------------------
    /** Starts listening for this orb; false if the microphone isn't allowed yet. */
    boolean startRecord(String id) {
        if (recording) {
            return false;
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (activity == null) {
                listener.onSent(id, "Open Orbs and talk to an orb once, to allow the microphone", "");
                return false;
            }
            wantMic = id;
            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, ASK_MIC);
            return false;
        }
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
            recorder.startRecording();
        } catch (Exception e) {
            if (recorder != null) {
                recorder.release();
                recorder = null;
            }
            listener.onSent(id, "The microphone can't be used", "");
            return false;
        }
        dropFetch(); // a voice still on its way doesn't start in the middle of what you say
        pause(); // talking pauses what plays: ▶ goes on from there afterwards
        pcm = new ByteArrayOutputStream();
        synchronized (LEVELS) {
            levelCount = 0;
        }
        recordingId = id;
        recording = true;
        started = SystemClock.elapsedRealtime();
        AudioRecord source = recorder;
        ByteArrayOutputStream sink = pcm;
        thread = new Thread(() -> {
            byte[] buffer = new byte[1600]; // 50 ms: the live wave follows the voice closely
            while (recording) {
                if (SystemClock.elapsedRealtime() - started > MAX_RECORDING_MS) {
                    ui.post(() -> stopRecord(true, "limit"));
                    break;
                }
                int n = source.read(buffer, 0, buffer.length);
                if (n < 0) { // the microphone went away (the audio system restarted): what was said is sent
                    ui.post(() -> stopRecord(true, "mic lost"));
                    break;
                }
                if (n > 0) {
                    synchronized (sink) {
                        sink.write(buffer, 0, n);
                    }
                    long sum = 0;
                    for (int i = 0; i + 1 < n; i += 8) {
                        int sample = (short) ((buffer[i] & 0xFF) | (buffer[i + 1] << 8));
                        sum += (long) sample * sample;
                    }
                    double rms = Math.sqrt(sum / Math.max(1.0, n / 8.0)) / 32768.0;
                    level = (int) Math.min(100, rms * 400);
                    synchronized (LEVELS) {
                        if (levelCount < LEVELS.length) {
                            LEVELS[levelCount++] = level;
                        }
                    }
                }
            }
        }, "orb-mic");
        thread.start();
        if (activity != null) {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        listener.onRecord(id, true);
        return true;
    }

    /** A screen in front keeps itself on while a recording runs, whoever started it. */
    private Boolean screenHeld; // what the window was last told

    void holdScreen() {
        if (activity == null || Boolean.valueOf(recording).equals(screenHeld)) {
            return;
        }
        screenHeld = recording;
        if (recording) {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /** From the activity's permission answer: start what was asked. */
    void onPermission(int code, int[] results) {
        if (code == ASK_MIC && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED && wantMic != null) {
            String id = wantMic;
            wantMic = null;
            startRecord(id);
        }
    }

    /** The voice message as a WAV file on the phone, and its shape for the chat's waveform. */
    private void keepClip(byte[] pcm) {
        lastClipMs = pcm.length / 2L * 1000 / RATE;
        int bars = 36;
        lastPeaks = new int[bars];
        int per = Math.max(2, pcm.length / 2 / bars);
        for (int b = 0; b < bars; b++) {
            int peak = 0;
            for (int i = b * per; i < (b + 1) * per && i * 2 + 1 < pcm.length; i += 4) {
                int sample = Math.abs((short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8)));
                peak = Math.max(peak, sample);
            }
            lastPeaks[b] = Math.min(100, peak * 100 / 12000);
        }
        try {
            File dir = new File(context.getFilesDir(), "voice");
            dir.mkdirs();
            lastClip = new File(dir, System.currentTimeMillis() + ".wav");
            try (FileOutputStream out = new FileOutputStream(lastClip)) {
                out.write(wavHeader(pcm.length));
                out.write(pcm);
            }
            File[] all = dir.listFiles();
            if (all != null && all.length > 120) { // the phone keeps the last hundred or so
                java.util.Arrays.sort(all, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
                for (int i = 0; i < all.length - 100; i++) {
                    all[i].delete();
                }
            }
        } catch (Exception e) {
            lastClip = null;
        }
    }

    private static byte[] wavHeader(int dataBytes) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + dataBytes).put("WAVE".getBytes());
        b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes()).putInt(dataBytes);
        return b.array();
    }

    /** Stops listening; sends what was said, or drops it. */
    void stopRecord(boolean send) {
        stopRecord(send, "");
    }

    /**
     * why: what ended it (button, released, left, tap, …), told to the
     * computer with the recording, so a message cut short can be traced.
     */
    void stopRecord(boolean send, String why) {
        stopRecord(send, why, false);
    }

    /** keep: queued, a note for the orb's next prompt rather than a prompt (no turn starts). */
    void stopRecord(boolean send, String why, boolean keep) {
        if (!recording) {
            return;
        }
        String id = recordingId;
        recording = false;
        try {
            thread.join(500);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        try {
            recorder.stop();
        } catch (Exception ignored) {
            // stopped already
        }
        recorder.release();
        recorder = null;
        level = 0;
        if (activity != null) {
            activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        listener.onRecord(id, false);
        if (!send) {
            listener.onSent(id, "Cancelled", "");
            return;
        }
        byte[] audio;
        synchronized (pcm) {
            audio = pcm.toByteArray();
        }
        if (audio.length < RATE * 2 * 0.4) {
            listener.onSent(id, "Too short", "");
            return;
        }
        keepClip(audio);
        boolean note = keep || Orb.working(id);
        if (!note) {
            closeAnswered(id);
        }
        // kept as sent from here, wherever it was recorded: the chat shows it as a voice message
        long at = System.currentTimeMillis();
        try {
            org.json.JSONArray peaks = new org.json.JSONArray();
            for (int p : lastPeaks) {
                peaks.put(p);
            }
            Sent.remember(context, id, new JSONObject().put("at", at).put("kind", "voice")
                    .put("file", lastClip == null ? "" : lastClip.getPath()).put("ms", lastClipMs)
                    .put("peaks", peaks).put("text", "").put("result", "")
                    .put("queued", note)); // for the next prompt: its card, at once
        } catch (Exception ignored) {
            // not kept: the chat shows the words when the answer comes
        }
        sendingId = id;
        sendsOnTheWay++;
        Tasks.run(SENDS, () -> {
            String message;
            String words = "";
            try {
                String query = (why == null || why.isEmpty() ? "" : "end=" + Api.enc(why)) + (keep ? "&note=1" : "");
                JSONObject reply = Api.postSure(context, "/api/orbs/" + Api.enc(id) + "/say"
                                + (query.isEmpty() ? "" : "?" + query.replaceFirst("^&", "")), audio,
                        "application/octet-stream", 180_000 + audio.length / 32); // + the message's length: read in full first
                words = reply.optString("text");
                message = Api.describe(reply);
                if (!reply.optString("noteId").isEmpty()) {
                    Sent.put(context, id, at, "noteId", reply.optString("noteId")); // its card's ✕ removes it
                }
            } catch (Exception e) {
                message = "Not sent: laptop unreachable";
            }
            Sent.update(context, id, at, words, Sent.result(message));
            String shown = message;
            String said = words;
            ui.post(() -> {
                if (--sendsOnTheWay <= 0) {
                    sendsOnTheWay = 0;
                    sendingId = null;
                }
                listener.onSent(id, shown, said);
            });
        });
    }
}
