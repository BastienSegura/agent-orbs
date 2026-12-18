package dev.agentorbs.phone;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The orbs, one per line like the conversations of a chat app: each with its
 * last message and when it was last active. Tap one to open its chat; hold
 * it to talk at once (it turns coral; let go and keep talking, then tap it
 * to send), as on the computer. A white card at the bottom says what is
 * happening during a quick talk.
 */
public class MainActivity extends Activity implements Audio.Listener {
    private int applied; // the appearance this screen was drawn with
    static final String EXTRA_OPEN = "open"; // an orb whose chat opens at once (from a chat panel)
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Adapter adapter = new Adapter();
    private final Runnable hideCard = () -> this.card.setVisibility(View.GONE);
    private Audio audio;
    private ListView grid;
    private TextView status;
    private View card;
    private TextView cardTitle, cardStatus, cardText, cardCancel;
    private TextView update;
    private LiveWaveView cardWave;
    private boolean resumed;
    private int chain; // one polling loop at a time
    private String shownSig = "";
    private long sentAt; // the tap that sent is not also a tap to listen

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this); // the chosen appearance, before anything is drawn
        setContentView(R.layout.activity_main);
        audio = new Audio(this, this);
        status = findViewById(R.id.status);
        grid = findViewById(R.id.grid);
        grid.setAdapter(adapter);
        grid.setEmptyView(findViewById(R.id.empty));
        card = findViewById(R.id.card);
        cardTitle = findViewById(R.id.card_title);
        cardStatus = findViewById(R.id.card_status);
        cardText = findViewById(R.id.card_text);
        cardCancel = findViewById(R.id.card_cancel);
        cardCancel.setOnClickListener(v -> audio.stopRecord(false));
        cardWave = findViewById(R.id.card_wave);
        cardWave.setColor(getColor(R.color.coral_text));
        findViewById(R.id.settings).setOnClickListener(v -> settings());
        findViewById(R.id.artifacts).setOnClickListener(v -> ArtifactsActivity.open(this, null));
        update = findViewById(R.id.update);
        update.setOnClickListener(v -> Updater.update(this));
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        if (Api.base(this).isEmpty()) {
            settings();
        } else {
            WatchService.start(this);
        }
        openAsked(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openAsked(intent);
    }

    /** Opened from a chat panel's button: straight to that orb's chat, the list behind it. */
    private void openAsked(Intent intent) {
        String orbId = intent == null ? null : intent.getStringExtra(EXTRA_OPEN);
        if (orbId != null) {
            intent.removeExtra(EXTRA_OPEN);
            startActivity(new Intent(this, OrbActivity.class).putExtra(OrbActivity.EXTRA_ID, orbId));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Look.refresh(this, applied);
        resumed = true;
        shownSig = ""; // back from an orb's screen: its auto speak may have changed
        poll(++chain);
        tick();
        WatchService.appInFront(this, true);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(UpdatedReceiver.ID); // "Orbs updated": you're in it
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        WatchService.appInFront(this, false);
        // a recording goes on while you move around the app (a chat, an orb's profile, …)
    }

    @Override
    public void onBackPressed() {
        if (audio.recording() != null) {
            audio.stopRecord(false);
            return;
        }
        super.onBackPressed();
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
        audio.onPermission(code, results);
    }

    // the orbs, every two seconds while the app is in front -----------------------
    private void poll(int mine) {
        if (!resumed || mine != chain || Api.base(this).isEmpty()) {
            return;
        }
        Tasks.run(io, () -> {
            try {
                JSONObject reply = Api.orbs(this, null);
                List<Orb> orbs = Orb.parse(reply.getJSONArray("orbs"));
                String sig = reply.optString("sig", "");
                if (sig.isEmpty()) {
                    sig = reply.getJSONArray("orbs").toString(); // an older orb app: compare the list itself
                }
                String seen = sig;
                String newer = Updater.newer(this, reply);
                ui.post(() -> {
                    status.setText("connected");
                    update.setVisibility(newer == null ? View.GONE : View.VISIBLE);
                    update.setText("Version " + newer + " of Orbs is ready · tap to update");
                    if (!seen.equals(shownSig)) { // redrawn only when something changed
                        shownSig = seen;
                        adapter.set(orbs);
                    }
                    long newest = 0; // a dot on Artifacts while one came that wasn't looked at
                    for (Orb o : orbs) {
                        newest = Math.max(newest, o.artifact == null ? 0 : o.artifact.at);
                    }
                    findViewById(R.id.artifacts_new).setVisibility(
                            newest > Api.prefs(this).getLong("artifacts-seen", 0) ? View.VISIBLE : View.GONE);
                });
            } catch (Exception e) {
                ui.post(() -> status.setText("laptop unreachable"));
            }
            ui.postDelayed(() -> poll(mine), 2000);
        });
    }

    /** The live part: who speaks, who listens, the timer and the voice level. */
    private void tick() {
        if (!resumed) {
            return;
        }
        for (int i = 0; i < grid.getChildCount(); i++) {
            View cell = grid.getChildAt(i);
            Object id = cell.getTag();
            if (id instanceof String) {
                live(cell.findViewById(R.id.orb), (String) id);
            }
        }
        String talking = audio.recording();
        audio.holdScreen();
        if (talking != null && cardWave.getVisibility() != View.VISIBLE) { // started in a chat
            onRecord(talking, true);
        }
        if (talking != null) {
            long s = audio.elapsedMs() / 1000;
            cardStatus.setText(String.format(Locale.ROOT, "Listening · %d:%02d · tap the orb to send", s / 60, s % 60));
        }
        ui.postDelayed(this::tick, 120);
    }

    private void live(OrbView view, String id) {
        boolean busy = id.equals(audio.sending()) || id.equals(audio.fetching());
        view.setLive(id.equals(audio.playing()), id.equals(audio.recording()), busy,
                id.equals(audio.recording()) ? audio.level() : 0);
    }

    // gestures, as on the computer ------------------------------------------------
    private void tap(Orb orb) {
        if (SystemClock.elapsedRealtime() - sentAt < 800 || audio.recording() != null) {
            return;
        }
        if (orb.id.equals(audio.playing())) {
            audio.stopPlay();
            return;
        }
        if ("working".equals(orb.state)) { // like on the computer: a working orb has nothing new to say
            showCard(orb, "Working…", false, orb.lastPrompt, 4000);
            return;
        }
        audio.play(orb.id);
    }

    private void hold(Orb orb, View cell) {
        if (audio.recording() != null || audio.sending() != null) {
            return;
        }
        cell.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        audio.startRecord(orb.id);
    }

    private void tapWhileTalking(Orb orb) {
        if (orb.id.equals(audio.recording())) {
            sentAt = SystemClock.elapsedRealtime();
            audio.stopRecord(true, "tap");
        }
    }

    /** Today: the time; this week: the day; before: the date. */
    private static String when(long seconds) {
        if (seconds <= 0) {
            return "";
        }
        long ms = seconds * 1000;
        long age = System.currentTimeMillis() - ms;
        java.text.SimpleDateFormat format;
        if (android.text.format.DateUtils.isToday(ms)) {
            format = new java.text.SimpleDateFormat("HH:mm", Locale.ROOT);
        } else if (age < 6L * 24 * 3600 * 1000) {
            format = new java.text.SimpleDateFormat("EEE", Locale.ENGLISH);
        } else {
            format = new java.text.SimpleDateFormat("d MMM", Locale.ENGLISH);
        }
        return format.format(new java.util.Date(ms));
    }

    private void open(Orb orb) {
        if (audio.recording() == null) {
            startActivity(new Intent(this, OrbActivity.class).putExtra(OrbActivity.EXTRA_ID, orb.id));
        }
    }

    // the card ---------------------------------------------------------------------
    private Orb orb(String id) {
        Orb found = Orb.find(adapter.orbs, id);
        if (found == null) {
            found = new Orb();
            found.id = id;
        }
        return found;
    }

    private void showCard(Orb orb, String line, boolean coral, String text, long hideAfterMs) {
        ui.removeCallbacks(hideCard);
        card.setVisibility(View.VISIBLE);
        cardTitle.setText(orb.title);
        cardStatus.setText(line);
        cardStatus.setTextColor(getColor(coral ? R.color.coral_text : R.color.grey_text));
        cardText.setText(text);
        cardText.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
        cardCancel.setVisibility(orb.id.equals(audio.recording()) ? View.VISIBLE : View.GONE);
        if (hideAfterMs > 0) {
            ui.postDelayed(hideCard, hideAfterMs);
        }
    }

    @Override
    public void onPlay(String id, String what) {
        Orb orb = orb(id);
        switch (what) {
            case "preparing":
                showCard(orb, "Preparing the voice…", false, "", 0);
                break;
            case "playing":
                showCard(orb, "Speaking · tap the orb to stop", false, orb.summary, 0);
                break;
            case "stopped":
                ui.postDelayed(hideCard, 1200);
                break;
            default:
                showCard(orb, what, false, "", 3000);
        }
    }

    @Override
    public void onRecord(String id, boolean on) {
        cardWave.setVisibility(on ? View.VISIBLE : View.GONE);
        cardWave.listen(on ? () -> audio.level() : null);
        if (on) {
            Orb orb = orb(id);
            showCard(orb, "Listening · tap the orb to send", true,
                    orb.notes ? "It is working: what you say waits as a note for your next prompt." : "", 0);
        } else {
            cardCancel.setVisibility(View.GONE);
            cardStatus.setText("Reading it on the laptop…");
            cardStatus.setTextColor(getColor(R.color.grey_text));
        }
    }

    @Override
    public void onSent(String id, String message, String words) {
        showCard(orb(id), message, false, words == null || words.isEmpty() ? "" : "“" + words + "”", 5000);
    }

    // the computer's address --------------------------------------------------------
    private void settings() {
        EditText address = new EditText(this);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String base = Api.base(this);
        address.setText(base.isEmpty() ? "https://" : base);
        address.setSelection(address.getText().length());
        // the appearance: dark, light, or as the phone is set
        int now = java.util.Arrays.asList(Look.IDS).indexOf(Look.chosen(this));
        TextView look = new TextView(this);
        look.setText("Appearance · " + Look.NAMES[Math.max(0, now)]);
        look.setTextSize(15);
        look.setTextColor(themed(R.attr.oText));
        look.setGravity(android.view.Gravity.CENTER_VERTICAL);
        look.setBackgroundResource(R.drawable.bg_pill);
        float density = getResources().getDisplayMetrics().density;
        look.setPadding((int) (16 * density), 0, (int) (16 * density), 0);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding((int) (20 * density), 0, (int) (20 * density), 0);
        box.addView(address);
        android.widget.LinearLayout.LayoutParams lookLp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (int) (48 * density));
        lookLp.topMargin = (int) (16 * density);
        box.addView(look, lookLp);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("Settings")
                .setMessage("Orbs " + ((OrbsApp) getApplication()).version()
                        + "\n\nThe computer's address (its Tailscale address, like https://laptop.tail1234.ts.net):")
                .setView(box)
                .setNegativeButton("Update the app", (d, w) -> Updater.update(this))
                .setPositiveButton("Save", (d, w) -> {
                    Api.setBase(this, address.getText().toString());
                    shownSig = "";
                    WatchService.start(this);
                    poll(++chain);
                });
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && !power.isIgnoringBatteryOptimizations(getPackageName())) {
            dialog.setNeutralButton("Notifications in the background", (d, w) -> startActivity(
                    new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()))));
        }
        AlertDialog shown = dialog.show();
        look.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Appearance")
                .setSingleChoiceItems(Look.NAMES, Math.max(0, now), (d, which) -> {
                    Look.choose(this, Look.IDS[which]);
                    d.dismiss();
                    shown.dismiss();
                    recreate(); // drawn again in it; the other screens follow when they come back
                })
                .show());
    }

    // one cell per orb ----------------------------------------------------------------
    private final class Adapter extends BaseAdapter {
        List<Orb> orbs = new ArrayList<>();

        void set(List<Orb> orbs) {
            this.orbs = orbs;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return orbs.size();
        }

        @Override
        public Object getItem(int position) {
            return orbs.get(position);
        }

        @Override
        public long getItemId(int position) {
            return orbs.get(position).id.hashCode();
        }

        @Override
        public View getView(int position, View cell, ViewGroup parent) {
            if (cell == null) {
                cell = getLayoutInflater().inflate(R.layout.row_orb, parent, false);
                View target = cell;
                GestureDetector gestures = new GestureDetector(MainActivity.this,
                        new GestureDetector.SimpleOnGestureListener() {
                            private Orb current() {
                                return Orb.find(orbs, String.valueOf(target.getTag()));
                            }

                            @Override
                            public boolean onDown(MotionEvent e) {
                                return true;
                            }

                            @Override
                            public boolean onSingleTapUp(MotionEvent e) {
                                Orb orb = current();
                                if (orb == null) {
                                    return true;
                                }
                                if (audio.recording() != null) {
                                    tapWhileTalking(orb); // while listening, a tap sends at once
                                } else if (SystemClock.elapsedRealtime() - sentAt > 800) {
                                    target.setPressed(true);
                                    target.postDelayed(() -> target.setPressed(false), 120);
                                    open(orb);
                                }
                                return true;
                            }

                            @Override
                            public void onLongPress(MotionEvent e) {
                                Orb orb = current();
                                if (orb != null) {
                                    hold(orb, target);
                                }
                            }
                        });
                gestures.setOnDoubleTapListener(null); // a tap opens at once
                cell.setOnTouchListener((v, event) -> gestures.onTouchEvent(event));
            }
            Orb orb = orbs.get(position);
            cell.setTag(orb.id);
            OrbView view = cell.findViewById(R.id.orb);
            view.setOrb(orb);
            live(view, orb.id);
            TextView title = cell.findViewById(R.id.title);
            title.setText(orb.title);
            boolean news = orb.hasNews();
            TextView time = cell.findViewById(R.id.time);
            time.setText(when(orb.active));
            time.setTextColor(news ? orb.colors[1] : themed(R.attr.oFaint));
            TextView summary = cell.findViewById(R.id.summary);
            CharSequence preview; // like a chat app: "You: …" when you spoke last, else its answer
            if ("working".equals(orb.state) && !orb.lastPrompt.isEmpty()) {
                SpannableString mine = new SpannableString("You: " + orb.lastPrompt);
                mine.setSpan(new StyleSpan(Typeface.BOLD), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                preview = mine;
            } else if (!orb.summary.isEmpty()) {
                preview = orb.summary;
            } else {
                preview = "No messages yet";
            }
            summary.setText(preview);
            summary.setTextColor(news ? themed(R.attr.oText) : themed(R.attr.oSoft));
            View unread = cell.findViewById(R.id.unread); // not read yet: a dot in the orb's colour
            unread.setVisibility(news ? View.VISIBLE : View.GONE);
            if (news) {
                GradientDrawable dot = new GradientDrawable();
                dot.setShape(GradientDrawable.OVAL);
                dot.setColor(orb.colors[1]);
                unread.setBackground(dot);
            }
            TextView state = cell.findViewById(R.id.state);
            String line = orb.stateLine(false);
            if (Api.autospeak(MainActivity.this, orb.id)) {
                line = line.isEmpty() ? "Auto speak" : line + " · auto speak";
            }
            if (Floats.floating(MainActivity.this, orb.id)) {
                line = line.isEmpty() ? "Floating" : line + " · floating";
            }
            if (Api.muted(MainActivity.this, orb.id)) {
                line = line.isEmpty() ? "Muted" : line + " · muted";
            }
            state.setText(line);
            state.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
            state.setTextColor(news ? Look.orbText(MainActivity.this, orb.colors) : themed(R.attr.oFaint));
            return cell;
        }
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
