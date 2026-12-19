package dev.agentorbs.phone;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * The bar at the top of a screen while a voice message plays that the screen doesn't show, as in
 * WhatsApp: pause or go on, whose it is and where it is, ✕ to stop; a tap on it opens its chat. A thin
 * line under it fills as it plays. In the chat it plays in, the message itself shows it, so no bar.
 */
final class NowBar extends LinearLayout {
    private final String here; // the orb whose chat this screen is ("" for none)
    private final TextView play;
    private final View face;
    private final TextView title;
    private final TextView time;
    private final Line line;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable changed = this::refresh;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            if (getVisibility() == VISIBLE) {
                ui.postDelayed(this, 250);
            }
        }
    };

    /** Puts the bar at the top of the activity's screen (here: the orb whose chat it is, or ""). */
    static void install(Activity a, String here) {
        ViewGroup content = a.findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0) {
            return;
        }
        View root = content.getChildAt(0);
        content.removeView(root);
        LinearLayout column = new LinearLayout(a);
        column.setOrientation(VERTICAL);
        column.setFitsSystemWindows(root.getFitsSystemWindows()); // the system bars' room goes above the bar
        root.setFitsSystemWindows(false);
        column.setBackgroundColor(Look.color(a, R.attr.oBg));
        column.addView(new NowBar(a, here), new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        column.addView(root, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        content.addView(column, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private NowBar(Context c, String here) {
        super(c);
        this.here = here == null ? "" : here;
        setOrientation(VERTICAL);
        setBackgroundColor(Look.color(c, R.attr.oPanel));
        setVisibility(GONE);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(6), dp(6), dp(6));
        play = text(c, "▶", 18, Look.accent(c));
        play.setGravity(Gravity.CENTER);
        play.setOnClickListener(v -> {
            if (Audio.nowPaused()) {
                Audio.resume();
            } else {
                Audio.pause();
            }
        });
        row.addView(play, new LayoutParams(dp(44), dp(44)));
        face = new View(c);
        LayoutParams faceAt = new LayoutParams(dp(32), dp(32));
        faceAt.setMarginEnd(dp(12));
        row.addView(face, faceAt);
        LinearLayout words = new LinearLayout(c);
        words.setOrientation(VERTICAL);
        title = text(c, "", 15, Look.color(c, R.attr.oText));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        time = text(c, "", 12, Look.color(c, R.attr.oFaint));
        words.addView(title);
        words.addView(time);
        row.addView(words, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        TextView close = text(c, "✕", 18, Look.color(c, R.attr.oSoft));
        close.setGravity(Gravity.CENTER);
        close.setOnClickListener(v -> Audio.stopAll());
        row.addView(close, new LayoutParams(dp(44), dp(44)));
        View.OnClickListener open = v -> { // back to its chat
            String orb = Audio.nowOrb();
            if (!orb.isEmpty()) {
                c.startActivity(new Intent(c, OrbActivity.class).putExtra(OrbActivity.EXTRA_ID, orb));
            }
        };
        words.setOnClickListener(open);
        face.setOnClickListener(open);
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        line = new Line(c);
        addView(line, new LayoutParams(LayoutParams.MATCH_PARENT, dp(2)));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        Audio.watch(changed);
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        Audio.unwatch(changed);
        ui.removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    private void refresh() {
        String now = Audio.now();
        boolean show = now != null && !Audio.nowOrb().equals(here);
        boolean was = getVisibility() == VISIBLE;
        setVisibility(show ? VISIBLE : GONE);
        if (!show) {
            ui.removeCallbacks(tick);
            return;
        }
        if (!was) {
            ui.removeCallbacks(tick);
            ui.postDelayed(tick, 250);
        }
        play.setText(Audio.nowPaused() ? "▶" : OrbActivity.PAUSE);
        String name = Audio.nowTitle().isEmpty() ? "An orb" : Audio.nowTitle();
        title.setText(now.startsWith("clip:") ? "You · " + name : name);
        int[] t = Audio.times();
        time.setText(clock(t[0]) + " / " + clock(t[1]));
        line.set(Audio.progress());
        int[] colors = Audio.nowColors();
        if (colors != null && colors.length >= 3) {
            GradientDrawable ball = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{colors[2], colors[1], colors[0]});
            ball.setShape(GradientDrawable.OVAL);
            ball.setGradientType(GradientDrawable.RADIAL_GRADIENT);
            ball.setGradientRadius(dp(22));
            ball.setGradientCenter(0.35f, 0.3f);
            face.setBackground(ball);
        }
    }

    private static String clock(int ms) {
        int s = Math.max(0, Math.round(ms / 1000f));
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private static TextView text(Context c, String words, int sp, int color) {
        TextView t = new TextView(c);
        t.setText(words);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** How far it has played: a thin line in the accent, as wide as that. */
    private static final class Line extends View {
        private final Paint paint = new Paint();
        private float at;

        Line(Context c) {
            super(c);
            paint.setColor(Look.accent(c));
        }

        void set(float at) {
            if (at != this.at) {
                this.at = at;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawRect(0, 0, getWidth() * at, getHeight(), paint);
        }
    }
}
