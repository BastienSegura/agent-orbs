package dev.agentorbs.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Looper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Keeps one quiet link to the computer, over Tailscale only, and turns a new
 * answer (or a question) into a notification. The computer holds each request
 * until something changes, so the phone asks about twice a minute at most.
 * Android asks such a link to show a small notification of its own.
 * For an orb with auto speak on (its screen's switch), the new answer also
 * plays by itself, one at a time, lowering any music meanwhile.
 */
public class WatchService extends Service {
    static final String WATCH = "watch"; // the connection's own notification: Settings can hide it
    private static final String ANSWERS = "answers";
    private static final int WATCH_ID = 1;
    private static final long VOICE_WAIT_MS = 60_000; // a new answer's notification waits this long for its voice, at most

    static final String FLOATS = "dev.agentorbs.phone.FLOATS";
    static final String PANEL = "dev.agentorbs.phone.PANEL";
    static final String FRONT = "dev.agentorbs.phone.FRONT";
    static final String REC_SEND = "dev.agentorbs.phone.REC_SEND"; // the recording notification's buttons
    static final String REC_CANCEL = "dev.agentorbs.phone.REC_CANCEL";
    static final String RECORDING = "recording";
    static final int RECORDING_ID = 2;
    private volatile boolean running;
    private Thread thread;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Floats floats; // the orbs floating over other apps
    private Thread speaker;
    private final LinkedBlockingQueue<String> toSpeak = new LinkedBlockingQueue<>(); // "orb id|voice"
    private final java.util.concurrent.ExecutorService fetcher = java.util.concurrent.Executors.newSingleThreadExecutor();
    // the files an orb sends come to the phone by themselves, one at a time, so they open at once
    private final java.util.concurrent.ExecutorService files = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Map<String, String> filesKnown = new HashMap<>(); // orb id → its newest file already fetched
    private static final long FETCH_UP_TO = 100L * 1024 * 1024; // bigger ones wait for a tap
    private volatile Map<String, Orb> current = new HashMap<>();
    private final Map<String, String> announced = new HashMap<>(); // orb id → the voice its notification is for
    // With the phone locked, it sleeps between two network replies: fetching an answer's voice
    // and speaking it would wait for the next wake-up, or never happen. Auto speak keeps it awake
    // from the new answer until its voice has been spoken (five minutes at most).
    private static final long AWAKE_MS = 5 * 60_000;
    private PowerManager.WakeLock awake;

    static void start(Context c) {
        if (Api.base(c).isEmpty()) {
            return;
        }
        try {
            c.startForegroundService(new Intent(c, WatchService.class));
        } catch (Exception ignored) {
            // not allowed right now (the app in the background): the next launch starts it
        }
    }

    /** A Float switch changed, or the permission came: redraw the floating orbs. */
    static void refreshFloats(Context c) {
        if (Api.base(c).isEmpty()) {
            return;
        }
        try {
            c.startForegroundService(new Intent(c, WatchService.class).setAction(FLOATS));
        } catch (Exception ignored) {
            // not allowed right now: the next update redraws them
        }
    }

    /** A chat panel opened (the orb's id) or closed (null): the floating orbs line up, or go back. */
    static void panel(Context c, String orbId) {
        try {
            c.startForegroundService(new Intent(c, WatchService.class).setAction(PANEL).putExtra("orb", orbId));
        } catch (Exception ignored) {
            // not allowed right now
        }
    }

    /** The app's own screens in front: the floating orbs step aside meanwhile. */
    static void appInFront(Context c, boolean front) {
        if (Api.base(c).isEmpty()) {
            return;
        }
        try {
            c.startForegroundService(new Intent(c, WatchService.class).setAction(FRONT).putExtra("front", front));
        } catch (Exception ignored) {
            // not allowed right now
        }
    }

    /** The orb whose chat is in front (the app or a chat panel): no notification for it. */
    static volatile String chatOpen;

    /** You're reading this orb's chat: its notification goes. */
    static void seen(Context c, String orbId) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(notificationId(orbId));
        }
    }

    static int notificationId(String orbId) {
        return 1000 + (orbId.hashCode() & 0x7FFFFFF);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null) {
            awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orbs:autospeak");
            awake.setReferenceCounted(false);
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel watch = new NotificationChannel(WATCH, "Connection to your laptop", NotificationManager.IMPORTANCE_MIN);
        watch.setDescription("Android shows it while Orbs stays connected to your laptop. Turn it off to hide it: new answers still notify you.");
        watch.setShowBadge(false);
        NotificationChannel answers = new NotificationChannel(ANSWERS, "New answers", NotificationManager.IMPORTANCE_HIGH);
        answers.setDescription("An orb has a new answer or waits for you");
        nm.createNotificationChannel(watch);
        nm.createNotificationChannel(answers);
        nm.createNotificationChannel(new NotificationChannel(RECORDING, "Recording a message", NotificationManager.IMPORTANCE_LOW));
        // only an unread chat notifies: a file the orb sends shows in its chat, which its answer
        // then announces; what earlier versions posted for files goes (it kept the app's badge up)
        for (android.service.notification.StatusBarNotification shown : nm.getActiveNotifications()) {
            CharSequence title = shown.getNotification().extras.getCharSequence(Notification.EXTRA_TITLE);
            if (ANSWERS.equals(shown.getNotification().getChannelId()) && title != null
                    && title.toString().contains(" sent you ")) {
                nm.cancel(shown.getTag(), shown.getId());
            }
        }
        floats = new Floats(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = watchNotification("Connecting to your laptop");
        if (Build.VERSION.SDK_INT >= 34) {
            // the microphone too, for talking to a floating orb, when Android allows it now
            int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING;
            boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            try {
                startForeground(WATCH_ID, n, mic ? types | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : types);
            } catch (Exception notNow) {
                startForeground(WATCH_ID, n, types);
            }
        } else {
            startForeground(WATCH_ID, n);
        }
        if (intent != null && FLOATS.equals(intent.getAction())) {
            main.post(floats::refresh);
        }
        if (intent != null && FRONT.equals(intent.getAction())) {
            boolean front = intent.getBooleanExtra("front", false);
            main.post(() -> floats.hide(front));
        }
        if (intent != null && (REC_SEND.equals(intent.getAction()) || REC_CANCEL.equals(intent.getAction()))) {
            boolean send = REC_SEND.equals(intent.getAction());
            main.post(() -> floats.endRecording(send));
        }
        if (intent != null && PANEL.equals(intent.getAction())) {
            String orbId = intent.getStringExtra("orb");
            main.post(() -> floats.panel(orbId));
        }
        if (thread == null) {
            running = true;
            thread = new Thread(this::loop, "orb-watch");
            thread.start();
            speaker = new Thread(this::speakLoop, "orb-speak");
            speaker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
        if (speaker != null) {
            speaker.interrupt();
        }
        if (awake != null && awake.isHeld()) {
            awake.release();
        }
        floats.destroy();
        files.shutdownNow(); // a file half fetched is dropped: a tap fetches it again
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void loop() {
        String sig = "";
        Map<String, String> last = null;
        long backoff = 2000;
        while (running) {
            try {
                JSONObject reply = Api.orbs(this, sig);
                sig = reply.optString("sig");
                List<Orb> orbs = Orb.parse(reply.getJSONArray("orbs"));
                Map<String, Orb> byId = new HashMap<>();
                for (Orb orb : orbs) {
                    byId.put(orb.id, orb);
                }
                current = byId; // before the voices are fetched: they check it
                Map<String, String> now = new HashMap<>();
                for (Orb orb : orbs) {
                    now.put(orb.id, orb.state);
                    String before = last == null ? null : last.get(orb.id);
                    String newestFile = orb.artifact == null ? "" : orb.artifact.id;
                    if (!newestFile.isEmpty() && !newestFile.equals(filesKnown.put(orb.id, newestFile))) {
                        fetchFiles(orb.id); // new from it (or not seen since the app started): onto the phone
                    }
                    if (last == null && orb.hasNews()) {
                        fetchAhead(orb, false); // already new when the link started: its voice comes too, quietly
                    } else if (last == null) {
                        cancel(orb.id); // heard meanwhile (the link was down): its notification goes
                    }
                    if (last != null && orb.hasNews() && !orb.state.equals(before)) {
                        if ("new".equals(orb.state) && !orb.voice.isEmpty()) {
                            Orb first = orb; // told once its voice is on the phone, so a tap plays at once
                            main.postDelayed(() -> announce(first, false), VOICE_WAIT_MS); // or later without it
                        } else if (!orb.id.equals(chatOpen)) { // a question: at once (its chat open: you see it)
                            notifyOrb(orb, false);
                        }
                        if (Api.autospeak(this, orb.id) && awake != null) {
                            awake.acquire(AWAKE_MS); // until it has been spoken
                        }
                        fetchAhead(orb, true);
                    } else if (!orb.hasNews() && ("new".equals(before) || "waiting".equals(before))) {
                        cancel(orb.id); // heard elsewhere: the notification goes
                    }
                }
                last = now;
                List<Orb> latest = orbs;
                main.post(() -> floats.update(latest));
                update("Connected");
                backoff = 2000;
                if (sig.isEmpty()) {
                    Thread.sleep(5000); // an orb app that can't hold the request: ask calmly
                }
            } catch (Exception e) {
                update("Laptop unreachable");
                sig = "";
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException stop) {
                    return;
                }
                backoff = Math.min(backoff * 2, 60_000);
            }
        }
    }

    /** The new answer's voice comes to the phone at once (not heard yet): a tap then plays at once. */
    private void fetchAhead(Orb orb, boolean announce) {
        if (orb.voice.isEmpty()) {
            rest();
            return;
        }
        fetcher.execute(() -> {
            boolean ready;
            try {
                ready = Voices.fetch(this, orb.id, orb.voice);
            } catch (InterruptedException stop) {
                return;
            }
            Orb now = current.get(orb.id);
            boolean same = now != null && orb.voice.equals(now.voice);
            boolean stillNew = same && now.hasNews();
            boolean reading = orb.id.equals(chatOpen); // read at once in its open chat, yet auto speak still speaks
            if (!announce) {
                return;
            }
            if (ready) {
                announce(orb, true);
            }
            if ((stillNew || (same && reading)) && Api.autospeak(this, orb.id)) {
                String token = orb.id + "|" + (ready ? orb.voice : "");
                if (!toSpeak.contains(token)) {
                    toSpeak.offer(token);
                }
            } else {
                rest(); // nothing to say after all (heard or read meanwhile)
            }
        });
    }

    // auto speak -------------------------------------------------------------------
    private void speakLoop() {
        while (running) {
            try {
                speak(toSpeak.take());
            } catch (InterruptedException stop) {
                return;
            } catch (Exception ignored) {
                // the next answer still gets its turn
            }
            rest();
        }
    }

    /** Plays an answer's voice: the copy fetched ahead, or straight from the computer. */
    private void speak(String token) throws Exception {
        String id = token.split("\\|", 2)[0];
        String voice = token.contains("|") ? token.split("\\|", 2)[1] : "";
        File kept = voice.isEmpty() ? null : Voices.file(this, id, voice);
        if (kept != null && kept.exists()) {
            if (play(kept)) {
                Voices.heard(this, id, voice);
            }
            return;
        }
        File wav = new File(getCacheDir(), "auto.wav");
        for (int i = 0; ; i++) { // fetched without counting as heard: that comes once it has played
            Api.Reply reply = Api.call(this, "GET", "/api/orbs/" + Api.enc(id) + "/audio?prefetch=1", null, null, 30_000);
            if (reply.status == 200) {
                try (FileOutputStream out = new FileOutputStream(wav)) {
                    out.write(reply.body);
                }
                break;
            }
            if (reply.status != 202 || i >= 90) {
                return;
            }
            Thread.sleep(1000);
        }
        Orb now = current.get(id);
        if (play(wav) && now != null && !now.voice.isEmpty()) {
            Voices.heard(this, id, now.voice);
        }
    }

    /** Spoken, nothing more waiting: the phone may sleep again. */
    private void rest() {
        if (toSpeak.isEmpty() && awake != null && awake.isHeld()) {
            awake.release();
        }
    }

    /** True once it has played: not into a recording, not over what the app plays, not over a call. */
    private boolean play(File wav) throws Exception {
        long waitUntil = System.currentTimeMillis() + 10 * 60_000;
        while (Audio.recordingNow() != null || (Audio.now() != null && !Audio.nowPaused())) {
            if (System.currentTimeMillis() > waitUntil) {
                return false;
            }
            Thread.sleep(1000); // its turn comes once you have finished talking or listening
        }
        // the media volume, as the play button: an "assistant" sound has a volume of its own on some phones
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        AudioManager am = getSystemService(AudioManager.class);
        AudioFocusRequest focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .build();
        if (am != null && am.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            return false; // a call, or something that must not be talked over
        }
        CountDownLatch done = new CountDownLatch(1);
        MediaPlayer player = new MediaPlayer();
        try {
            player.setAudioAttributes(attributes);
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK); // the voice to its end, screen off
            player.setDataSource(wav.getPath());
            player.setOnCompletionListener(p -> done.countDown());
            player.setOnErrorListener((p, what, extra) -> {
                done.countDown();
                return true;
            });
            player.prepare();
            player.start();
            Audio.atSpeed(this, player); // the speed chosen on the voices in the app
            long end = System.currentTimeMillis() + 15 * 60_000;
            while (!done.await(300, TimeUnit.MILLISECONDS) && System.currentTimeMillis() < end) {
                if (Audio.recordingNow() != null || (Audio.now() != null && !Audio.nowPaused())) {
                    player.stop(); // you started talking or listening: that comes first
                    return false;
                }
            }
            return true;
        } finally {
            player.release();
            if (am != null) {
                am.abandonAudioFocusRequest(focus);
            }
        }
    }

    private Notification watchNotification(String text) {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, WATCH)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Orbs")
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    private void update(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(WATCH_ID, watchNotification(text));
        }
    }

    /**
     * A new answer's notification, once: when its voice is on the phone, or
     * after VOICE_WAIT_MS without it (then "Voice ready" comes quietly later).
     * Not if it was read or heard meanwhile, or its chat is open.
     */
    private synchronized void announce(Orb orb, boolean voiceReady) {
        Orb now = current.get(orb.id);
        if (now == null || !"new".equals(now.state) || !orb.voice.equals(now.voice) || orb.id.equals(chatOpen)) {
            return;
        }
        String told = announced.get(orb.id);
        if ((orb.voice + "|ready").equals(told) || (!voiceReady && orb.voice.equals(told))) {
            return; // said already
        }
        announced.put(orb.id, voiceReady ? orb.voice + "|ready" : orb.voice);
        notifyOrb(now, voiceReady && orb.voice.equals(told)); // "Voice ready" only as the quiet second word
    }

    /** An orb's latest files, downloaded now if they aren't on the phone yet (a picture's preview too). */
    private void fetchFiles(String orbId) {
        Context c = getApplicationContext();
        files.execute(() -> {
            try {
                List<Artifact> list = Artifact.list(c, orbId); // newest first
                for (int i = 0; i < Math.min(6, list.size()); i++) {
                    Artifact a = list.get(i);
                    if ("image".equals(a.kind)) {
                        a.thumb(c);
                    }
                    if (a.size > 0 && a.size <= FETCH_UP_TO) {
                        a.download(c, null); // nothing again if it is there already
                    }
                }
            } catch (Exception ignored) {
                // the laptop is away: a tap downloads it, as before
            }
        });
    }

    private void notifyOrb(Orb orb, boolean voiceReady) {
        if (Api.muted(this, orb.id)) {
            return; // muted on its profile: the list, the bubble and auto speak still show it
        }
        Intent open = MainActivity.openChat(this, orb.id) // Back from it comes to the list
                .putExtra(OrbActivity.EXTRA_PLAY, true); // a tap: the chat opens and the answer plays
        PendingIntent tap = PendingIntent.getActivity(this, notificationId(orb.id), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String what = "waiting".equals(orb.state) ? "Waiting for you" : "New answer";
        String body = orb.summary.isEmpty() ? what : orb.summary;
        Notification n = new Notification.Builder(this, ANSWERS)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(orb.colors[1])
                .setContentTitle(orb.title) // the sender, as in a chat app
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true) // "voice ready" updates it without a second buzz
                .setSubText(voiceReady ? "Voice ready" : null)
                .setContentIntent(tap)
                .build();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(notificationId(orb.id), n);
        }
    }

    private void cancel(String orbId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(notificationId(orbId));
        }
    }
}
