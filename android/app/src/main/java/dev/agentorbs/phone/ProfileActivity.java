package dev.agentorbs.phone;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * An orb's profile, as a contact's in a chat app: a tap on the chat's name
 * opens it. The orb large, its name (rename it), what it is and since when;
 * this phone's switches for it (Float, Auto speak, Mute); the notes waiting
 * for its next prompt; and its look: the pack (clouds, spiral, space), then its
 * colour or its world. The name and look are the laptop's too; the switches are
 * this phone's.
 */
public class ProfileActivity extends Activity {
    private int applied; // the appearance this screen was drawn with
    static final String EXTRA_ID = "orb";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String id;
    private Orb orb;
    private boolean resumed;
    private int chain;
    private OrbView orbView;
    private TextView title;
    private TextView state;
    private TextView details;
    private TextView notes;
    private TextView clear;
    private LinearLayout colours;
    private JSONArray palettes;
    private String drawnPalette = "";
    private String drawnTheme = "";
    private static final String[][] PACKS = {{"clouds", "Clouds"}, {"spiral", "Spiral"}, {"space", "Space"}};

    static void open(Context c, String orbId) {
        c.startActivity(new Intent(c, ProfileActivity.class).putExtra(EXTRA_ID, orbId));
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this); // the chosen appearance, before anything is drawn
        setContentView(R.layout.activity_profile);
        MiniPlayer.install(this, "");
        id = getIntent().getStringExtra(EXTRA_ID);
        orbView = findViewById(R.id.orb);
        title = findViewById(R.id.title);
        state = findViewById(R.id.state);
        details = findViewById(R.id.details);
        notes = findViewById(R.id.notes);
        clear = findViewById(R.id.clear);
        colours = findViewById(R.id.colours);
        findViewById(R.id.back).setOnClickListener(v -> finish());
        findViewById(R.id.rename).setOnClickListener(v -> rename());
        title.setOnClickListener(v -> rename());
        clear.setOnClickListener(v -> clearNotes());

