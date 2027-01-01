package dev.agentorbs.phone;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * An orb's chat. Its recent exchanges (your messages, its answers to read or
 * hear), and a composer like a chat app's: type, attach a photo, or record a
 * voice message: tap the mic, talk, tap send (or Cancel); or hold the mic and
 * let go to send (slide left to cancel, slide up to keep it going). Your voice
 * messages stay on the phone, to hear again, with the words the computer
 * understood underneath.
 */
public class OrbActivity extends Activity implements Audio.Listener {
    private int applied; // the appearance this screen was drawn with
    static final String EXTRA_ID = "orb";
    static final String EXTRA_PLAY = "play"; // from its notification: the new answer plays on arrival
    private static final int PICK_PHOTO = 3;
    private static final long WORDS_SHOWN_MS = 5000;
    private final Set<Long> unfolded = new HashSet<>(); // voice messages whose words were opened
    private final java.util.Map<String, String> saidSources = new java.util.HashMap<>(); // laptop dictation: its file -> its id
    private final Set<String> transcripts = new HashSet<>(); // answers whose transcript is open
    private final List<WaveView> answerWaves = new ArrayList<>(); // tagged with what plays them
    private final List<WaveView> trayWaves = new ArrayList<>(); // the queued voice cards' (the tray is drawn apart)
    private LinearLayout workBox; // while it works: its steps, updated in place
    private LinearLayout tray; // above the message box: what goes with your next prompt, as cards
    private String trayShown = "";
    private long trayNewest; // the newest card the tray showed: a newer one scrolls it into view
    private boolean trayToEnd; // one was added: the row scrolls to it once drawn (even if redrawn meanwhile)
    // a picture you sent, full size over the chat (a tap on its card): look at it while you talk about it
    private android.widget.FrameLayout picture;
    private ZoomImageView pictureView;
    private long pictureAt; // the card it is (its time), 0 when none
    private PullDown picturePull;
    private Object pictureBack; // Android 13+: the back gesture closes it first
    private final long openedAt = System.currentTimeMillis(); // a card newer than the screen: just added
    private String workShown = "";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final ExecutorService AHEAD = Executors.newSingleThreadExecutor(); // voices fetched ahead, beside the polling
    // what you send goes on even if you close the chat at once (the chat's own pool stops with it)
    private static final ExecutorService SENDS = Tasks.SENDS;
    private static final ExecutorService TURNS = Executors.newSingleThreadExecutor();
    protected Audio audio;
    protected String id;
    private Orb orb;
    private TextView marks;
    private boolean resumed;
    private String readVoice = ""; // the answer this chat told the computer it read
    private boolean playOnArrival; // opened from its notification: the new answer plays once it shows
    private int chain;
    private String shown = ""; // what the chat was drawn from
    private JSONArray history = new JSONArray();
    private volatile List<Artifact> artifacts = new ArrayList<>(); // what it sent to the phone, newest first
    private static final int PAGE = 10; // exchanges shown at first, and added by "Show earlier messages"
    private volatile int window = PAGE;
    private volatile int total; // exchanges the computer keeps for this orb
    private volatile long before; // when the exchange just before those shown was (epoch s), 0 if none
    private volatile String historyKey = ""; // what the orb looked like when its history was last fetched
    private volatile JSONArray fetched; // that history
    private boolean keepFromBottom; // earlier messages come on top: what you read stays in place
    private volatile boolean stick = true; // following the latest messages, until you scroll up; back down, it follows again
    private View down; // back to the latest messages
    private volatile String artifactsFor = null; // the newest one when they were fetched
    private volatile boolean offline; // the laptop can't be reached: what the phone saved is shown
    private volatile long savedAt; // when that was saved (epoch ms)
    private long orbAskedAt; // when the orb list shown was asked for (phone clock)
    private long answeredUntil; // when the latest answer shown came (epoch ms): what you sent before it went
    private final List<TextView> playButtons = new ArrayList<>();
    private final List<View[]> speedPills = new ArrayList<>(); // {its pill, the length it stands in for}

    private OrbView orbView;
    private TextView title, state, hint, rec, slide, cancel, queue;
    private LiveWaveView wave;
    private LinearLayout thread, compose, recbar;
    private ScrollView scroll;
    private ImageButton mic, send;
    private EditText text;

    // holding the mic
    private float downX, downY;
    private long downAt;
    private boolean locked;
    private boolean gestureDone;

