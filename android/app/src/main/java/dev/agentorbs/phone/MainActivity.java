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
import android.view.Gravity;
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
    private TextView cardTitle, cardStatus, cardText, cardCancel, cardSend;
    private TextView update;
    private LiveWaveView cardWave;
    private boolean resumed;
    private int chain; // one polling loop at a time
    private String shownSig = "";
    private boolean archivedMode; // this screen lists the archived orbs
    private View archivedRow; // hidden above the list: pulling the list down shows it, as in Telegram
    private TextView archivedCountView;
    private int archivedCount;
    private float pullFrom = -1; // where a pull down from the top of the list began
    private float pushFrom = -1; // where a drag up began, the Archived row showing: it hides it
    private long sentAt; // the tap that sent is not also a tap to listen

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this); // the chosen appearance, before anything is drawn
        setContentView(R.layout.activity_main);
        NowBar.install(this, ""); // a voice message playing shows at the top
        audio = new Audio(this, this);
        status = findViewById(R.id.status);
        grid = findViewById(R.id.grid);
        archivedMode = this instanceof ArchivedActivity;
        if (!archivedMode) { // above the list, hidden until the list is pulled down (as in Telegram)
            archivedRow = archivedRow();
            View frame = (View) grid.getParent(); // the list sits in a frame with its card: the row goes above it
            ViewGroup column = (ViewGroup) frame.getParent();
            column.addView(archivedRow, column.indexOfChild(frame), new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else { // the archived ones: back with the title, as a sub-list
            TextView heading = findViewById(R.id.heading);
            heading.setText("‹  Archived");
            heading.setOnClickListener(v -> finish());
            findViewById(R.id.artifacts).setVisibility(View.GONE);
            findViewById(R.id.settings).setVisibility(View.GONE);
            findViewById(R.id.new_orb).setVisibility(View.GONE);
            ((TextView) findViewById(R.id.empty)).setText("No archived orbs");
        }
        grid.setAdapter(adapter);
        card = findViewById(R.id.card);
        cardTitle = findViewById(R.id.card_title);
        cardStatus = findViewById(R.id.card_status);
        cardText = findViewById(R.id.card_text);
        cardCancel = findViewById(R.id.card_cancel);
        cardCancel.setOnClickListener(v -> audio.stopRecord(false));
        card.setOnClickListener(v -> { // while listening, the card leads to that orb's chat
            String talking = audio.recording();
            if (talking != null) {
                startActivity(new Intent(this, OrbActivity.class).putExtra(OrbActivity.EXTRA_ID, talking));
            }
        });
        cardSend = findViewById(R.id.card_send);
        cardSend.setOnClickListener(v -> audio.stopRecord(true, "card send"));
        cardWave = findViewById(R.id.card_wave);
        cardWave.setColor(getColor(R.color.coral_text));
        findViewById(R.id.settings).setOnClickListener(v -> settings());
        findViewById(R.id.artifacts).setOnClickListener(v -> ArtifactsActivity.open(this, null));
        // a new session with its own orb, started on the laptop (WhatsApp's new chat button)
        findViewById(R.id.new_orb).setOnClickListener(v -> startActivity(new android.content.Intent(this, NewOrbActivity.class)));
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
        boolean fromHistory = (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        if (saved == null && !fromHistory) { // a restored or relaunched list doesn't open that chat again
            openAsked(getIntent());
        }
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
            JSONObject got;
            boolean away = false;
            try {
                got = Api.orbs(this, null);
            } catch (Exception e) {
                got = Api.savedOrbs(this); // the laptop is away: the chats as the phone last saw them
                away = true;
            }
            JSONObject reply = got;
            boolean offline = away;
            try {
                if (reply == null) {
                    throw new java.io.IOException("nothing saved");
                }
                List<Orb> all = Orb.parseAll(reply); // asleep ones too: chats like the others
                List<Orb> orbs = new ArrayList<>();
                int archived = 0;
                for (Orb o : all) {
                    if (offline) {
                        o.saved(); // nothing is known to be under way
                    }
                    if (!offline && Api.archived(this, o.id) && o.hasNews() && !o.voice.equals(Api.archivedVoice(this, o.id))) {
                        Api.archive(this, o.id, null, false); // a new answer brings it back, as in WhatsApp
                    }
                    boolean hidden = Api.archived(this, o.id);
                    archived += hidden ? 1 : 0;
                    if (hidden == archivedMode) {
                        orbs.add(o);
                    }
                }
                orbs.sort((a, b) -> Long.compare(b.active, a.active)); // the latest first, as chats
                int archivedCount = archived;
                String sig = reply.optString("sig", "");
                if (sig.isEmpty()) {
                    sig = reply.getJSONArray("orbs").toString(); // an older orb app: compare the list itself
                }
                String seen = sig + (offline ? "|offline" : "");
                String newer = offline ? null : Updater.newer(this, reply);
                ui.post(() -> {
                    status.setText(offline ? "Laptop unreachable" : ""); // nothing to say while connected
                    status.setVisibility(offline ? View.VISIBLE : View.GONE);
                    update.setVisibility(newer == null ? View.GONE : View.VISIBLE);
                    update.setText("Update to " + newer);
                    if (!seen.equals(shownSig)) { // redrawn only when something changed
                        shownSig = seen;
                        adapter.set(orbs);
                        findViewById(R.id.empty).setVisibility(orbs.isEmpty() ? View.VISIBLE : View.GONE);
                    }
                    MainActivity.this.archivedCount = archivedCount;
                    if (archivedRow != null) {
                        archivedCountView.setText(String.valueOf(archivedCount));
                        if (archivedCount == 0) {
                            archivedRow.setVisibility(View.GONE);
                        }
                    }
                    if (archivedMode) {
                        update.setVisibility(View.GONE);
                    }
                    long newest = 0; // a dot on Artifacts while one came that wasn't looked at
                    for (Orb o : orbs) {
                        newest = Math.max(newest, o.artifact == null ? 0 : o.artifact.at);
                    }
                    findViewById(R.id.artifacts_new).setVisibility(
                            newest > Api.prefs(this).getLong("artifacts-seen", 0) ? View.VISIBLE : View.GONE);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    status.setText("Laptop unreachable");
                    status.setVisibility(View.VISIBLE);
                });
            }
            ui.postDelayed(() -> poll(mine), 2000);
        });
    }

    /** The live part: who speaks, who listens, the timer and the voice level. */
    private int ticking; // the tick loop running: a quick pause and resume doesn't start a second one

    private void tick() {
        tick(++ticking);
    }

    private void tick(int mine) {
        if (!resumed || mine != ticking) {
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
        } else if (talking == null && cardWave.getVisibility() == View.VISIBLE) { // sent or dropped elsewhere
            cardWave.setVisibility(View.GONE);
            cardWave.listen(null);
            cardCancel.setVisibility(View.GONE);
            cardSend.setVisibility(View.GONE);
            hideCard.run();
        }
        if (talking != null) {
            long s = audio.elapsedMs() / 1000;
            cardStatus.setText(String.format(Locale.ROOT, "Listening · %d:%02d", s / 60, s % 60));
        }
        ui.postDelayed(() -> tick(mine), 120);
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
        if (audio.recording() != null) { // the last message may still be on its way: talk anyway
            return;
        }
        cell.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        audio.startRecord(orb.id);
    }

    /** While a recording runs, a tap on an orb opens its chat: the recording goes on there. */
    private void tapWhileTalking(Orb orb) {
        startActivity(new Intent(this, OrbActivity.class).putExtra(OrbActivity.EXTRA_ID, orb.id));
    }

    /** The Archived row: a box, "Archived", how many; it opens them. Hidden until the list is pulled down. */
    private View archivedRow() {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(8), dp(20), dp(8));
        row.setBackgroundResource(R.drawable.bg_row_list);
        row.setVisibility(View.GONE);
        android.widget.ImageView box = new android.widget.ImageView(this);
        box.setImageResource(R.drawable.ic_archive);
        box.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        android.graphics.drawable.GradientDrawable round = new android.graphics.drawable.GradientDrawable();
        round.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        round.setColor(themed(R.attr.oPanel2));
        box.setBackground(round);
        row.addView(box, new android.widget.LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView name = new TextView(this);
        name.setText("Archived");
        name.setTextColor(themed(R.attr.oText));
        name.setTextSize(16);
        name.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        name.setPadding(dp(16), 0, 0, 0);
        row.addView(name, new android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        archivedCountView = new TextView(this);
        archivedCountView.setTextColor(themed(R.attr.oFaint));
        archivedCountView.setTextSize(14);
        row.addView(archivedCountView);
        row.setOnClickListener(v -> startActivity(new Intent(this, ArchivedActivity.class)));
        grid.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(android.widget.AbsListView view, int state) {
            }

            @Override
            public void onScroll(android.widget.AbsListView view, int first, int visible, int total) {
                if (first > 0 && archivedRow.getVisibility() == View.VISIBLE) { // scrolled on: it hides again
                    archivedRow.setVisibility(View.GONE);
                }
            }
        });
        return row;
    }

    /** Pulling the list down from its top shows the Archived row (there being archived orbs), as in Telegram. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (archivedRow != null && archivedRow.getVisibility() == View.VISIBLE) { // a drag up hides it again
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pushFrom = e.getRawY();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (pushFrom >= 0 && pushFrom - e.getRawY() > dp(40)) {
                        pushFrom = -1;
                        archivedRow.setVisibility(View.GONE);
                    }
                    break;
                default:
                    pushFrom = -1;
            }
        } else if (archivedRow != null && archivedCount > 0) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    boolean top = grid.getChildCount() == 0
                            || (grid.getFirstVisiblePosition() == 0 && grid.getChildAt(0).getTop() >= grid.getPaddingTop());
                    int[] at = new int[2];
                    grid.getLocationOnScreen(at);
                    pullFrom = top && e.getRawY() >= at[1] ? e.getRawY() : -1;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (pullFrom >= 0 && e.getRawY() - pullFrom > dp(56)) {
                        pullFrom = -1;
                        archivedRow.setAlpha(0f);
                        archivedRow.setVisibility(View.VISIBLE);
                        archivedRow.animate().alpha(1f).setDuration(180).start();
                        archivedRow.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                    }
                    break;
                default:
                    pullFrom = -1;
            }
        }
        return super.dispatchTouchEvent(e);
    }

    /** Holding an orb: a few things to do with it, as in WhatsApp. */
    private void menu(Orb orb, View cell) {
        cell.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        cell.setPressed(false);
        cell.setActivated(true); // held: tinted while its menu is open, as in WhatsApp
        android.content.Context look = new android.view.ContextThemeWrapper(this, Look.light(this) // the app's appearance
                ? android.R.style.Theme_Material_Light : android.R.style.Theme_Material);
        android.widget.PopupMenu menu = new android.widget.PopupMenu(look, cell, Gravity.END);
        boolean archived = Api.archived(this, orb.id);
        boolean floating = Floats.floating(this, orb.id);
        boolean muted = Api.muted(this, orb.id);
        menu.getMenu().add(0, 1, 0, "Talk");
        menu.getMenu().add(0, 2, 1, archived ? "Unarchive" : "Archive");
        menu.getMenu().add(0, 3, 2, muted ? "Unmute notifications" : "Mute notifications");
        if (!orb.asleep && !archived) {
            menu.getMenu().add(0, 4, 3, floating ? "Stop floating" : "Float");
        }
        menu.getMenu().add(0, 5, 4, "Profile");
        menu.setOnDismissListener(m -> cell.setActivated(false));
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    hold(orb, cell); // talk at once, as holding did: a tap on the orb sends
                    break;
                case 2:
                    Api.archive(this, orb.id, orb.voice, !archived);
                    WatchService.refreshFloats(this);
                    android.widget.Toast.makeText(this, archived ? orb.title + " unarchived"
                            : orb.title + " archived", android.widget.Toast.LENGTH_SHORT).show();
                    shownSig = ""; // drawn again now
                    poll(++chain);
                    break;
                case 3:
                    Api.prefs(this).edit().putBoolean("mute-" + orb.id, !muted).apply();
                    shownSig = "";
                    break;
                case 4:
                    Api.prefs(this).edit().putBoolean("float-" + orb.id, !floating).apply();
                    if (!floating && !Floats.allowed(this)) { // as its profile's switch does
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.parse("package:" + getPackageName())));
                    }
                    WatchService.refreshFloats(this);
                    shownSig = "";
                    break;
                default:
                    ProfileActivity.open(this, orb.id);
            }
            return true;
        });
        menu.show();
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
        cardSend.setVisibility(cardCancel.getVisibility());
        if (hideAfterMs > 0) {
            ui.postDelayed(hideCard, hideAfterMs);
        }
    }

    @Override
    public void onPlay(String id, String what) {
        Orb orb = orb(id);
        switch (what) {
            case "paused": // from the bar: the card goes, ▶ is on the bar
                ui.post(hideCard);
                break;
            case "preparing":
                showCard(orb, "Preparing…", false, "", 0);
                break;
            case "playing":
                showCard(orb, "Speaking", false, orb.summary, 0);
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
            showCard(orb, "Listening", true, "", 0);
        } else {
            cardCancel.setVisibility(View.GONE);
            cardSend.setVisibility(View.GONE);
            cardStatus.setText("Sending…");
            cardStatus.setTextColor(getColor(R.color.grey_text));
        }
    }

    @Override
    public void onSent(String id, String message, String words) {
        if ("Cancelled".equals(message)) { // your own tap: nothing to tell
            ui.post(hideCard);
            return;
        }
        showCard(orb(id), message, false, "", 5000); // what was understood stays out of sight
    }

    // the computer's address --------------------------------------------------------
    private void settings() {
        startActivity(new Intent(this, SettingsActivity.class));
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
                            private String downOn; // the orb under the finger when it went down

                            private Orb current() {
                                String now = String.valueOf(target.getTag());
                                return now.equals(downOn) ? Orb.find(orbs, now) : null; // the row moved meanwhile
                            }

                            @Override
                            public boolean onDown(MotionEvent e) {
                                downOn = String.valueOf(target.getTag());
                                return true;
                            }

                            @Override
                            public boolean onSingleTapUp(MotionEvent e) {
                                Orb orb = current();
                                if (orb == null) {
                                    return true;
                                }
                                if (audio.recording() != null) {
                                    tapWhileTalking(orb); // never sends: going back to the chat is just that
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
                                if (orb != null && audio.recording() == null) {
                                    menu(orb, target);
                                }
                            }
                        });
                gestures.setOnDoubleTapListener(null); // a tap opens at once
                cell.setOnTouchListener((v, event) -> {
                    switch (event.getActionMasked()) { // the row answers the finger: a ripple from where it is
                        case MotionEvent.ACTION_DOWN:
                            v.drawableHotspotChanged(event.getX(), event.getY());
                            v.setPressed(true);
                            break;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            v.setPressed(false);
                            break;
                        default:
                            break;
                    }
                    return gestures.onTouchEvent(event);
                });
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
            time.setTextColor(news ? Look.accent(MainActivity.this) : themed(R.attr.oFaint));
            TextView summary = cell.findViewById(R.id.summary);
            CharSequence preview; // like a chat app: its last answer; while it works, what it is at (WhatsApp's "typing…")
            String busy = "working".equals(orb.state) ? (orb.doingLine().isEmpty() ? "Working…" : orb.doingLine())
                    : "waking".equals(orb.state) ? "Waking on the laptop…" : "";
            if (!busy.isEmpty()) {
                preview = busy;
            } else if (!orb.summary.isEmpty()) {
                preview = orb.summary;
            } else {
                preview = "No messages yet";
            }
            summary.setText(preview);
            summary.setTextColor(!busy.isEmpty() ? Look.accent(MainActivity.this)
                    : news ? themed(R.attr.oText) : themed(R.attr.oSoft));
            time.setText(when(orb.active));
            time.setCompoundDrawablesRelativeWithIntrinsicBounds( // a crossed bell, drawn, when muted
                    Api.muted(MainActivity.this, orb.id) ? R.drawable.ic_muted : 0, 0, 0, 0);
            time.setCompoundDrawablePadding(dp(4));
            View unread = cell.findViewById(R.id.unread); // not read yet: a dot in the orb's colour
            unread.setVisibility(news ? View.VISIBLE : View.GONE);
            if (news) {
                GradientDrawable dot = new GradientDrawable();
                dot.setShape(GradientDrawable.OVAL);
                dot.setColor(Look.accent(MainActivity.this));
                unread.setBackground(dot);
            }
            cell.findViewById(R.id.state).setVisibility(View.GONE); // two lines, as in a chat app
            return cell;
        }
    }

    private int dp(float value) {
        return (int) android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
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
