package dev.agentorbs.phone;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The app's settings, as a screen of its own: the appearance, the computer
 * the app talks to, notifications in the background, and the version with
 * its updates.
 */
public class SettingsActivity extends Activity {
    private static final String[] LOOK_HINTS = {
            "Easy on the eyes, day and night", "Bright, for daylight", "Follows your phone's dark mode"};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private int applied; // the appearance this screen was drawn with
    private TextView address;
    private TextView connection;
    private View connectionDot;
    private TextView background, watchState;
    private TextView updates;
    private String offered; // a newer version the computer serves, or null

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(themed(R.attr.oBg));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), 0, dp(16), dp(32));
        scroll.addView(page);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, dp(10), 0, dp(4));
        TextView back = text("‹", 30, R.attr.oSoft);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(40), dp(48));
        backLp.setMarginStart(-dp(8));
        bar.addView(back, backLp);
        TextView title = text("Settings", 28, R.attr.oText);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title);
        page.addView(bar);

        // appearance
        page.addView(section("Appearance"));
        LinearLayout looks = card();
        int chosen = java.util.Arrays.asList(Look.IDS).indexOf(Look.chosen(this));
        for (int i = 0; i < Look.IDS.length; i++) {
            String id = Look.IDS[i];
            TextView check = text(i == chosen ? "✓" : "", 18, R.attr.oAccent);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            View row = row(swatch(id), Look.NAMES[i], LOOK_HINTS[i], check);
            row.setOnClickListener(v -> {
                if (!id.equals(Look.chosen(this))) {
                    Look.choose(this, id);
                    recreate(); // drawn again in it; the other screens follow when they come back
                }
            });
            add(looks, row);
        }
        page.addView(looks);

        // the computer
        page.addView(section("Computer"));
        LinearLayout computer = card();
        address = text("", 13, R.attr.oFaint);
        View addressRow = row(null, "Address", "", text("›", 22, R.attr.oFaint));
        swapSubtitle(addressRow, address);
        addressRow.setOnClickListener(v -> editAddress());
        add(computer, addressRow);
        connection = text("Checking…", 14, R.attr.oSoft);
        connectionDot = new View(this);
        LinearLayout status = new LinearLayout(this);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.addView(connectionDot, new LinearLayout.LayoutParams(dp(9), dp(9)));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.setMarginStart(dp(8));
        status.addView(connection, statusLp);
        add(computer, row(null, "Connection", "Through Tailscale, from anywhere", status));
        page.addView(computer);

        // notifications
        page.addView(section("Notifications"));
        LinearLayout notes = card();
        background = text("", 14, R.attr.oSoft);
        View backgroundRow = row(null, "In the background", "So answers arrive with the app closed", background);
        backgroundRow.setOnClickListener(v -> allowBackground());
        add(notes, backgroundRow);
        watchState = text("", 14, R.attr.oSoft);
        View connectionRow = row(null, "Connection notification",
                "Android shows it while Orbs stays connected to your laptop. Hide it: new answers still notify you.", watchState);
        connectionRow.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                .putExtra(Settings.EXTRA_CHANNEL_ID, WatchService.WATCH))); // its one switch, nothing else
        add(notes, connectionRow);
        View system = row(null, "Sound and vibration", "Android's settings for Orbs' notifications", text("›", 22, R.attr.oFaint));
        system.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())));
        add(notes, system);
        page.addView(notes);
        TextView perOrb = text("Muting one orb, floating it and auto speak are on each orb's profile: tap its name in the chat.",
                12, R.attr.oFaint);
        perOrb.setPadding(dp(4), dp(8), dp(4), 0);
        page.addView(perOrb);

        // the app
        page.addView(section("App"));
        LinearLayout app = card();
        add(app, row(null, "Version", "", text(((OrbsApp) getApplication()).version().split(" ")[0], 15, R.attr.oSoft)));
        updates = text("…", 14, R.attr.oSoft);
        View updatesRow = row(null, "Updates", "From your computer, in one tap", updates);
        updatesRow.setOnClickListener(v -> Updater.update(this));
        add(app, updatesRow);
        page.addView(app);

        TextView footer = text("Orbs talks only to your computer's orb app.", 12, R.attr.oFaint);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(24), 0, 0);
        page.addView(footer);
        setContentView(scroll);
        NowBar.install(this, "");

        if (Api.base(this).isEmpty()) {
            ui.post(this::editAddress); // the first thing to set
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Look.refresh(this, applied);
        WatchService.appInFront(this, true);
        refresh();
    }

    /** What the rows say now. */
    private void refresh() {
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        android.app.NotificationChannel watch = nm == null ? null : nm.getNotificationChannel(WatchService.WATCH);
        boolean hidden = watch != null && watch.getImportance() == android.app.NotificationManager.IMPORTANCE_NONE;
        watchState.setText(hidden ? "Hidden ›" : "Shown ›");
        address.setText(Api.base(this).isEmpty() ? "Not set: tap to enter it" : Api.base(this));
        PowerManager power = getSystemService(PowerManager.class);
        boolean free = power != null && power.isIgnoringBatteryOptimizations(getPackageName());
        background.setText(free ? "On" : "Off · tap");
        background.setTextColor(free ? themed(R.attr.oSoft) : themed(R.attr.oCoralText));
        check();
    }

    @Override
    protected void onPause() {
        super.onPause();
        WatchService.appInFront(this, false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        Look.refresh(this, applied);
    }

    // the computer: reachable, and a newer app? --------------------------------------------
    private void check() {
        connection.setText("Checking…");
        dot(themed(R.attr.oFaint));
        Tasks.run(io, () -> {
            JSONObject reply;
            try {
                reply = Api.orbs(this, null);
            } catch (Exception e) {
                reply = null;
            }
            JSONObject got = reply;
            String newer = got == null ? null : Updater.newer(this, got);
            ui.post(() -> {
                if (isDestroyed()) {
                    return;
                }
                connection.setText(got == null ? "Can't reach it" : "Connected");
                dot(got == null ? themed(R.attr.oCoral) : 0xFF3DBE6A);
                offered = newer;
                updates.setText(newer == null ? (got == null ? "—" : "Up to date") : "Version " + newer + " · tap");
                updates.setTextColor(newer == null ? themed(R.attr.oSoft) : themed(R.attr.oAccent));
            });
        });
    }

    private void dot(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        connectionDot.setBackground(d);
    }

    private void editAddress() {
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setSingleLine();
        String base = Api.base(this);
        field.setText(base.isEmpty() ? "https://" : base);
        field.setSelection(field.getText().length());
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(4), dp(20), 0);
        box.addView(field, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle("The computer's address")
                .setMessage("Its Tailscale address, like https://laptop.tail1234.ts.net")
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    Api.setBase(this, field.getText().toString());
                    WatchService.start(this);
                    refresh();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void allowBackground() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && power.isIgnoringBatteryOptimizations(getPackageName())) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            return;
        }
        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
    }

    // building the screen ------------------------------------------------------------------
    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private int themed(int attr) {
        return Look.color(this, attr);
    }

    private TextView text(String s, float sp, int colorAttr) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(themed(colorAttr));
        return t;
    }

    private TextView section(String name) {
        TextView t = text(name.toUpperCase(java.util.Locale.ROOT), 13, R.attr.oFaint);
        t.setLetterSpacing(0.06f);
        t.setPadding(dp(4), dp(22), 0, dp(6));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundResource(R.drawable.bg_card);
        c.setClipToOutline(true);
        return c;
    }

    /** A row of a card: an optional mark, a name and a line under it, and what it is set to. */
    private View row(View lead, String name, String hint, View end) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(62));
        row.setPadding(dp(16), dp(10), dp(16), dp(10));
        row.setBackgroundResource(R.drawable.bg_row_flat);
        if (lead != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(30), dp(30));
            lp.setMarginEnd(dp(14));
            row.addView(lead, lp);
        }
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(text(name, 16, R.attr.oText));
        TextView sub = text(hint, 13, R.attr.oFaint);
        sub.setVisibility(hint.isEmpty() ? View.GONE : View.VISIBLE);
        words.addView(sub);
        row.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (end != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginStart(dp(12));
            row.addView(end, lp);
        }
        return row;
    }

    /** The row's line under its name, as a view kept to change it later. */
    private void swapSubtitle(View row, TextView sub) {
        LinearLayout words = (LinearLayout) ((LinearLayout) row).getChildAt(0);
        words.removeViewAt(1);
        sub.setSingleLine();
        sub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        words.addView(sub);
    }

    /** Rows of one card, a thin line between them. */
    private void add(LinearLayout card, View row) {
        if (card.getChildCount() > 0) {
            View line = new View(this);
            line.setBackgroundColor(themed(R.attr.oPanel2));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
            lp.setMarginStart(dp(16));
            card.addView(line, lp);
        }
        card.addView(row);
    }

    /** A small disc showing an appearance: dark, light, or half and half. */
    private View swatch(String id) {
        View v = new View(this);
        GradientDrawable d;
        if ("system".equals(id)) {
            d = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{0xFF0F1115, 0xFF0F1115, 0xFFF3F4F7, 0xFFF3F4F7});
        } else {
            d = new GradientDrawable();
            d.setColor("light".equals(id) ? 0xFFF3F4F7 : 0xFF0F1115);
        }
        d.setShape(GradientDrawable.OVAL);
        d.setStroke(dp(1), themed(R.attr.oFaint));
        v.setBackground(d);
        return v;
    }
}