    // a voice message being played again on the phone
    static final String PAUSE = "❚❚"; // what ▶ turns into while it plays

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this); // the chosen appearance, before anything is drawn
        setContentView(R.layout.activity_orb);
        audio = new Audio(this, this);
        id = getIntent().getStringExtra(EXTRA_ID);
        playOnArrival = saved == null && getIntent().getBooleanExtra(EXTRA_PLAY, false)
                && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0; // not again from recents
        MiniPlayer.install(this, id); // what another orb records or plays: the mini player, above the message box
        orbView = findViewById(R.id.orb);
        title = findViewById(R.id.title);
        state = findViewById(R.id.state);
        thread = findViewById(R.id.thread);
        scroll = findViewById(R.id.scroll);
        // no message takes the focus: removed and drawn again, it would make the list jump to the top
        ((android.view.ViewGroup) findViewById(R.id.thread)).setDescendantFocusability(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        makePicture();
        down = findViewById(R.id.down);
        down.setOnClickListener(v -> {
            stick = true;
            scroll.smoothScrollTo(0, thread.getHeight());
        });
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
            int below = thread.getHeight() - y - scroll.getHeight();
            if (below <= dp(32)) {
                stick = true; // back at the bottom: it follows again
            } else if (y < oldY) {
                stick = false; // scrolled up to read: it stays where you are
            }
            showDown();
        });
        // the keyboard opening, the recording bar, a picture or an answer growing: at the bottom, it stays there
        View.OnLayoutChangeListener follow = (v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (stick && b - t != oldB - oldT) {
                toBottom();
            }
        };
        scroll.addOnLayoutChangeListener(follow);
        thread.addOnLayoutChangeListener(follow);
        compose = findViewById(R.id.compose);
        recbar = findViewById(R.id.recbar);
        rec = findViewById(R.id.rec);
        slide = findViewById(R.id.slide);
        wave = findViewById(R.id.wave);
        cancel = findViewById(R.id.cancel);
        queue = findViewById(R.id.queue);
        hint = findViewById(R.id.hint);
        mic = findViewById(R.id.mic);
        send = findViewById(R.id.send);
        text = findViewById(R.id.text);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        holdToRecord();
        cancel.setOnClickListener(v -> stopRecording(false, "cancel"));
        // Queue: kept as a note for the orb's next prompt, adding to what it knows without starting an answer
        queue.setOnClickListener(v -> stopRecording(true, "queue", true));
        send.setOnClickListener(v -> {
            if (id.equals(audio.recording())) {
                stopRecording(true, "button"); // locked: the send button ends it
            } else {
                sendText(false);
            }
        });
        send.setOnLongClickListener(v -> { // holding ➤: the typed text is queued, not sent
            if (id.equals(audio.recording()) || text.getText().toString().trim().isEmpty()) {
                return false;
            }
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            sendText(true);
            return true;
        });
        findViewById(R.id.photo).setOnClickListener(v -> startActivityForResult(
                new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK_PHOTO)); // several at once
        tray = new LinearLayout(this);
        tray.setOrientation(LinearLayout.VERTICAL);
        tray.setBackgroundColor(themed(R.attr.oPanel2));
        tray.setPadding(0, dp(4), 0, dp(10)); // no label: the chips, their ✕ and the place say what it is
        tray.setVisibility(View.GONE);
        android.view.ViewGroup column = (android.view.ViewGroup) hint.getParent();
        column.addView(tray, column.indexOfChild(hint) + 1, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        MiniPlayer.liftAbove(this, tray, (View) findViewById(R.id.mic).getParent()); // not over the message box

        marks = findViewById(R.id.marks);
        View.OnClickListener profile = v -> ProfileActivity.open(this, id); // as a contact's, in chat apps
        orbView.setOnClickListener(profile);
        findViewById(R.id.who).setOnClickListener(profile);

        text.setText(Api.prefs(this).getString("draft-" + id, ""));
        composeButtons();
        text.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                Api.prefs(OrbActivity.this).edit().putString("draft-" + id, s.toString()).apply();
                composeButtons();
            }
        });
        NotificationManager notes = getSystemService(NotificationManager.class);
        if (notes != null) {
            notes.cancel(WatchService.notificationId(id)); // seen: its notification goes
        }
    }

    /** Beside the name: a speaker when auto speak is on, a crossed bell when muted. */
    private void showMarks() {
        marks.setVisibility(View.GONE); // no emoji: auto speak and mute live on the profile
    }

    /** Send when there is text (or a locked recording), the mic otherwise, as in chat apps. */
    private void composeButtons() {
        boolean mine = id.equals(audio.recording());
        boolean typed = text.getText().toString().trim().length() > 0 && !mine;
        boolean showSend = typed || (mine && locked);
        send.setVisibility(showSend ? View.VISIBLE : View.GONE);
        mic.setVisibility(showSend ? View.GONE : View.VISIBLE);
        noteHint();
    }

    /** While it works, what you send waits as a note: said only once you start typing or talking. */
    private void noteHint() {
        boolean typing = text.getText().toString().trim().length() > 0 && audio.recording() == null;
        boolean composing = typing || id.equals(audio.recording());
        boolean working = orb != null && orb.notes;
        hint.setVisibility(View.GONE); // no hint: what goes with the next prompt shows as such in the chat
    }

    @Override
    protected void onResume() {
        super.onResume();
        Look.refresh(this, applied);
        showMarks(); // back from its profile: the switches may have changed
        resumed = true;
        WatchService.chatOpen = id;
        poll(++chain);
        tick();
        turnOldPhotos();
        WatchService.refreshFloats(this); // back from the permission screen: the orb can float now
        if (!(this instanceof PanelActivity)) {
            WatchService.appInFront(this, true);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (id.equals(WatchService.chatOpen)) {
            WatchService.chatOpen = null;
        }
        // a recording goes on while you move around the app: the list, another chat or the
        // floating orb shows it, and sends it; what plays goes on too (the bar at the top shows it)
        if (!(this instanceof PanelActivity)) {
            WatchService.appInFront(this, false);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        audio.release();
        io.shutdownNow();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private int dp(float value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    // holding the mic, as in chat apps ------------------------------------------------------
    @SuppressLint("ClickableViewAccessibility")
    private void holdToRecord() {
        mic.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    downAt = System.currentTimeMillis();
                    locked = false;
                    gestureDone = false;
                    if (audio.startRecord(id)) {
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    } else {
                        gestureDone = true; // asking for the microphone first
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (gestureDone || locked || audio.recording() == null) {
                        return true;
                    }
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    slide.setTranslationX(Math.min(0, dx));
                    if (dx < -dp(110)) { // slid left: dropped
                        gestureDone = true;
                        slide.setTranslationX(0);
                        stopRecording(false, "slid");
                    } else if (dy < -dp(80)) { // slid up: hands-free until Send
                        lock(v);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    slide.setTranslationX(0);
                    if (gestureDone || locked || audio.recording() == null) {
                        return true;
                    }
                    // a tap, or the gesture taken away by the system (not your finger lifting): it keeps
                    // recording until Send, never sent cut short
                    if (event.getActionMasked() == MotionEvent.ACTION_CANCEL || System.currentTimeMillis() - downAt < 450) {
                        lock(v);
                    } else {
                        stopRecording(true, "released"); // held and let go: sent
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    /** Recording hands-free: Send ends it, Cancel drops it. */
    private void lock(View v) {
        locked = true;
        v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        slide.setTranslationX(0);
        slide.setVisibility(View.GONE); // the wave takes the room; ➤ sends, Queue keeps it for later, Cancel drops
        cancel.setVisibility(View.VISIBLE);
        queue.setVisibility(View.VISIBLE);
        composeButtons();
    }

    /** Ends the recording; a sent voice message shows at once, its words when the computer has read them. */
    private void stopRecording(boolean sendIt, String why) {
        stopRecording(sendIt, why, false);
    }

    private void stopRecording(boolean sendIt, String why, boolean keep) {
        locked = false;
        queue.setVisibility(View.GONE);
        audio.stopRecord(sendIt, why, keep); // kept as sent by Audio, wherever it was recorded
        if (sendIt) {
            followSent();
        }
        composeButtons();
    }

    // the orb and its history, every two seconds -----------------------------------------------
    private void poll(int mine) {
        if (!resumed || mine != chain) {
            return;
        }
        Tasks.run(io, () -> {
            try {
                long asked = System.currentTimeMillis();
                List<Orb> orbs = Orb.parseAll(Api.orbs(this, null)); // asleep too: its chat reads the same
                Orb found = Orb.find(orbs, id);
                // the history again only when the orb changed (or more of it is asked): not every 2 s
                JSONObject lastItem = fetched == null || fetched.length() == 0 ? null : fetched.optJSONObject(fetched.length() - 1);
                boolean voiceToCome = lastItem != null && lastItem.optLong("voiceMs") <= 0; // its length and wave come once made
                String key = found == null ? "" : found.state + "|" + found.active + "|" + found.summary + "|"
                        + found.lastPrompt + "|" + found.staged + "|" + (found.artifact == null ? "" : found.artifact.id)
                        + "|" + window + (voiceToCome ? "|" + System.currentTimeMillis() / 10_000 : "");
                if (!key.equals(historyKey) || fetched == null) {
                    JSONObject page = Api.historyPage(this, id, window);
                    int more = page.optInt("total") - total;
                    if (!stick && total > 0 && more > 0) { // reading further up: the page grows, nothing shifts
                        window += more;
                        page = Api.historyPage(this, id, window);
                    }
                    fetched = page.optJSONArray("items") == null ? new JSONArray() : page.optJSONArray("items");
                    total = page.optInt("total", fetched.length());
                    before = page.optLong("before");
                    historyKey = key;
                }
                JSONArray items = fetched;
                String newest = found == null || found.artifact == null ? "" : found.artifact.id;
                if (!newest.equals(artifactsFor)) { // fetched again only when it sent something
                    artifacts = newest.isEmpty() ? new ArrayList<>() : Artifact.list(this, id);
                    artifactsFor = newest;
                }
                offline = false;
                ui.post(() -> {
                    orbAskedAt = asked;
                    show(found, items);
                });
            } catch (Exception e) {
                showSaved(); // the laptop is away: the chat as the phone last saw it
            }
            ui.postDelayed(() -> poll(mine), 2000);
        });
    }

    /**
     * With the laptop away: the orb, its latest exchanges and its files as the phone last saved
     * them (on the polling thread). Its kept voices still play; what you send waits for nothing.
     */
    private void showSaved() {
        JSONObject list = Api.savedOrbs(this);
        JSONObject page = Offline.load(this, Offline.history(id));
        Orb found = null;
        try {
            found = list == null ? null : Orb.find(Orb.parseAll(list), id);
        } catch (Exception ignored) {
            // nothing usable kept
        }
        if (found == null) {
            ui.post(() -> state.setText("Laptop unreachable"));
            return;
        }
        if (page == null) {
            page = new JSONObject(); // never opened online: what you sent still shows
        }
        JSONArray items = page.optJSONArray("items") == null ? new JSONArray() : page.optJSONArray("items");
        boolean first = !offline;
        offline = true;
        savedAt = Offline.when(this, Offline.history(id));
        if (first || fetched == null) {
            fetched = items;
            total = page.optInt("total", items.length());
            before = page.optLong("before");
            historyKey = ""; // fetched again once the laptop is back
            artifacts = Artifact.saved(this, id);
            artifactsFor = null;
        }
        Orb shownOrb = found;
        JSONArray shownItems = fetched;
        ui.post(() -> show(shownOrb, shownItems));
    }

    private void show(Orb found, JSONArray items) {
        if (found == null) {
            state.setText("This orb is gone");
            return;
        }
        orb = found;
        if (playOnArrival) { // its notification tapped: what it announced plays, once, if still not heard
            playOnArrival = false;
            if (found.hasNews() && !found.voice.isEmpty() && !Api.autospeak(this, id)) { // auto speak says it itself
                ui.post(() -> hearOnArrival(found)); // once the chat is drawn
            }
        }
        if (offline) {
            orbView.setOrb(found);
            title.setText(found.title);
            String since = Offline.since(savedAt);
            state.setText("Laptop unreachable · saved" + (since.isEmpty() ? "" : " " + since));
            String key = "offline|" + items.toString() + "|" + Sent.json(this, id) + "|" + artifacts.size();
            if (!key.equals(shown)) {
                shown = key;
                history = items;
                redraw();
            }
            return;
        }
        if (resumed && found.hasNews()) { // you're reading it, as in a chat app
            WatchService.seen(this, id);
            if ("new".equals(found.state) && !found.voice.isEmpty() && !found.voice.equals(readVoice)) {
                readVoice = found.voice;
                Voices.read(this, id, found.voice); // new nowhere any more: laptop, list, bubble
            }
        }
        orbView.setOrb(found);
        title.setText(found.title);
        String line = found.stateLine();
        state.setText(line);
        state.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE); // idle: just its name, as in a chat app
        noteHint();
        String key = items.toString() + "|" + found.state + "|" + found.lastPrompt + "|" + found.summary + "|" + Sent.json(this, id)
                + "|" + artifactsFor + "|" + found.staged + "|" + found.asleep + "|" + found.voice;
        if (!key.equals(shown)) {
            shown = key;
            history = items;
            redraw();
            fetchAhead(items);
        }
        updateWorking();
    }

    /**
     * The voices of the last few answers, fetched in the background once the laptop has made them
     * (never asked to make one): played, they start at once, even with the laptop away.
     */
    private void fetchAhead(JSONArray items) {
        List<String> wanted = new ArrayList<>();
        for (int i = items.length() - 1; i >= 0 && wanted.size() < 6; i--) {
            JSONObject e = items.optJSONObject(i);
            if (e != null && e.optLong("voiceMs") > 0 && !Voices.entryFile(this, id, e.optString("id")).exists()) {
                wanted.add(e.optString("id"));
            }
        }
        if (wanted.isEmpty()) {
            return;
        }
        android.content.Context app = getApplicationContext();
        String orbId = id;
        Tasks.run(AHEAD, () -> {
            for (String entry : wanted) {
                Voices.fetchEntry(app, orbId, entry);
            }
        });
    }

    /** Drawn again, where you were: at the bottom it follows the new messages, above it stays put. */
    private void redraw() {
        if (isDestroyed()) {
            return; // a send that finished after the chat closed: its result is kept, nothing to draw
        }
        int y = scroll.getScrollY();
        int fromBottom = thread.getHeight() - y;
        boolean keep = keepFromBottom;
        keepFromBottom = false;
        if (keep) {
            stick = false; // reading the earlier ones
        }
        draw();
        scroll.post(() -> {
            if (keep) {
                scroll.scrollTo(0, Math.max(0, thread.getHeight() - fromBottom));
            } else if (stick) {
                toBottom();
            } else {
                scroll.scrollTo(0, y);
            }
            showDown();
        });
    }

    /** To the latest message (the scroll stops at the end). */
    private void toBottom() {
        scroll.scrollTo(0, thread.getHeight());
    }

    /** What you send always shows: back to the bottom, following again. */
    private void followSent() {
        stick = true;
        shown = "";
        redraw();
    }

    /** The round ↓ shows while you read well above the latest messages. */
    private void showDown() {
        int below = thread.getHeight() - scroll.getScrollY() - scroll.getHeight();
        down.setVisibility(below > dp(320) ? View.VISIBLE : View.GONE);
    }

    // the chat ----------------------------------------------------------------------------------
    /**
     * Oldest first: each exchange (your messages, its answer), then what is still on its way.
     * What this phone sent and the files the orb sent go where they came in time, before the
     * answer that came next;
     * the prompt the computer got shows as yours when one of them is that prompt, else as text
     * (typed on the laptop). Nothing you sent disappears: notes, photos, failed sends included.
     */
    private boolean preparingShown; // this draw put the spinner in the place of an answer whose voice is made

    private void draw() {
        preparingShown = false;
        thread.removeAllViews();
        playButtons.clear();
        speedPills.clear();
        answerWaves.clear();
        workBox = null;
        workShown = "";
        List<JSONObject> mine = Sent.list(this, id);
        long skew = Api.skew;
        for (JSONObject m : mine) { // on the laptop's clock, as its answers and prompts are
            try {
                m.put("at", m.optLong("at") + skew);
            } catch (Exception ignored) {
                // kept as it was
            }
        }
        JSONObject latest = history.optJSONObject(history.length() - 1);
        answeredUntil = latest == null ? 0 : latest.optLong("at") * 1000;
        List<Artifact> files = new ArrayList<>();
        for (Artifact a : artifacts) {
            if (before == 0 || a.at > before * 1000) { // not those of earlier exchanges, still hidden
                files.add(a);
            }
        }
        java.util.Collections.reverse(files); // oldest first, each before the answer it came with
        int fileAt = 0;
        if (total > history.length()) { // the older ones on demand, a page at a time
            TextView earlier = link("Show earlier messages");
            earlier.setGravity(Gravity.CENTER);
            earlier.setPadding(0, dp(8), 0, dp(8));
            earlier.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            earlier.setOnClickListener(v -> {
                if (offline) { // nothing more on the phone
                    toast("Laptop unreachable");
                    return;
                }
                earlier.setText("Loading…");
                window += PAGE;
                keepFromBottom = true;
                poll(++chain);
            });
            thread.addView(earlier);
        }
        // what was sent before the exchanges shown stays hidden with them (with no earlier
        // exchange, the laptop's history began then: up to two hours before its first answer)
        JSONObject first = history.optJSONObject(0);
        long from = before > 0 ? before * 1000 : first == null ? 0 : first.optLong("at") * 1000 - 2 * 3_600_000L;
        boolean busy = orb != null && ("working".equals(orb.state) || "waiting".equals(orb.state)); // a turn under way
        boolean working = !offline && orb != null && "working".equals(orb.state); // its steps: not while the laptop is away
        long nowPromptAt = orb == null ? 0 : orb.promptAt > 0 ? orb.promptAt : orb.active * 1000;
        // notes and attachments go with your next prompt: drawn just before the prompt they went
        // with, and while they wait, together at the very bottom
        List<List<JSONObject>> turns = new ArrayList<>();
        for (int i = 0; i <= history.length(); i++) {
            turns.add(new ArrayList<>()); // one per answer, the last for the turn under way or to come
        }
        List<JSONObject> waiting = new ArrayList<>();
        // your newest message since the last answer, if it goes as a prompt (on its way, sent, waking an orb):
        // what waits in the queue goes with it, drawn above it at once, before the laptop says so
        JSONObject newPrompt = null;
        for (JSONObject m : mine) {
            if (m.optLong("at") > answeredUntil && !goesWithPrompt(m) && Sent.delivered(m)
                    && !"note".equals(m.optString("result"))) {
                newPrompt = m;
            }
        }
        for (JSONObject m : mine) {
            long at = m.optLong("at");
            if (at <= from || "removed".equals(m.optString("result"))) {
                continue; // hidden with the earlier exchanges, or removed from the queue
            }
            int turn = history.length(); // the answer it came before, by time
            for (int i = 0; i < history.length(); i++) {
                JSONObject e = history.optJSONObject(i);
                if (e != null && at <= e.optLong("at") * 1000) {
                    turn = i;
                    break;
                }
            }
            if (!goesWithPrompt(m) && Sent.delivered(m) && !m.optString("result").isEmpty()) {
                int carrier = carrier(turn, at, busy, nowPromptAt); // sent as a turn ended: the next one's prompt
                String ownPrompt = turn < history.length() ? history.optJSONObject(turn).optString("prompt") : "";
                String nextPrompt = carrier < 0 ? "" : carrier < history.length()
                        ? history.optJSONObject(carrier).optString("prompt") : busy ? orb.lastPrompt : "";
                if (carrier >= 0 && carrier != turn && !isPrompt(m, ownPrompt) && isPrompt(m, nextPrompt)) {
                    turn = carrier;
                }
            } else if (goesWithPrompt(m)) {
                int carrier = carrier(turn, at, busy, nowPromptAt);
                if (carrier == WAITING && newPrompt != null && at < newPrompt.optLong("at")) {
                    turns.get(history.length()).add(m); // with the message you just sent
                    continue;
                }
                if (carrier == WAITING) {
                    if (orb != null && (orb.staged > 0 || newerThanList(m))) {
                        waiting.add(m);
                        continue;
                    }
                } else if (carrier >= 0) {
                    turn = carrier;
                }
            }
            turns.get(turn).add(m);
        }
        for (int i = 0; i < history.length(); i++) {
            JSONObject e = history.optJSONObject(i);
            if (e == null) {
                continue;
            }
            long end = e.optLong("at") * 1000;
            List<JSONObject> turn = turns.get(i);
            turn.sort((a, b) -> Long.compare(a.optLong("at"), b.optLong("at")));
            fileAt = place(turnItems(turn, e.optString("prompt"), e.optLong("promptAt"), e), files, fileAt, end);
            if (i == history.length() - 1 && orb != null && orb.preparing && e.optLong("at") >= orb.active - 60) {
                thread.addView(workingRow()); // its voice is being made: the answer shows once it can be heard
                preparingShown = true;
                continue;
            }
            thread.addView(answer(e.optString("id"), e.optString("spoken"), e.optString("reply"), e.optLong("at"), e));
        }
        List<JSONObject> later = turns.get(history.length()); // since the last answer
        later.sort((a, b) -> Long.compare(a.optLong("at"), b.optLong("at")));
        // the prompt the orb works on (none for a turn a task or a timer started), and what it sent since
        // (while its voice is made, the prompt is the answered one's, drawn above: not again here)
        place(turnItems(later, busy && !orb.preparing ? orb.lastPrompt : "", nowPromptAt, orb == null ? null : orb.promptVoice), files, fileAt,
                Long.MAX_VALUE);
        if (orb == null) {
            return;
        }
        if (working && !preparingShown) {
            thread.addView(workingRow());
        } else if (preparingShown) {
            preparingShown = false; // drawn in its answer's place
        } else if ("waiting".equals(orb.state) && !orb.summary.isEmpty()) {
            thread.addView(answer(null, orb.summary, "", 0, null));
        } else if (history.length() == 0 && !orb.summary.isEmpty()) {
            thread.addView(answer(null, orb.summary, "", 0, null)); // before the history began
        } else if (thread.getChildCount() == 0 && waiting.isEmpty()) {
            thread.addView(note("No messages yet"));
        }
        showTray(waiting);
    }

    /** What goes with your next prompt: one row of cards above the message box, each with its ✕. */
    private void showTray(List<JSONObject> waiting) {
        StringBuilder key = new StringBuilder();
        for (JSONObject m : waiting) {
            key.append(m.optLong("at")).append(m.optString("result")).append(m.optString("thumb"))
                    .append(m.optString("noteId")).append('|');
        }
        if (key.toString().equals(trayShown)) {
            return; // unchanged: the row keeps where it was scrolled
        }
        trayShown = key.toString();
        int was = tray.getChildCount() > 0 ? tray.getChildAt(0).getScrollX() : 0;
        tray.removeAllViews();
        tray.setVisibility(waiting.isEmpty() ? View.GONE : View.VISIBLE);
        if (waiting.isEmpty()) {
            return;
        }
        List<View> cards = new ArrayList<>();
        for (JSONObject m : waiting) {
            String noteId = m.optString("noteId");
            View card = Cards.chip(this, m, noteId.isEmpty() ? null : () -> confirmRemove(m), tapOn(m));
            card.setTag(m.optLong("at")); // which picture it shows: ringed while it is open
            if (m.optString("result").isEmpty()) {
                card.setAlpha(0.55f); // still on its way to the laptop
            }
            cards.add(card);
        }
        android.widget.HorizontalScrollView row = Cards.chipRow(this, cards);
        tray.addView(row);
        trayWaves.clear();
        wavesIn(row, trayWaves);
        markTray();
        long newest = 0;
        for (JSONObject m : waiting) {
            newest = Math.max(newest, m.optLong("at"));
        }
        if (newest > trayNewest && (trayNewest > 0 || newest > openedAt)) {
            trayToEnd = true; // (newer than the screen: added from the picker, which may have rebuilt it)
        }
        trayNewest = newest;
        Cards.once(row, () -> { // laid out: something just added in view, else where you had scrolled
            if (trayToEnd) {
                trayToEnd = false;
                Cards.toEnd(row);
            } else {
                row.scrollTo(was, 0);
            }
        });
    }

    /** A tap on a card: a voice message plays; the rest just show. */
    private View.OnClickListener tapOn(JSONObject m) {
        if ("voice".equals(m.optString("kind")) && !m.optString("file").isEmpty()) {
            return v -> playClip(m.optString("file"), 0f);
        }
        if (pictureOf(m) != null) {
            return v -> togglePicture(m); // full size over the chat; recording goes on
        }
        return null;
    }

    /** A picture you sent, as kept on the phone: its full-size copy, else its preview; null if none. */
    private static String pictureOf(JSONObject m) {
        if (!"photo".equals(m.optString("kind")) && !m.optString("mime").startsWith("image/")) {
            return null;
        }
        for (String key : new String[]{"view", "thumb"}) {
            String path = m.optString(key);
            if (!path.isEmpty() && new File(path).isFile()) {
                return path;
            }
        }
        return null;
    }

    /** The full-size picture's place: over the chat, under the header; the tray and the message box stay. */
    private void makePicture() {
        android.widget.FrameLayout area = (android.widget.FrameLayout) scroll.getParent();
        picture = new android.widget.FrameLayout(this);
        picture.setBackgroundColor(0xFF0E1014);
        picture.setClickable(true); // touches stay here, not on the chat below
        picture.setVisibility(View.GONE);
        pictureView = new ZoomImageView(this);
        picture.addView(pictureView, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        android.widget.ImageView close = new android.widget.ImageView(this);
        close.setImageResource(R.drawable.ic_close);
        close.setColorFilter(0xFF15171C);
        close.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable disc = new GradientDrawable();
        disc.setShape(GradientDrawable.OVAL);
        disc.setColor(0xFFFFFFFF);
        close.setBackground(disc);
        close.setElevation(dp(3));
        close.setContentDescription("Close");
        close.setOnClickListener(v -> closePicture());
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(dp(36), dp(36),
                Gravity.TOP | Gravity.END);
        lp.setMargins(0, dp(12), dp(12), 0);
        picture.addView(close, lp);
        area.addView(picture, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        picturePull = new PullDown(picture, this::closePicture);
    }

    /** A tap on a picture's card: it shows full size (another one: that one); on the one shown, it closes. */
    private void togglePicture(JSONObject m) {
        long at = m.optLong("at");
        if (picture.getVisibility() == View.VISIBLE && at == pictureAt) {
            closePicture();
            return;
        }
        String path = pictureOf(m);
        if (path == null) {
            return;
        }
        pictureAt = at;
        markTray();
        Tasks.run(io, () -> {
            android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeFile(path);
            ui.post(() -> {
                if (pictureAt != at || bitmap == null) {
                    return; // another one was asked for meanwhile
                }
                pictureView.setImageBitmap(bitmap);
                picture.animate().cancel();
                picture.setTranslationY(0);
                picture.setAlpha(1f);
                picture.setVisibility(View.VISIBLE);
                holdBack(true);
            });
        });
    }

    private void closePicture() {
        if (picture == null) {
            return;
        }
        picture.setVisibility(View.GONE);
        picture.setTranslationY(0);
        picture.setAlpha(1f);
        pictureView.setImageBitmap(null);
        pictureAt = 0;
        markTray();
        holdBack(false);
    }

    /** The card whose picture is shown: ringed in the tray, so you see which one it is. */
    private void markTray() {
        if (tray.getChildCount() < 1 || !(tray.getChildAt(0) instanceof ViewGroup)) {
            return;
        }
        ViewGroup row = (ViewGroup) tray.getChildAt(0);
        if (row.getChildCount() == 0 || !(row.getChildAt(0) instanceof ViewGroup)) {
            return;
        }
        ViewGroup line = (ViewGroup) row.getChildAt(0);
        for (int i = 0; i < line.getChildCount(); i++) {
            View card = line.getChildAt(i);
            View box = card instanceof ViewGroup && ((ViewGroup) card).getChildCount() > 0
                    ? ((ViewGroup) card).getChildAt(0) : card;
            boolean on = pictureAt != 0 && Long.valueOf(pictureAt).equals(card.getTag());
            GradientDrawable ring = null;
            if (on) {
                ring = new GradientDrawable();
                ring.setCornerRadius(dp(12));
                ring.setStroke(dp(2.5f), Look.accent(this));
            }
            box.setForeground(ring);
        }
    }

    /** Android 13 and later: the back gesture closes the picture before it leaves the chat. */
    private void holdBack(boolean on) {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            return; // onBackPressed does it
        }
        android.window.OnBackInvokedDispatcher back = getOnBackInvokedDispatcher();
        if (on && pictureBack == null) {
            android.window.OnBackInvokedCallback close = this::closePicture;
            pictureBack = close;
            back.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, close);
        } else if (!on && pictureBack != null) {
            back.unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) pictureBack);
            pictureBack = null;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (picture != null && picture.getVisibility() == View.VISIBLE) {
            closePicture();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (picturePull != null && picturePull.onTouch(ev, // swipe down to close it, as in the viewer
                () -> picture.getVisibility() == View.VISIBLE && !pictureView.zoomed()
                        && !MiniPlayer.isUnder(this, ev.getRawX(), ev.getRawY()),
                cancel -> OrbActivity.super.dispatchTouchEvent(cancel))) {
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    /** The ✕ asks once more: a tap by mistake costs nothing. */
    private void confirmRemove(JSONObject m) {
        String kind = m.optString("kind");
        String mime = m.optString("mime");
        String what = "voice".equals(kind) ? "this voice message" : "text".equals(kind) ? "this message"
                : mime.startsWith("image/") ? "this photo" : mime.startsWith("video/") ? "this video" : "this file";
        String detail = "voice".equals(kind) || "text".equals(kind) ? m.optString("text") : m.optString("name");
        new android.app.AlertDialog.Builder(this)
                .setTitle("Remove " + what + "?")
                .setMessage(detail.length() > 160 ? detail.substring(0, 160) + "…" : detail)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (d, w) -> removeQueued(m))
                .show();
    }

    private void removeQueued(JSONObject m) {
        android.content.Context app = getApplicationContext();
        String orbId = id;
        long at = m.optLong("at") - Api.skew; // as Sent keeps it, on the phone's clock
        Tasks.run(SENDS, () -> {
            String result;
            try {
                result = Api.post(app, "/api/orbs/" + Api.enc(orbId) + "/queued/" + Api.enc(m.optString("noteId"))
                        + "/remove", "{}".getBytes(StandardCharsets.UTF_8), "application/json", 20_000).optString("result");
            } catch (Exception e) {
                result = "";
            }
            boolean gone = "removed".equals(result) || "gone".equals(result);
            if (gone) {
                Sent.update(app, orbId, at, null, "removed"); // out of the queue, and of the chat
            }
            ui.post(() -> {
                if (!gone) {
                    toast("Laptop unreachable");
                }
                shown = "";
                trayShown = "";
                redraw();
            });
        });
    }

    private static final int WAITING = -2; // not gone yet: it waits for your next prompt
    private static final int UNKNOWN = -1; // kept where it was sent

    /** A note kept while it worked, or a file or photo: it goes with your next prompt, not on its own. */
    private static boolean goesWithPrompt(JSONObject m) {
        String r = m.optString("result");
        return "note".equals(r) || "attached".equals(r) || r.isEmpty() && m.optBoolean("queued")
                && System.currentTimeMillis() - m.optLong("at") < 10 * 60_000; // on its way to the queue
    }

    /**
     * Something queued the orb list can't count yet (on its way, or answered after the list was
     * asked for): it stays in the tray rather than dropping into the chat for a moment.
     */
    private boolean newerThanList(JSONObject m) {
        return m.optString("result").isEmpty() || m.optLong("doneAt") >= orbAskedAt;
    }

    /**
     * The turn whose prompt took this note along: the first prompt you sent after it. {@code turn}
     * is the answer it was sent before; sent while that turn worked, it went with a later prompt.
     */
    private int carrier(int turn, long at, boolean busy, long nowPromptAt) {
        for (int i = turn; i < history.length(); i++) {
            JSONObject e = history.optJSONObject(i);
            if (e == null) {
                continue;
            }
            long promptAt = e.optLong("promptAt");
            if (promptAt <= 0) {
                if (i == turn && !e.optString("prompt").isEmpty()) {
                    return UNKNOWN; // a prompt from before its time was kept: left where it was sent
                }
                continue; // a turn you didn't start (a task, a timer)
            }
            if (promptAt > at) {
                return i;
            }
        }
        if (busy && !orb.lastPrompt.isEmpty() && nowPromptAt > at) {
            return history.length(); // the turn under way
        }
        return WAITING;
    }

    /** One message of yours in the chat, with when it was sent. */
    private static final class Item {
        final long at;
        final View view;

        Item(long at, View view) {
            this.at = at;
            this.view = view;
        }
    }

    /**
     * Your messages of one exchange, in time order, and the prompt the computer got among them:
     * one of yours when it is that prompt, else the prompt as text, where it came in time.
     */
    private List<Item> turnItems(List<JSONObject> turn, String prompt, long promptAt, JSONObject voice) {
        List<Item> out = new ArrayList<>();
        JSONObject same = null;
        for (JSONObject m : turn) {
            if (same == null && !prompt.isEmpty() && Sent.delivered(m) && isPrompt(m, prompt)) {
                same = m;
            }
        }
        boolean drawn = prompt.isEmpty() || same != null;
        if (!drawn) { // several short messages to a sleeping orb went as one prompt, joined
            StringBuilder joined = new StringBuilder();
            for (JSONObject m : turn) {
                if (Sent.delivered(m) && !goesWithPrompt(m) && !m.optString("text").isEmpty()) {
                    joined.append(' ').append(m.optString("text"));
                }
            }
            drawn = joined.length() > 0 && squash(joined.toString()).equals(squash(prompt));
        }
        List<JSONObject> cards = new ArrayList<>(); // queued things in a row, until the next message
        for (JSONObject m : turn) {
            if (!drawn && promptAt > 0 && m.optLong("at") > promptAt) {
                boolean withCards = flushCards(cards, out, promptAt);
                out.add(new Item(promptAt, closeUnder(withCards, promptView(prompt, promptAt, voice))));
                drawn = true;
            }
            if (goesWithPrompt(m)) {
                cards.add(m);
                continue;
            }
            boolean withCards = flushCards(cards, out, m.optLong("at"));
            out.add(new Item(m.optLong("at"), closeUnder(withCards, mineView(m))));
        }
        boolean withCards = flushCards(cards, out, !drawn && promptAt > 0 ? promptAt : -1);
        if (!drawn) { // with no time known, right after your messages, before what it sent
            out.add(new Item(promptAt > 0 ? promptAt : out.isEmpty() ? 0 : out.get(out.size() - 1).at,
                    closeUnder(withCards, promptView(prompt, promptAt, voice))));
        }
        return out;
    }

    /**
     * Queued things that went together: one row of cards, at your side, right before the message
     * they went with (at: its time, so what the orb sent meanwhile shows above them), or -1.
     */
    private boolean flushCards(List<JSONObject> cards, List<Item> out, long at) {
        if (cards.isEmpty()) {
            return false;
        }
        View box = Cards.bag(this, new ArrayList<>(cards), this::tapOn); // a few loose at your side, many in a frame
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.setLayoutParams(lp);
        wavesIn(box, answerWaves); // no time of its own: the message it went with has it
        out.add(new Item(at >= 0 ? at : cards.get(cards.size() - 1).optLong("at"), box));
        cards.clear();
        return true;
    }

    /** The message right under the cards that went with it: close to them, as one. */
    private View closeUnder(boolean cardsAbove, View message) {
        if (cardsAbove && message.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) message.getLayoutParams()).topMargin = dp(4);
        }
        return message;
    }

    /** The voice cards' waves in a row: they colour as they play, as the bubbles' do. */
    private static void wavesIn(View view, List<WaveView> into) {
        if (view instanceof WaveView) {
            into.add((WaveView) view);
        } else if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                wavesIn(group.getChildAt(i), into);
            }
        }
    }

    /** Files the orb sent one after the other: one row of cards, at its side. */
    private View artifactRow(List<Artifact> files) {
        List<View> views = new ArrayList<>();
        List<Artifact> sent = new ArrayList<>(artifacts);
        java.util.Collections.reverse(sent);
        for (Artifact a : files) {
            if (orb != null) {
                System.arraycopy(orb.colors, 0, a.colors, 0, 4);
            }
            views.add(Cards.artifact(this, a, io, ui, v -> ArtifactActivity.open(this, a, sent)));
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.setLayoutParams(lp);
        box.addView(Cards.row(this, views, false));
        TextView time = timeOf(files.get(files.size() - 1).at);
        time.setGravity(Gravity.START);
        time.setPadding(dp(14), dp(4), 0, 0);
        box.addView(time);
        return box;
    }

    /**
     * Your messages and the files it sent up to {@code end}, together in time order: a file it
     * sent before you spoke shows before your message, like any message would.
     */
    private int place(List<Item> items, List<Artifact> files, int fileAt, long end) {
        for (Item item : items) {
            List<Artifact> together = new ArrayList<>(); // its files in a row, before your next message
            while (fileAt < files.size() && files.get(fileAt).at <= end && files.get(fileAt).at < item.at) {
                together.add(files.get(fileAt++));
            }
            if (!together.isEmpty()) {
                thread.addView(artifactRow(together));
            }
            thread.addView(item.view);
        }
        List<Artifact> together = new ArrayList<>();
        while (fileAt < files.size() && files.get(fileAt).at <= end) {
            together.add(files.get(fileAt++));
        }
        if (!together.isEmpty()) {
            thread.addView(artifactRow(together));
        }
        return fileAt;
    }

    private static String squash(String text) {
        return text.replaceAll("\\s+", " ").trim();
    }

    /** This message is the prompt: the same words (with notes or files before them, or cut short). */
    private static boolean isPrompt(JSONObject m, String prompt) {
        String words = squash(m.optString("text"));
        if (words.isEmpty() || "photo".equals(m.optString("kind"))) {
            return false;
        }
        String p = squash(prompt);
        return p.equals(words) || (words.length() >= 20 && p.contains(words))
                || (p.length() >= 500 && words.startsWith(p)); // prompts were kept cut short before 0.32
    }

    private View mineView(JSONObject m) {
        if ("voice".equals(m.optString("kind"))) {
            return voiceBubble(m);
        }
        String kind = m.optString("kind");
        if ("photo".equals(kind) || "file".equals(kind)) {
            LinearLayout box = rightBox();
            List<View> one = new ArrayList<>();
            one.add(Cards.sent(this, m, null, tapOn(m)));
            box.addView(Cards.row(this, one, true));
            String status = status(m);
            box.addView(status.isEmpty() ? footer(timeOf(m.optLong("at"))) : statusLine(status));
            return box;
        }
        String words = m.optString("text");
        String status = status(m);
        LinearLayout box = rightBox();
        View bubble = bubbleMine(words);
        ((LinearLayout.LayoutParams) bubble.getLayoutParams()).topMargin = 0;
        box.addView(bubble);
        if (!status.isEmpty()) {
            box.addView(retryable(statusLine(status), m)); // "Sending…" or what went wrong, in place of the time
        } else {
            box.addView(footer(timeOf(m.optLong("at"))));
        }
        return box;
    }

    /**
     * A prompt from the laptop, with when it came: typed, a text bubble; dictated, a voice message as the ones
     * recorded here, its recording fetched when first played (Bastien, 27/12/2026).
     */
    private View promptView(String prompt, long promptAt, JSONObject voice) {
        String said = voice == null ? "" : voice.optString("promptVoice");
        if (!said.isEmpty()) {
            try {
                String file = Voices.saidFile(this, id, said).getPath();
                saidSources.put(file, said);
                long at = promptAt > 0 ? promptAt : Long.parseLong(said.split("-")[0]);
                JSONObject m = new JSONObject().put("kind", "voice").put("file", file).put("text", prompt)
                        .put("ms", voice.optLong("promptMs")).put("at", at).put("result", "sent");
                if (voice.optJSONArray("promptPeaks") != null) {
                    m.put("peaks", voice.optJSONArray("promptPeaks"));
                }
                return voiceBubble(m);
            } catch (Exception ignored) {
                // drawn as text below
            }
        }
        LinearLayout box = rightBox();
        View bubble = bubbleMine(prompt);
        ((LinearLayout.LayoutParams) bubble.getLayoutParams()).topMargin = 0;
        box.addView(bubble);
        if (promptAt > 0) {
            box.addView(footer(timeOf(promptAt)));
        }
        return box;
    }

    /** The line under a message of yours: its links, then its time, at the right. */
    private LinearLayout footer(View... parts) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        for (View part : parts) {
            row.addView(part);
        }
        return row;
    }

    private TextView timeOf(long atMs) {
        TextView t = small(new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(atMs)), Gravity.END);
        t.setTextColor(themed(R.attr.oFaint));
        return t;
    }

    /**
     * What became of a message, under it: nothing once it went. "Waking it on the laptop" only while
     * that is still true: the orb sleeps or wakes, and nothing has answered since (20/12/2026: it
     * stayed under the message after the orb was back and had answered).
     */
    private String status(JSONObject m) {
        if ("waking".equals(m.optString("result"))) {
            return ""; // the header says "Waking on the laptop…" while it wakes
        }
        return statusOf(m);
    }

    private static String statusOf(JSONObject m) {
        switch (m.optString("result")) {
            case "":
                return "Sending…";
            case "sent":
                return "";
            case "note": // said once for all of them, below them while they wait
            case "attached":
                return "";
            case "waking":
                return Api.WAKING;
            default:
                return m.optString("result");
        }
    }

    private LinearLayout rightBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.setLayoutParams(lp);
        return box;
    }

    /** A voice message: play it again, its shape, its length, then the words understood. */
    private View voiceBubble(JSONObject m) {
        LinearLayout box = rightBox();
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackgroundResource(R.drawable.bg_bubble_me);
        pill.setPadding(dp(6), dp(6), dp(14), dp(6));
        String file = m.optString("file");
        TextView play = new TextView(this);
        String clipKey = "clip:" + file;
        play.setText(clipKey.equals(audio.playing()) ? PAUSE : "▶");
        play.setTag(clipKey);
        playButtons.add(play);
        play.setTextSize(18);
        play.setTextColor(Look.accent(this));
        play.setGravity(Gravity.CENTER);
        play.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        WaveView wave = new WaveView(this);
        JSONArray p = m.optJSONArray("peaks");
        int[] peaks = new int[p == null ? 0 : p.length()];
        for (int i = 0; i < peaks.length; i++) {
            peaks[i] = p.optInt(i);
        }
        wave.set(peaks, Look.accent(this), Look.restBars(this), Look.color(this, R.attr.oDot));
        wave.setLayoutParams(new LinearLayout.LayoutParams(dp(150), dp(30)));
        wave.setTag(clipKey);
        wave.setOnSeek(f -> { // touched or dragged: from there
            if (clipKey.equals(audio.current())) {
                Audio.seek(f);
            } else {
                playClip(file, f);
            }
        });
        answerWaves.add(wave);
        TextView length = new TextView(this);
        long s = Math.round(m.optLong("ms") / 1000.0);
        length.setText(String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60));
        length.setTextColor(themed(R.attr.oSoft));
        length.setTextSize(13);
        length.setPadding(dp(10), 0, 0, 0);
        pill.addView(play);
        pill.addView(wave);
        pill.addView(length);
        pill.addView(speedPill(clipKey, length));
        pill.setOnClickListener(v -> playClip(file, 0f));
        box.addView(pill, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        String words = m.optString("text");
        long at = m.optLong("at");
        LinearLayout foot = footer();
        if (!words.isEmpty()) {
            // the words stay folded: on demand only (the agent asks when a transcription looks wrong;
            // the owner, 20/12/2026: "I don't want to see the transcript")
            boolean fresh = false;
            if (fresh || unfolded.contains(at)) {
                TextView said = small("“" + words + "”", Gravity.END);
                said.setTextIsSelectable(!fresh);
                if (!fresh) {
                    said.setOnClickListener(v -> {
                        unfolded.remove(at);
                        redraw();
                    });
                }
                box.addView(said);
            } else {
                TextView show = small("Show transcript", Gravity.END);
                show.setTextColor(Look.accent(this));
                show.setOnClickListener(v -> {
                    unfolded.add(at);
                    redraw();
                });
                foot.addView(show);
            }
        }
        String status = status(m);
        if (!status.isEmpty()) {
            box.addView(retryable(statusLine(status), m)); // "Sending…" or what went wrong, in place of the time
        } else {
            TextView time = timeOf(at);
            time.setPadding(dp(14), time.getPaddingTop(), dp(6), 0);
            foot.addView(time);
        }
        if (foot.getChildCount() > 0) {
            box.addView(foot);
        }
        return box;
    }

    /** What went wrong under a message that can go again: a tap sends it again, as it was meant. */
    private TextView retryable(TextView line, JSONObject m) {
        if (!Resend.can(m)) {
            return line;
        }
        line.setOnClickListener(v -> {
            if (text.getText().toString().trim().equals(m.optString("text").trim())) {
                text.setText(""); // it was put back in the box when it failed: it goes now, not twice
            }
            try {
                JSONObject kept = new JSONObject(m.toString());
                kept.put("at", m.optLong("at") - Api.skew); // as Sent keeps it, on the phone's clock
                Resend.send(this, id, kept, () -> {
                    shown = "";
                    redraw();
                });
            } catch (Exception ignored) {
                // left as it is
            }
        });
        return line;
    }

    /** Under a message of yours: "Sending…", or what went wrong, in red. */
    private TextView statusLine(String status) {
        TextView t = small(status, Gravity.END);
        if (!"Sending…".equals(status)) {
            t.setTextColor(themed(R.attr.oCoralText));
        }
        return t;
    }

    private TextView small(String words, int gravity) {
        TextView t = new TextView(this);
        t.setText(words);
        t.setTextColor(themed(R.attr.oSoft));
        t.setTextSize(13);
        t.setGravity(gravity);
        t.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.8));
        t.setPadding(dp(6), dp(4), dp(6), 0);
        t.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return t;
    }

    private TextView bubbleText(String words, int color) {
        TextView t = new TextView(this);
        t.setText(words);
        t.setTextColor(color);
        t.setTextSize(15);
        t.setLineSpacing(0, 1.12f);
        t.setTextIsSelectable(true);
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        return t;
    }

    private View bubbleMine(String words) {
        TextView t = bubbleText(words, themed(R.attr.oText));
        t.setBackgroundResource(R.drawable.bg_bubble_me);
        t.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.END;
        lp.topMargin = dp(12);
        t.setLayoutParams(lp);
        return t;
    }

    private View note(String words) {
        TextView t = new TextView(this);
        t.setText(words);
        t.setTextColor(themed(R.attr.oSoft));
        t.setTypeface(Typeface.DEFAULT, Typeface.ITALIC);
        t.setTextSize(14);
        t.setPadding(dp(6), dp(12), dp(6), dp(4));
        return t;
    }

    /** A file the orb sent: its preview, name and caption; a tap opens it. */
    private View artifactCard(Artifact a) {
        if (orb != null) {
            System.arraycopy(orb.colors, 0, a.colors, 0, 4);
        }
        LinearLayout card = new LinearLayout(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackgroundResource(R.drawable.bg_bubble_orb);
        card.setPadding(dp(8), dp(8), dp(14), dp(8));
        card.addView(ArtifactsActivity.preview(this, a, dp(64), io, ui), new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(dp(12), 0, 0, 0);
        TextView name = new TextView(this);
        name.setText(a.name);
        name.setTextColor(themed(R.attr.oText));
        name.setTextSize(15);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine();
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        words.addView(name);
        if (!a.caption.isEmpty()) {
            TextView caption = new TextView(this);
            caption.setText(a.caption);
            caption.setTextColor(themed(R.attr.oSoft));
            caption.setTextSize(13);
            caption.setMaxLines(3);
            words.addView(caption);
        }
        TextView meta = new TextView(this);
        meta.setText(new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(a.at)));
        meta.setTextColor(themed(R.attr.oFaint));
        meta.setTextSize(12);
        words.addView(meta);
        card.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        card.setOnClickListener(v -> { // the orb's files, oldest first, as the chat shows them
            List<Artifact> sent = new ArrayList<>(artifacts);
            java.util.Collections.reverse(sent);
            ArtifactActivity.open(this, a, sent);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) (getResources().getDisplayMetrics().widthPixels * 0.8),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.gravity = Gravity.START;
        card.setLayoutParams(lp);
        return card;
    }

    /**
     * While it works, as Claude Code shows it: its whole task list, ✓ on the steps done, a spinner on
     * the one under way (with what it last did under it), the rest still to come. Without a task list:
     * a spinner and what it last did.
     */
    private View workingRow() {
        workBox = new LinearLayout(this);
        workBox.setOrientation(LinearLayout.VERTICAL);
        workBox.setPadding(dp(6), dp(10), dp(6), dp(4));
        workShown = "";
        updateWorking();
        return workBox;
    }

    /** The steps again, only when they changed (the spinner keeps turning otherwise). */
    private void updateWorking() {
        if (workBox == null || orb == null) {
            return;
        }
        String shown = String.join("\u0001", orb.planText) + "|" + String.join(",", orb.planState)
                + "|" + orb.step + "|" + orb.action;
        if (shown.equals(workShown)) {
            return;
        }
        workShown = shown;
        workBox.removeAllViews();
        if (orb.planText.length == 0) {
            if (!orb.step.isEmpty()) {  // a laptop that sends only the current step
                workBox.addView(stepLine(orb.step, "now", orb.action));
            } else {
                workBox.addView(stepLine(orb.action.isEmpty() ? "Working…" : orb.action, "now", ""));
            }
            return;
        }
        boolean now = false;
        for (int k = 0; k < orb.planText.length; k++) {
            String state = k < orb.planState.length ? orb.planState[k] : "todo";
            now |= "now".equals(state);
            workBox.addView(stepLine(orb.planText[k], state, "now".equals(state) ? orb.action : ""));
        }
        if (!now) { // all done, or none started yet: what it does meanwhile
            workBox.addView(stepLine(orb.action.isEmpty() ? "Working…" : orb.action, "now", ""));
        }
    }

    private View stepLine(String text, String state, String action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(4), 0, dp(4));
        View mark;
        if ("now".equals(state)) {
            ProgressBar spin = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
            spin.setIndeterminate(true);
            spin.setIndeterminateTintList(ColorStateList.valueOf(Look.accent(this)));
            mark = spin;
        } else { // done: a small filled dot; to come: an empty ring (the one under way turns)
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            if ("done".equals(state)) {
                dot.setColor(Look.accent(this));
            } else {
                dot.setStroke(Math.max(2, dp(1.5f)), themed(R.attr.oFaint));
            }
            View sign = new View(this);
            sign.setBackground(new android.graphics.drawable.InsetDrawable(dot, dp(4.5f)));
            mark = sign;
        }
        LinearLayout.LayoutParams markAt = new LinearLayout.LayoutParams(dp(18), dp(18));
        markAt.topMargin = dp(1);
        row.addView(mark, markAt);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(dp(12), 0, dp(6), 0);
        TextView name = new TextView(this);
        name.setText(text);
        name.setTextSize(14);
        name.setTextColor(themed("now".equals(state) ? R.attr.oText : "done".equals(state) ? R.attr.oFaint : R.attr.oSoft));
        words.addView(name);
        if (!action.isEmpty()) {
            TextView doing = new TextView(this);
            doing.setText(action);
            doing.setTextSize(13);
            doing.setTextColor(themed(R.attr.oFaint));
            doing.setSingleLine();
            doing.setEllipsize(android.text.TextUtils.TruncateAt.END);
            words.addView(doing);
        }
        row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    /**
     * The orb's answer, as a voice message: ▶, its wave and length (a tap plays it, again: stop;
     * holding it opens it to read). Under it: Show transcript (the spoken words), Full answer
     * (the written reply, full screen) and the time.
     */
    private View answer(String entry, String spoken, String reply, long at, JSONObject shape) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams( // the links under it may be wider than the bubble
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.gravity = Gravity.START;
        box.setLayoutParams(lp);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackgroundResource(R.drawable.bg_bubble_orb);
        pill.setPadding(dp(6), dp(6), dp(14), dp(6));
        int ink = Look.accent(this);
        TextView play = new TextView(this);
        boolean latest = entry == null
                || (entry.equals(latestEntry()) && orb != null && !"waiting".equals(orb.state)); // a question: its own bubble
        boolean viaOrb = latest && orb != null && !orb.voice.isEmpty(); // played as the orb's answer
        String key = viaOrb ? id : playKey(entry);
        play.setText(key.equals(audio.playing()) ? PAUSE : "▶");
        play.setTag(key);
        play.setTextSize(18);
        play.setGravity(Gravity.CENTER);
        play.setTextColor(ink);
        play.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        playButtons.add(play);
        WaveView wave = new WaveView(this);
        JSONArray p = shape == null ? null : shape.optJSONArray("peaks");
        wave.set(p != null && p.length() > 0 ? ints(p) : wordWave(spoken),
                orb != null ? Look.waveColor(this, orb.colors) : ink, Look.restBars(this), Look.color(this, R.attr.oDot)); // the agent's own colour
        wave.setLayoutParams(new LinearLayout.LayoutParams(dp(150), dp(30)));
        wave.setTag(key);
        answerWaves.add(wave);
        pill.addView(play);
        pill.addView(wave);
        long ms = shape == null ? 0 : shape.optLong("voiceMs");
        TextView length = null;
        if (ms > 0) { // known once its voice is made
            length = new TextView(this);
            long sec = Math.round(ms / 1000.0);
            length.setText(String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60));
            length.setTextColor(themed(R.attr.oSoft));
            length.setTextSize(13);
            length.setPadding(dp(10), 0, 0, 0);
            pill.addView(length);
        }
        pill.addView(speedPill(key, length));
        Runnable start = () -> {
            audio.then(id, viaOrb ? new ArrayList<>() : following(entry)); // then the answers right after it
            if (viaOrb) {
                hearLatest(orb);
            } else {
                audio.play(id, entry, orb != null ? orb.title : "", orb != null ? orb.colors : null);
            }
        };
        View.OnClickListener hear = v -> { // a tap: its voice; again: pause, then on from there
            if (same(key, audio.current())) {
                if (audio.paused()) {
                    audio.resume();
                } else {
                    audio.pause();
                }
            } else {
                start.run();
            }
        };
        wave.setOnSeek(f -> { // touched or dragged: from there
            if (same(key, audio.current())) {
                audio.seek(f);
            } else {
                audio.startAt(key, f);
                start.run();
            }
        });
        View.OnClickListener read = v -> AnswerActivity.open(this, id, viaOrb ? null : entry,
                orb != null ? orb.title : "", orb != null ? orb.colors : null, orb != null ? orb.theme : "clouds", spoken,
                reply == null ? "" : reply, at,
                viaOrb ? orb.voice : null);
        pill.setOnClickListener(hear);
        pill.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            read.onClick(v);
            return true;
        });
        box.addView(pill, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        String fold = entry == null ? "" : entry;
        boolean open = transcripts.contains(fold);
        if (open && !spoken.trim().isEmpty()) {
            TextView said = small(spoken, Gravity.START);
            said.setTextColor(themed(R.attr.oText));
            said.setTextSize(14);
            said.setPadding(dp(8), dp(6), dp(8), 0);
            said.setTextIsSelectable(true);
            said.setOnClickListener(v -> { // a tap folds it again, as on your own voice messages
                transcripts.remove(fold);
                redraw();
            });
            box.addView(said);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(6), dp(2), 0, 0);
        if (!spoken.trim().isEmpty()) {
            TextView words = link(open ? "Hide transcript" : "Show transcript");
            words.setOnClickListener(v -> {
                if (!transcripts.remove(fold)) {
                    transcripts.add(fold);
                }
                redraw();
            });
            row.addView(words);
        }
        boolean longer = reply != null && !reply.trim().isEmpty() && !reply.trim().equals(spoken.trim());
        if (longer) {
            TextView full = link("Full answer");
            full.setOnClickListener(read);
            row.addView(full);
        }
        if (at > 0) {
            TextView time = link(new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(at * 1000)));
            time.setTextColor(themed(R.attr.oFaint));
            row.addView(time);
        }
        if (row.getChildCount() > 0) {
            box.addView(row);
        }
        return box;
    }

    private static int[] ints(JSONArray a) {
        int[] out = new int[a.length()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.optInt(i);
        }
        return out;
    }

    /** Until its voice is made, a wave in the rhythm of its words. */
    private static int[] wordWave(String words) {
        String[] w = words.trim().isEmpty() ? new String[] {""} : words.trim().split("\\s+");
        int[] out = new int[36];
        for (int i = 0; i < out.length; i++) {
            String word = w[Math.min(w.length - 1, i * w.length / out.length)];
            out[i] = 25 + Math.min(60, word.length() * 9) - (i % 3) * 6;
        }
        return out;
    }

    /** The orb's newest answer, as its play button plays it. */
    private void hearLatest(Orb o) {
        String last = latestEntry();
        if (last != null) {
            Audio.markPlayed(this, id + "#" + last); // heard: it won't play again after an older one
        }
        if (last != null && Voices.ready(this, o) == null && Voices.entryFile(this, id, last).exists()) {
            audio.play(id, last, o.title, o.colors); // fetched ahead as an entry: at once, offline too
            return;
        }
        audio.play(o); // its voice may be on the phone already: at once
    }

    /** Opened from its notification: the answer it announced (or its question) plays, as a tap on it would. */
    private void hearOnArrival(Orb o) {
        if (isFinishing() || audio.recording() != null || audio.playing() != null) {
            return; // already talking or listening: nothing over it
        }
        audio.then(id, new ArrayList<>());
        if ("new".equals(o.state)) {
            hearLatest(o);
        } else {
            audio.play(o); // a question: its voice
        }
    }

    private String latestEntry() {
        JSONObject last = history.length() == 0 ? null : history.optJSONObject(history.length() - 1);
        return last == null ? null : last.optString("id");
    }

    private String playKey(String entry) {
        return entry == null ? id : id + "#" + entry;
    }

    private TextView link(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(Look.accent(this));
        t.setPadding(dp(4), dp(6), dp(14), dp(6));
        return t;
    }

    /** Each message's ▶: ❚❚ while it plays, … while its voice comes from the laptop. */
    /**
     * This bubble is what plays: its own key, or the latest answer's other key (it plays as the orb's
     * answer from its bubble, as an entry of the history when it follows an older one).
     */
    private boolean same(Object tag, String key) {
        if (key == null || tag == null) {
            return false;
        }
        String latest = latestEntry();
        return key.equals(tag) || (latest != null && (id.equals(tag) && key.equals(id + "#" + latest)
                || id.equals(key) && tag.equals(id + "#" + latest)));
    }

    /** The speed (1×, 1.5×, 2×), as in WhatsApp: in the length's place while this voice plays or is paused; a tap, the next one. */
    private TextView speedPill(String key, TextView length) {
        TextView s = new TextView(this);
        s.setText(Audio.speedLabel(this));
        s.setTag(key);
        s.setTextSize(12);
        s.setTypeface(Typeface.DEFAULT_BOLD);
        s.setTextColor(0xFFFFFFFF);
        s.setGravity(Gravity.CENTER);
        s.setPadding(dp(8), dp(2), dp(8), dp(2));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(10));
        shape.setColor(themed(R.attr.oFaint));
        s.setBackground(shape);
        s.setVisibility(View.GONE);
        s.setOnClickListener(v -> {
            Audio.nextSpeed(this);
            showSpeeds();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(10));
        s.setLayoutParams(lp);
        speedPills.add(new View[]{s, length});
        return s;
    }

    private void showSpeeds() {
        String current = audio.current();
        String label = Audio.speedLabel(this);
        for (View[] p : speedPills) {
            TextView pill = (TextView) p[0];
            boolean on = same(pill.getTag(), current);
            if (on != (pill.getVisibility() == View.VISIBLE)) {
                pill.setVisibility(on ? View.VISIBLE : View.GONE);
                if (p[1] != null) {
                    p[1].setVisibility(on ? View.GONE : View.VISIBLE);
                }
            }
            if (on && !label.contentEquals(pill.getText())) {
                pill.setText(label);
            }
        }
    }

    private void markPlaying() {
        String playing = audio.playing();
        String fetching = audio.fetching();
        for (TextView play : playButtons) {
            Object key = play.getTag();
            String mark = same(key, fetching) ? "…" : same(key, playing) ? PAUSE : "▶";
            if (!mark.contentEquals(play.getText())) {
                play.setText(mark);
            }
        }
    }

    /**
     * The answers right after this one, with nothing of yours between them and not heard yet on this
     * phone: they play one after the other, as consecutive voice messages do in WhatsApp.
     */
    private List<String> following(String entry) {
        List<String> out = new ArrayList<>();
        boolean after = false;
        for (int i = 0; i < history.length(); i++) {
            JSONObject e = history.optJSONObject(i);
            if (e == null) {
                continue;
            }
            if (after) {
                if (!e.optString("prompt").isEmpty() || Audio.played(this, id + "#" + e.optString("id"))) {
                    break;
                }
                out.add(e.optString("id"));
            } else if (e.optString("id").equals(entry)) {
                after = true;
            }
        }
        return out;
    }

    // hearing your own voice message again -------------------------------------------------------
    private void playClip(String file, float from) {
        String said = saidSources.get(file);
        if (said != null && !new File(file).exists()) { // dictated on the laptop: its recording comes first
            String path = "/api/orbs/" + Api.enc(id) + "/said/" + Api.enc(said) + "/audio";
            android.content.Context c = getApplicationContext();
            io.execute(() -> {
                try {
                    Api.Reply reply = Api.call(c, "GET", path, null, null, 30_000);
                    if (reply.status == 200) {
                        Voices.keep(new File(file), reply.body);
                    }
                } catch (Exception ignored) {
                    // the player says it isn't here
                }
                ui.post(() -> audio.playClip(file, from, id, orb != null ? orb.title : "", orb != null ? orb.colors : null));
            });
            return;
        }
        audio.playClip(file, from, id, orb != null ? orb.title : "", orb != null ? orb.colors : null);
    }

    // live: the recording bar, the orb ---------------------------------------------------------------
    private void tick() {
        if (!resumed) {
            return;
        }
        boolean talking = id.equals(audio.recording());
        audio.holdScreen();
        if (talking && recbar.getVisibility() != View.VISIBLE) { // started elsewhere, or before leaving the chat
            onRecord(id, true);
            lock(mic);
        } else if (!talking && recbar.getVisibility() == View.VISIBLE) { // sent or dropped elsewhere
            locked = false;
            queue.setVisibility(View.GONE);
            onRecord(id, false);
        }
        String playing = audio.playing();
        String current = audio.current(); // playing or paused
        float heard = Audio.progress();
        for (List<WaveView> waves : java.util.Arrays.asList(answerWaves, trayWaves)) {
            for (WaveView w : waves) {
                boolean on = same(w.getTag(), current);
                w.setProgress(on ? heard : 0f, on);
            }
        }
        markPlaying(); // it may have been paused or moved on from the bar, or by what follows
        showSpeeds();
        orbView.setLive(playing != null && playing.startsWith(id), talking,
                id.equals(audio.sending()) || (audio.fetching() != null && audio.fetching().startsWith(id)),
                talking ? audio.level() : 0);
        if (talking) {
            long s = audio.elapsedMs() / 1000;
            boolean blink = (System.currentTimeMillis() / 500) % 2 == 0;
            rec.setText(String.format(Locale.ROOT, "%s %d:%02d", blink ? "●" : "○", s / 60, s % 60));
        }
        ui.postDelayed(this::tick, 120);
    }

    @Override
    public void onPlay(String key, String what) {
        switch (what) {
            case "preparing": // its ▶ shows … meanwhile
            case "playing":
            case "stopped":
            case "paused":
                break;
            default:
                toast(what);
        }
        markPlaying();
    }

    @Override
    public void onRecord(String orbId, boolean on) {
        compose.setVisibility(on ? View.INVISIBLE : View.VISIBLE);
        recbar.setVisibility(on ? View.VISIBLE : View.GONE);
        mic.setBackgroundResource(on ? R.drawable.bg_mic_on : R.drawable.bg_mic);
        if (on) {
            slide.setText("‹ cancel  ↑ lock");
            slide.setVisibility(View.VISIBLE);
            cancel.setVisibility(View.GONE);
            queue.setVisibility(View.GONE);
        }
        wave.listenRecording(on); // the last seconds of your voice, sliding by: the mic hears you
        composeButtons();
    }

    @Override
    public void onSent(String orbId, String message, String words) {
        if (id.equals(orbId)) { // a voice message of this chat: now its words and what became of it
            shown = "";
            redraw();
            ui.postDelayed(() -> { // then the words fold away
                shown = "";
                redraw();
            }, WORDS_SHOWN_MS + 200);
        }
    }

    // typing and photos ------------------------------------------------------------------------------
    /** keep: queued, a note for the orb's next prompt rather than a prompt. */
    private void sendText(boolean keep) {
        String message = text.getText().toString().trim();
        if (message.isEmpty()) {
            return;
        }
        long at = System.currentTimeMillis();
        boolean note = keep || Orb.working(id);
        if (!note) {
            Audio.closeAnswered(id); // you replied: its answer is done with
        }
        try {
            Sent.remember(this, id, new JSONObject().put("at", at).put("kind", "text").put("text", message).put("result", "")
                    .put("queued", note)); // for the next prompt: its card, at once
        } catch (Exception ignored) {
            // shown when the answer comes
        }
        text.setText("");
        android.view.inputmethod.InputMethodManager keyboard = getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (keyboard != null) { // sent: the keyboard goes, the chat shows whole
            keyboard.hideSoftInputFromWindow(text.getWindowToken(), 0);
        }
        text.clearFocus();
        followSent();
        android.content.Context app = getApplicationContext();
        String orbId = id;
        Tasks.run(SENDS, () -> {
            String result;
            try {
                byte[] body = new JSONObject().put("text", message).put("note", keep).toString().getBytes(StandardCharsets.UTF_8);
                JSONObject reply = Api.postSure(app, "/api/orbs/" + Api.enc(orbId) + "/text", body, "application/json", 30_000);
                String r = reply.optString("result");
                result = "sent".equals(r) || "note".equals(r) || "waking".equals(r) ? r : Api.describe(reply);
                if (!reply.optString("noteId").isEmpty()) {
                    Sent.put(app, orbId, at, "noteId", reply.optString("noteId"));
                }
            } catch (Exception e) {
                result = "Not sent: laptop unreachable";
            }
            String done = result;
            Sent.update(app, orbId, at, null, done); // kept even if the chat closed meanwhile
            ui.post(() -> {
                if (!"sent".equals(done) && !"note".equals(done) && !"waking".equals(done)) {
                    if (text.getText().toString().trim().isEmpty()) {
                        text.setText(message); // not lost: back in the box (what went wrong shows under it)
                    }
                }
                shown = "";
                redraw();
            });
        });
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PICK_PHOTO || result != RESULT_OK || data == null) {
            return;
        }
        List<Uri> picked = new ArrayList<>();
        if (data.getClipData() != null) { // several at once
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                picked.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            picked.add(data.getData());
        }
        for (Uri uri : picked) {
            pick(uri);
        }
    }

    private void pick(Uri uri) {
        String type = getContentResolver().getType(uri);
        String mime = type == null ? "application/octet-stream" : type;
        String name = "file";
        long size = -1;
        try (android.database.Cursor cur = getContentResolver().query(uri, new String[]{
                android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                name = cur.isNull(0) ? name : cur.getString(0);
                size = cur.isNull(1) ? -1 : cur.getLong(1);
            }
        } catch (Exception ignored) {
            // its name stays "file"
        }
        if (size > 200L * 1024 * 1024) {
            toast("Too large: up to 200 MB");
            return;
        }
        sendFile(uri, name, mime, size);
    }

    /**
     * A photo, a video or any file, for the orb's next prompt: shown at once in the chat, sent as it
     * is read (copied first, so its length is known), kept even if the chat closes meanwhile.
     */
    private void sendFile(Uri uri, String name, String mime, long size) {
        long at = System.currentTimeMillis();
        boolean image = mime.startsWith("image/");
        try {
            Sent.remember(this, id, new JSONObject().put("at", at).put("kind", image ? "photo" : "file")
                    .put("name", name).put("mime", mime).put("size", Math.max(0, size)).put("result", "")
                    .put("queued", true)); // a file always waits for the next prompt: its card, at once
        } catch (Exception ignored) {
            // shown once sent
        }
        followSent();
        android.content.Context app = getApplicationContext();
        String orbId = id;
        Tasks.run(SENDS, () -> {
            String done;
            File copy = new File(app.getCacheDir(), "upload-" + at);
            try {
                try (InputStream in = app.getContentResolver().openInputStream(uri);
                     java.io.OutputStream out = new java.io.FileOutputStream(copy)) {
                    byte[] buffer = new byte[64 * 1024];
                    int n;
                    while (in != null && (n = in.read(buffer)) > 0) {
                        out.write(buffer, 0, n);
                    }
                }
                JSONObject extra = new JSONObject(); // its preview, kept: its card shows it, now and later
                String thumb = Cards.keepPreview(app, copy, mime, at, extra);
                if (!thumb.isEmpty()) {
                    Sent.put(app, orbId, at, "thumb", thumb);
                }
                if (extra.has("ms")) {
                    Sent.put(app, orbId, at, "ms", extra.optLong("ms"));
                }
                if (extra.has("view")) { // a tap on its card shows it full size
                    Sent.put(app, orbId, at, "view", extra.optString("view"));
                }
                if (extra.has("turned")) { // its previews stand upright already
                    Sent.put(app, orbId, at, "turned", extra.optInt("turned"));
                }
                ui.post(() -> {
                    shown = "";
                    redraw();
                });
                JSONObject reply = Api.uploadSure(app, "/api/orbs/" + Api.enc(orbId) + "/file?name=" + Api.enc(name),
                        copy, mime, 300_000); // a video's frames and words take the laptop a moment
                done = "attached".equals(reply.optString("result")) ? "attached"
                        : Api.describe(reply);
                if (!reply.optString("noteId").isEmpty()) {
                    Sent.put(app, orbId, at, "noteId", reply.optString("noteId")); // its ✕ removes it
                }
            } catch (Exception e) {
                done = "Not sent: laptop unreachable";
            } finally {
                copy.delete();
            }
            Sent.update(app, orbId, at, null, done); // kept even if the chat closed meanwhile
            String outcome = done;
            ui.post(() -> {
                shown = "";
                redraw();
            });
        });
    }

    /** Photos sent before 0.83 showed sideways: their previews are turned upright once, then the chat redraws. */
    private void turnOldPhotos() {
        android.content.Context app = getApplicationContext();
        String orbId = id;
        Tasks.run(TURNS, () -> { // its own worker: an unreachable laptop holds up nothing else
            if (Cards.turnOld(app, orbId)) {
                ui.post(() -> {
                    if (!isDestroyed() && orbId.equals(id)) {
                        shown = "";
                        redraw();
                    }
                });
            }
        });
    }

    /** A colour of the appearance in use (Look). */
    private int themed(int attr) {
        return Look.color(this, attr);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        Look.refresh(this, applied);
    }
}
