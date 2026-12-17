package dev.agentorbs.phone;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One orb in focus: its recent exchanges as a conversation (your prompt, its
 * spoken answer, the full reply a tap away, each answer to hear again), and
 * every way to answer: the microphone, typing, a photo. Auto speak, here,
 * plays this orb's new answers by themselves on the phone.
 */
public class OrbActivity extends Activity implements Audio.Listener {
    static final String EXTRA_ID = "orb";
    private static final int PICK_PHOTO = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Audio audio;
    private String id;
    private Orb orb;
    private boolean resumed;
    private int chain;
    private String shown = ""; // what the conversation was drawn from
    private JSONArray history = new JSONArray();

    private OrbView orbView;
    private TextView title, state, rec, hint;
    private LinearLayout thread, recbar;
    private ScrollView scroll;
    private ImageButton mic, send;
    private ProgressBar level;
    private EditText text;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_orb);
        audio = new Audio(this, this);
        id = getIntent().getStringExtra(EXTRA_ID);
        orbView = findViewById(R.id.orb);
        title = findViewById(R.id.title);
        state = findViewById(R.id.state);
        thread = findViewById(R.id.thread);
        scroll = findViewById(R.id.scroll);
        recbar = findViewById(R.id.recbar);
        rec = findViewById(R.id.rec);
        level = findViewById(R.id.level);
        hint = findViewById(R.id.hint);
        mic = findViewById(R.id.mic);
        send = findViewById(R.id.send);
        text = findViewById(R.id.text);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        mic.setOnClickListener(v -> {
            if (audio.recording() != null) {
                audio.stopRecord(true);
            } else if (audio.sending() == null) {
                audio.startRecord(id);
            }
        });
        findViewById(R.id.cancel).setOnClickListener(v -> audio.stopRecord(false));
        send.setOnClickListener(v -> sendText());
        findViewById(R.id.photo).setOnClickListener(v -> startActivityForResult(
                new Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), PICK_PHOTO));

        Switch floating = findViewById(R.id.floating);
        floating.setChecked(Floats.floating(this, id));
        floating.setOnCheckedChangeListener((b, on) -> {
            Api.prefs(this).edit().putBoolean("float-" + id, on).apply();
            if (on && !Floats.allowed(this)) {
                Toast.makeText(this, "Allow Orbs to display over other apps, then come back", Toast.LENGTH_LONG).show();
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } else if (on) {
                Toast.makeText(this, "This orb now floats over your other apps", Toast.LENGTH_LONG).show();
            }
            WatchService.refreshFloats(this);
        });

        Switch auto = findViewById(R.id.autospeak);
        auto.setChecked(Api.autospeak(this, id));
        auto.setOnCheckedChangeListener((b, on) -> {
            Api.prefs(this).edit().putBoolean("autospeak-" + id, on).apply();
            Toast.makeText(this, on ? "New answers from this orb will play by themselves on this phone"
                    : "Auto speak is off for this orb", Toast.LENGTH_LONG).show();
            if (on) {
                WatchService.start(this);
            }
        });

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

    /** Send when there is text, the microphone when there is none, as in chat apps. */
    private void composeButtons() {
        boolean typed = text.getText().toString().trim().length() > 0;
        send.setVisibility(typed ? View.VISIBLE : View.GONE);
        mic.setVisibility(typed && audio.recording() == null ? View.GONE : View.VISIBLE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        poll(++chain);
        tick();
        WatchService.refreshFloats(this); // back from the permission screen: the orb can float now
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (audio.recording() != null) {
            audio.stopRecord(true);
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
        audio.onPermission(code, results);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    // the orb and its history, every two seconds ------------------------------------
    private void poll(int mine) {
        if (!resumed || mine != chain) {
            return;
        }
        io.execute(() -> {
            try {
                List<Orb> orbs = Orb.parse(Api.orbs(this, null).getJSONArray("orbs"));
                Orb found = Orb.find(orbs, id);
                JSONArray items = Api.history(this, id);
                ui.post(() -> show(found, items));
            } catch (Exception e) {
                ui.post(() -> state.setText("The laptop can't be reached"));
            }
            ui.postDelayed(() -> poll(mine), 2000);
        });
    }

    private void show(Orb found, JSONArray items) {
        if (found == null) {
            state.setText("This orb is gone");
            return;
        }
        orb = found;
        orbView.setOrb(found);
        title.setText(found.title);
        String line = found.stateLine();
        state.setText(line.isEmpty() ? "Ready" : line);
        hint.setText(found.notes ? "It is working: what you send waits as a note for your next prompt." : "");
        hint.setVisibility(found.notes ? View.VISIBLE : View.GONE);
        String key = items.toString() + "|" + found.state + "|" + found.lastPrompt + "|" + found.summary;
        if (!key.equals(shown)) {
            boolean atBottom = !scroll.canScrollVertically(1);
            shown = key;
            history = items;
            draw();
            if (atBottom || thread.getChildCount() <= 4) {
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
            }
        }
    }

    /** The conversation, oldest first; what is under way comes last. */
    private void draw() {
        thread.removeAllViews();
        String lastPrompt = "";
        String lastSpoken = "";
        for (int i = 0; i < history.length(); i++) {
            JSONObject e = history.optJSONObject(i);
            if (e == null) {
                continue;
            }
            lastPrompt = e.optString("prompt");
            lastSpoken = e.optString("spoken");
            if (!lastPrompt.isEmpty()) {
                thread.addView(mine(lastPrompt));
            }
            thread.addView(answer(e.optString("id"), lastSpoken, e.optString("reply"), e.optLong("at")));
        }
        if (orb == null) {
            return;
        }
        if ("working".equals(orb.state)) {
            if (!orb.lastPrompt.isEmpty() && !orb.lastPrompt.equals(lastPrompt)) {
                thread.addView(mine(orb.lastPrompt));
            }
            thread.addView(note("Working…"));
        } else if ("waiting".equals(orb.state) && !orb.summary.isEmpty()) {
            thread.addView(answer(null, orb.summary, "", 0));
        } else if (history.length() == 0 && !orb.summary.isEmpty()) {
            thread.addView(answer(null, orb.summary, "", 0)); // before the history began
        } else if (history.length() == 0) {
            thread.addView(note("No messages yet."));
        }
    }

    private int dp(float value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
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

    private View mine(String words) {
        TextView t = bubbleText(words, getColor(R.color.text));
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
        t.setTextColor(getColor(R.color.soft));
        t.setTypeface(Typeface.DEFAULT, Typeface.ITALIC);
        t.setTextSize(14);
        t.setPadding(dp(6), dp(12), dp(6), dp(4));
        return t;
    }

    /** The orb's answer: the spoken version, the full reply on a tap, and its voice. */
    private View answer(String entry, String spoken, String reply, long at) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        lp.gravity = Gravity.START;
        box.setLayoutParams(lp);

        TextView words = bubbleText(spoken, getColor(R.color.text));
        GradientDrawable bg = (GradientDrawable) getDrawable(R.drawable.bg_bubble_orb).mutate();
        if (orb != null) {
            bg.setStroke(dp(1), (orb.colors[1] & 0x00FFFFFF) | 0x66000000); // a thread of the orb's colour
        }
        words.setBackground(bg);
        words.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.86));
        box.addView(words);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(6), dp(2), 0, 0);
        TextView listen = link(playKey(entry).equals(audio.playing()) ? "■ Stop" : "▶ Listen");
        listen.setOnClickListener(v -> audio.play(id, entry));
        listen.setTag(playKey(entry));
        row.addView(listen);
        boolean longer = reply != null && !reply.trim().isEmpty() && !reply.trim().equals(spoken.trim());
        if (longer) {
            TextView full = link("Full answer");
            full.setOnClickListener(v -> {
                boolean showing = Boolean.TRUE.equals(words.getTag());
                words.setText(showing ? spoken : reply);
                words.setTag(!showing);
                full.setText(showing ? "Full answer" : "Short answer");
            });
            row.addView(full);
        }
        if (at > 0) {
            TextView time = link(new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(at * 1000)));
            time.setTextColor(getColor(R.color.faint));
            row.addView(time);
        }
        box.addView(row);
        return box;
    }

    private String playKey(String entry) {
        return entry == null ? id : id + "#" + entry;
    }

    private TextView link(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(orb != null ? orb.colors[2] : getColor(R.color.soft));
        t.setPadding(dp(4), dp(6), dp(14), dp(6));
        return t;
    }

    private void tick() {
        if (!resumed) {
            return;
        }
        boolean talking = id.equals(audio.recording());
        String playing = audio.playing();
        orbView.setLive(playing != null && playing.startsWith(id), talking,
                id.equals(audio.sending()) || (audio.fetching() != null && audio.fetching().startsWith(id)),
                talking ? audio.level() : 0);
        if (talking) {
            long s = audio.elapsedMs() / 1000;
            rec.setText(String.format(Locale.ROOT, "Listening · %d:%02d · tap the mic to send", s / 60, s % 60));
            level.setProgress(audio.level());
        }
        ui.postDelayed(this::tick, 120);
    }

    /** Each answer's Listen turns into Stop while that answer plays. */
    private void markPlaying() {
        for (int i = 0; i < thread.getChildCount(); i++) {
            TextView listen = listenOf(thread.getChildAt(i));
            if (listen != null) {
                listen.setText(listen.getTag().equals(audio.playing()) ? "■ Stop" : "▶ Listen");
            }
        }
    }

    private static TextView listenOf(View box) {
        if (box instanceof LinearLayout && ((LinearLayout) box).getChildCount() > 1) {
            View row = ((LinearLayout) box).getChildAt(1);
            if (row instanceof LinearLayout && ((LinearLayout) row).getChildCount() > 0) {
                View first = ((LinearLayout) row).getChildAt(0);
                if (first instanceof TextView && first.getTag() != null) {
                    return (TextView) first;
                }
            }
        }
        return null;
    }

    @Override
    public void onPlay(String key, String what) {
        switch (what) {
            case "preparing":
                toast("Preparing the voice…");
                break;
            case "playing":
            case "stopped":
                break;
            default:
                toast(what);
        }
        markPlaying();
    }

    @Override
    public void onRecord(String orbId, boolean on) {
        recbar.setVisibility(on ? View.VISIBLE : View.GONE);
        mic.setBackgroundResource(on ? R.drawable.bg_mic_on : R.drawable.bg_mic);
        mic.setAlpha(on ? 1f : 0.5f);
        composeButtons();
        if (!on) {
            hint.setVisibility(View.VISIBLE);
            hint.setText("Reading it on the laptop…");
        }
    }

    @Override
    public void onSent(String orbId, String message, String words) {
        mic.setAlpha(1f);
        hint.setVisibility(orb != null && orb.notes ? View.VISIBLE : View.GONE);
        hint.setText(orb != null && orb.notes ? "It is working: what you send waits as a note for your next prompt." : "");
        toast(message + (words == null || words.isEmpty() ? "" : ": “" + words + "”"));
    }

    private void sendText() {
        String message = text.getText().toString().trim();
        if (message.isEmpty()) {
            return;
        }
        io.execute(() -> {
            String result;
            boolean done = false;
            try {
                byte[] body = new JSONObject().put("text", message).toString().getBytes(StandardCharsets.UTF_8);
                JSONObject reply = Api.post(this, "/api/orbs/" + Api.enc(id) + "/text", body, "application/json", 30_000);
                result = Api.describe(reply);
                done = "sent".equals(reply.optString("result")) || "note".equals(reply.optString("result"));
            } catch (Exception e) {
                result = "Not sent: the laptop can't be reached";
            }
            String toastText = result;
            boolean clear = done;
            ui.post(() -> {
                toast(toastText);
                if (clear) {
                    text.setText("");
                }
            });
        });
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PICK_PHOTO || result != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        String type = getContentResolver().getType(uri);
        io.execute(() -> {
            String message;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                byte[] image = Api.readAll(in);
                JSONObject reply = Api.post(this, "/api/orbs/" + Api.enc(id) + "/photo", image,
                        type == null ? "image/jpeg" : type, 60_000);
                message = "attached".equals(reply.optString("result"))
                        ? "Photo attached: it goes with your next prompt" : "This session can't take photos";
            } catch (Exception e) {
                message = "Not sent: the laptop can't be reached";
            }
            String toastText = message;
            ui.post(() -> toast(toastText));
        });
    }
}
