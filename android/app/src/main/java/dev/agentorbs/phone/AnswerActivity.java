package dev.agentorbs.phone;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.text.util.Linkify;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * An answer to read: a tap on it in the chat opens the whole written reply,
 * full screen and formatted (Markdown), with Listen to hear its spoken
 * version meanwhile. The text can be selected and copied; links open.
 */
public class AnswerActivity extends Activity implements Audio.Listener {
    private int applied; // the appearance this screen was drawn with
    private static final String ID = "orb";
    private static final String ENTRY = "entry";
    private static final String TITLE = "title";
    private static final String COLORS = "colors";
    private static final String SPOKEN = "spoken";
    private static final String REPLY = "reply";
    private static final String AT = "at";
    private static final String VOICE = "voice";
    private static final String THEME = "theme";

    private Audio audio;
    private String id;
    private String title = ""; // its orb's, and its colours: the bar shows them while it plays
    private int[] colors;
    private String entry;
    private String voice;
    private TextView listen;

    /** entry: the answer's id in the history (null: the latest); voice: its voice on the phone, if fetched. */
    static void open(Context c, String orbId, String entry, String title, int[] colors, String theme, String spoken,
                     String reply, long at, String voice) {
        c.startActivity(new Intent(c, AnswerActivity.class)
                .putExtra(ID, orbId).putExtra(ENTRY, entry).putExtra(TITLE, title).putExtra(COLORS, colors)
                .putExtra(THEME, theme).putExtra(SPOKEN, spoken).putExtra(REPLY, reply).putExtra(AT, at)
                .putExtra(VOICE, voice));
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this); // the chosen appearance, before anything is drawn
        Intent in = getIntent();
        id = in.getStringExtra(ID);
        entry = in.getStringExtra(ENTRY);
        voice = in.getStringExtra(VOICE);
        colors = in.getIntArrayExtra(COLORS);
        title = in.getStringExtra(TITLE) == null ? "" : in.getStringExtra(TITLE);
        if (colors == null || colors.length < 4) {
            colors = new int[]{0xFF0D7DFF, 0xFF47B8FF, 0xFFBDEDFF, 0xFFFAFCFA};
        }
        String spoken = in.getStringExtra(SPOKEN) == null ? "" : in.getStringExtra(SPOKEN);
        String reply = in.getStringExtra(REPLY) == null ? "" : in.getStringExtra(REPLY);
        long at = in.getLongExtra(AT, 0);
        audio = new Audio(this, this, this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(themed(R.attr.oBg));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(6), dp(12), dp(6));
        TextView back = text("‹", 30, themed(R.attr.oSoft));
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(40), dp(48)));
        Orb face = new Orb(); // the orb itself, as everywhere else: its sky, or its world
        face.id = id == null ? "" : id;
        face.title = title;
        face.theme = in.getStringExtra(THEME) == null ? "clouds" : in.getStringExtra(THEME);
        System.arraycopy(colors, 0, face.colors, 0, 4);
        OrbView dot = new OrbView(this);
        dot.setOrb(face);
        dot.setRestFps(15);
        bar.addView(dot, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(10), 0, 0, 0);
        TextView name = text(in.getStringExtra(TITLE) == null ? "" : in.getStringExtra(TITLE), 17, themed(R.attr.oText));
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(name);
        if (at > 0) {
            titles.addView(text(new SimpleDateFormat("d MMM, HH:mm", Locale.ENGLISH).format(new Date(at * 1000)), 12,
                    themed(R.attr.oFaint)));
        }
        bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        listen = text("▶  Listen", 14, themed(R.attr.oText));
        listen.setBackgroundResource(R.drawable.bg_pill);
        listen.setGravity(Gravity.CENTER);
        listen.setPadding(dp(14), 0, dp(14), 0);
        listen.setOnClickListener(v -> play());
        bar.addView(listen, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        root.addView(bar);

        ScrollView scroll = new ScrollView(this);
        TextView words = text("", 16, themed(R.attr.oText));
        words.setLineSpacing(0, 1.18f);
        words.setTextIsSelectable(true);
        words.setPadding(dp(20), dp(10), dp(20), dp(36));
        String body = reply.trim().isEmpty() ? spoken : reply;
        words.setText(Markdown.render(this, body, Look.accent(this)));
        words.setAutoLinkMask(Linkify.WEB_URLS); // after the text: its own links stay, a tap opens them
        scroll.addView(words);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        MiniPlayer.install(this, id); // its own answer has its Listen button
    }

    @Override
    protected void onResume() {
        super.onResume();
        Look.refresh(this, applied);
        WatchService.appInFront(this, true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        WatchService.appInFront(this, false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        audio.release();
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    /** Its spoken version: the latest at once if its voice is on the phone, an older one from the computer. */
    private void play() {
        audio.then(id, new java.util.ArrayList<>()); // nothing queued from before plays after it
        if (entry == null && voice != null && !voice.isEmpty()) {
            Orb orb = new Orb();
            orb.id = id;
            orb.voice = voice;
            orb.title = title;
            if (colors != null && colors.length >= 4) {
                System.arraycopy(colors, 0, orb.colors, 0, 4);
            }
            audio.play(orb);
        } else {
            audio.play(id, entry, title, colors);
        }
    }

    @Override
    public void onPlay(String key, String what) {
        switch (what) {
            case "preparing":
                listen.setText("Preparing…");
                break;
            case "playing":
                listen.setText("■  Stop");
                break;
            case "stopped":
            case "paused":
                listen.setText("▶  Listen");
                break;
            default:
                listen.setText("▶  Listen");
                Toast.makeText(this, what, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRecord(String orbId, boolean on) {
    }

    @Override
    public void onSent(String orbId, String message, String words) {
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