        LinearLayout switches = findViewById(R.id.switches);
        addSwitch(switches, "Float", "", Floats.floating(this, id), on -> {
            Api.prefs(this).edit().putBoolean("float-" + id, on).apply();
            if (on && !Floats.allowed(this)) {
                Toast.makeText(this, "Allow Orbs to display over other apps, then come back", Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            }
            WatchService.refreshFloats(this);
        });
        addSwitch(switches, "Auto speak", "", Api.autospeak(this, id), on -> {
            Api.prefs(this).edit().putBoolean("autospeak-" + id, on).apply();
            if (on) {
                WatchService.start(this);
            }
        });
        addSwitch(switches, "Mute notifications", "", Api.muted(this, id), on -> {
            Api.prefs(this).edit().putBoolean("mute-" + id, on).apply();
            if (on) {
                WatchService.seen(this, id); // and the one showing now goes
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        Look.refresh(this, applied);
        resumed = true;
        poll(++chain);
        WatchService.appInFront(this, true); // the floating orbs step aside, as in the chat
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        WatchService.appInFront(this, false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdown();
    }

    private int dp(float value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    // the orb, every two seconds ----------------------------------------------------------
    private void poll(int mine) {
        if (!resumed || mine != chain) {
            return;
        }
        Tasks.run(io, () -> {
            try {
                List<Orb> orbs = Orb.parseAll(Api.orbs(this, null));
                Orb found = Orb.find(orbs, id);
                if (palettes == null) {
                    Api.Reply reply = Api.call(this, "GET", "/api/palettes", null, null, 20_000);
                    if (reply.status == 200) {
                        palettes = new JSONObject(new String(reply.body, StandardCharsets.UTF_8)).optJSONArray("palettes");
                    }
                }
                ui.post(() -> show(found));
            } catch (Exception e) {
                ui.post(() -> state.setText("Laptop unreachable"));
            }
            ui.postDelayed(() -> poll(mine), 2000);
        });
    }

    private void show(Orb found) {
        if (found == null) {
            state.setText("This orb is gone");
            return;
        }
        orb = found;
        orbView.setOrb(found);
        title.setText(found.title);
        String line = found.stateLine(true);
        state.setText(line);
        state.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
        details.setText(details(found));
        notes.setText(found.staged == 1 ? "1 queued message" : found.staged + " queued messages");
        int queued = found.staged > 0 ? View.VISIBLE : View.GONE; // the section only when something is queued
        findViewById(R.id.notes_head).setVisibility(queued);
        findViewById(R.id.notes_card).setVisibility(queued);
        int paints = palettes != null && palettes.length() > 0 ? View.VISIBLE : View.GONE; // no empty card
        findViewById(R.id.colours_head).setVisibility(paints);
        colours.setVisibility(paints);
        if (palettes != null && (!found.palette.equals(drawnPalette) || !found.theme.equals(drawnTheme))) {
            drawnPalette = found.palette;
            drawnTheme = found.theme;
            drawLook();
        }
    }

    private static String details(Orb o) {
        StringBuilder s = new StringBuilder(agentName(o.agent));
        if (!o.folder.isEmpty()) {
            s.append(s.length() > 0 ? " · " : "").append("in ").append(o.folder);
        }
        if (o.since > 0) {
            long ms = o.since * 1000;
            boolean today = new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(new Date(ms))
                    .equals(new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(new Date()));
            String when = new SimpleDateFormat(today ? "HH:mm" : "d MMM, HH:mm", Locale.ENGLISH).format(new Date(ms));
            s.append(s.length() > 0 ? " · " : "").append("since ").append(when);
        }
        return s.toString();
    }

    private static String agentName(String agent) {
        switch (agent) {
            case "claude-code":
                return "Claude Code";
            case "codex":
                return "Codex";
            case "opencode":
                return "OpenCode";
            default:
                return agent;
        }
    }

    // this phone's switches ---------------------------------------------------------------
    private interface Toggle {
        void set(boolean on);
    }

    private void addSwitch(LinearLayout parent, String label, String hint, boolean checked, Toggle toggle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(60));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(themed(R.attr.oText));
        name.setTextSize(16);
        TextView sub = new TextView(this);
        sub.setText(hint);
        sub.setTextColor(themed(R.attr.oFaint));
        sub.setTextSize(13);
        words.addView(name);
        if (!hint.isEmpty()) {
            words.addView(sub);
        }
        row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, on) -> toggle.set(on));
        row.addView(sw);
        row.setOnClickListener(v -> sw.toggle());
        parent.addView(row);
    }

    // name, notes, look: the laptop's -----------------------------------------------------
    private void rename() {
        if (orb == null) {
            return;
        }
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        field.setSingleLine();
        field.setText(orb.title);
        field.setSelection(field.getText().length());
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(4), dp(20), 0);
        box.addView(field, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("Rename")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> send("rename", "name", field.getText().toString()))
                .setNegativeButton("Cancel", null);
        if (!orb.name.isEmpty()) { // back to the title its session gives
            dialog.setNeutralButton("Reset", (d, w) -> send("rename", "name", ""));
        }
        dialog.show();
    }

    private void clearNotes() {
        new AlertDialog.Builder(this)
                .setMessage("Clear the queued messages?")
                .setPositiveButton("Clear", (d, w) -> send("clear-notes", null, null))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void send(String what, String key, String value) {
        Tasks.run(io, () -> {
            String result;
            try {
                JSONObject body = new JSONObject();
                if (key != null) {
                    body.put(key, value);
                }
                result = Api.post(this, "/api/orbs/" + Api.enc(id) + "/" + what,
                        body.toString().getBytes(StandardCharsets.UTF_8), "application/json", 20_000).optString("result");
            } catch (Exception e) {
                result = "unreachable";
            }
            String done = result;
            ui.post(() -> {
                if ("gone".equals(done)) {
                    Toast.makeText(this, "This orb is gone", Toast.LENGTH_SHORT).show();
                } else if ("unreachable".equals(done)) {
                    Toast.makeText(this, "Laptop unreachable", Toast.LENGTH_SHORT).show();
                }
                poll(++chain); // shows the change at once
            });
        });
    }

    /** The pack first, as chips; then its colours (clouds, spiral) or its worlds (space). */
    private void drawLook() {
        colours.removeAllViews();
        String pack = orb.theme.startsWith("space:") ? "space" : "spiral".equals(orb.theme) ? "spiral" : "clouds";
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(5), dp(4), dp(5), dp(8));
        for (String[] p : PACKS) {
            boolean on = p[0].equals(pack);
            TextView chip = new TextView(this);
            chip.setText(p[1]);
            chip.setTextSize(14);
            chip.setTextColor(themed(R.attr.oText));
            chip.setGravity(Gravity.CENTER);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(18));
            bg.setColor(on ? themed(R.attr.oChipOn) : themed(R.attr.oBg));
            if (on) {
                bg.setStroke(dp(1), themed(R.attr.oSoft));
            }
            chip.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1);
            lp.setMargins(dp(4), 0, dp(4), 0);
            chip.setOnClickListener(v -> {
                if (!on) {
                    send("look", "look", p[0]);
                }
            });
            chips.addView(chip, lp);
        }
        colours.addView(chips);
        if ("space".equals(pack)) {
            drawWorlds();
        } else {
            drawColours();
        }
    }

    /** The worlds, a design to a row, each alive (slowly: a few frames a second, for the battery). */
    private void drawWorlds() {
        for (String[] design : Space.ROWS) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int k = 0; k < 4; k++) {
                LinearLayout cell = new LinearLayout(this);
                cell.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(76), 1);
                lp.setMargins(dp(3), dp(3), dp(3), dp(3));
                row.addView(cell, lp);
                if (k >= design.length) {
                    continue; // the row keeps four columns
                }
                String theme = "space:" + design[k];
                Orb shown = new Orb();
                shown.id = orb.id + "/" + design[k];
                shown.title = design[k];
                shown.theme = theme;
                OrbView view = new OrbView(this);
                view.setOrb(shown);
                view.setRestFps(2);
                view.setContentDescription(design[k]);
                cell.addView(view, new LinearLayout.LayoutParams(dp(72), dp(72)));
                if (theme.equals(orb.theme)) {
                    GradientDrawable bg = new GradientDrawable();
                    bg.setCornerRadius(dp(18));
                    bg.setColor(themed(R.attr.oChipOn));
                    bg.setStroke(dp(1), themed(R.attr.oSoft));
                    cell.setBackground(bg);
                }
                cell.setOnClickListener(v -> {
                    if (!theme.equals(orb.theme)) {
                        send("look", "look", theme);
                    }
                });
            }
            colours.addView(row);
        }
    }

    private void drawColours() {
        int perRow = 6;
        LinearLayout row = null;
        for (int i = 0; i < palettes.length(); i++) {
            JSONObject p = palettes.optJSONObject(i);
            if (p == null) {
                continue;
            }
            if (i % perRow == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                colours.addView(row);
            }
            String name = p.optString("name");
            JSONArray stops = p.optJSONArray("colors");
            int deep = colour(stops, 0);
            int mid = colour(stops, 1);
            int light = colour(stops, 2);
            View dot = new View(this);
            GradientDrawable ball = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{light, mid, deep});
            ball.setShape(GradientDrawable.OVAL);
            ball.setGradientType(GradientDrawable.RADIAL_GRADIENT);
            ball.setGradientRadius(dp(30));
            ball.setGradientCenter(0.35f, 0.3f);
            boolean chosen = name.equals(orb.palette);
            if (chosen) {
                ball.setStroke(dp(3), themed(R.attr.oText));
            }
            dot.setBackground(ball);
            dot.setContentDescription(name);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), 1);
            lp.setMargins(dp(5), dp(5), dp(5), dp(5));
            dot.setOnClickListener(v -> {
                if (!name.equals(orb.palette)) {
                    send("colour", "colour", name);
                }
            });
            LinearLayout cell = new LinearLayout(this);
            cell.setGravity(Gravity.CENTER);
            cell.addView(dot, new LinearLayout.LayoutParams(dp(44), dp(44)));
            row.addView(cell, lp);
        }
    }

    private static int colour(JSONArray stops, int k) {
        try {
            return Color.parseColor(stops.getString(k));
        } catch (Exception e) {
            return 0xFF47B8FF;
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
