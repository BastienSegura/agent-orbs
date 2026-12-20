package dev.agentorbs.phone;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Everything the orbs sent to the phone: by day, newest first, two a row as
 * cards (its preview, its name, its orb and time). A filter per orb; a tap
 * opens one, and a swipe there goes on through them.
 */
public class ArtifactsActivity extends Activity {
    private int applied; // the appearance this screen was drawn with
    static final String EXTRA_ORB = "orb"; // opened on one orb's artifacts

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private LinearLayout chips;
    private LinearLayout list;
    private TextView empty;
    private List<Artifact> all = new ArrayList<>();
    private String filter = ""; // an orb's id, or "" for all

    static void open(Context c, String orbId) {
        c.startActivity(new Intent(c, ArtifactsActivity.class).putExtra(EXTRA_ORB, orbId == null ? "" : orbId));
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this); // the chosen appearance, before anything is drawn
        filter = getIntent().getStringExtra(EXTRA_ORB) == null ? "" : getIntent().getStringExtra(EXTRA_ORB);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(themed(R.attr.oBg));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(10), dp(16), dp(4));
        TextView back = text("‹", 30, R.attr.oSoft);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(40), dp(48)));
        TextView title = text("Artifacts", 26, R.attr.oText);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title);
        root.addView(bar);

        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chips = new LinearLayout(this);
        chips.setPadding(dp(14), dp(4), dp(14), dp(8));
        chipScroll.addView(chips);
        root.addView(chipScroll);

        FrameLayout body = new FrameLayout(this);
        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(12), 0, dp(12), dp(24));
        scroll.addView(list);
        body.addView(scroll);
        empty = text("Loading…", 15, R.attr.oFaint);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(32), dp(32), dp(32), dp(32));
        body.addView(empty, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        MiniPlayer.install(this, "");
    }

    @Override
    protected void onResume() {
        super.onResume();
        Look.refresh(this, applied);
        WatchService.appInFront(this, true);
        Tasks.run(io, () -> {
            try {
                List<Artifact> found = Artifact.list(this, null);
                ui.post(() -> show(found));
            } catch (Exception e) {
                List<Artifact> saved = Artifact.saved(this, null); // as last listed: those kept on the phone open
                ui.post(() -> {
                    show(saved);
                    if (saved.isEmpty()) {
                        empty.setText("Laptop unreachable");
                    } else {
                        Toast.makeText(this, "Laptop unreachable", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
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

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(themed(color));
        return t;
    }

    private void show(List<Artifact> found) {
        all = found;
        drawChips();
        drawList();
    }

    private void drawChips() {
        chips.removeAllViews();
        Map<String, Artifact> orbs = new LinkedHashMap<>();
        for (Artifact a : all) {
            if (!orbs.containsKey(a.orb)) {
                orbs.put(a.orb, a);
            }
        }
        chips.addView(chip("All", null, ""));
        for (Artifact a : orbs.values()) {
            chips.addView(chip(a.title.isEmpty() ? "An orb" : a.title, a, a.orb));
        }
        chips.setVisibility(orbs.size() > 1 || !filter.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /** A filter: all, or one orb's (the orb itself beside its name). */
    private View chip(String label, Artifact of, String orb) {
        LinearLayout chip = new LinearLayout(this);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        if (of != null) {
            chip.addView(Gallery.orbOf(this, of, 26), new LinearLayout.LayoutParams(dp(26), dp(26)));
        }
        TextView t = text(label, 14, R.attr.oText);
        chip.addView(t);
        boolean on = orb.equals(filter);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(18));
        bg.setColor(on ? themed(R.attr.oChipOn) : themed(R.attr.oPanel));
        if (on) {
            bg.setStroke(dp(1), themed(R.attr.oSoft));
        }
        chip.setBackground(bg);
        chip.setPadding(of != null ? dp(4) : dp(14), 0, dp(14), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        lp.setMarginEnd(dp(8));
        chip.setLayoutParams(lp);
        chip.setOnClickListener(v -> {
            filter = orb;
            drawChips();
            drawList();
        });
        return chip;
    }

    private final List<Artifact> shownOrder = new ArrayList<>(); // the files as listed, top to bottom

    private void drawList() {
        list.removeAllViews();
        // by day, newest first; each day's files two a row, as cards
        Map<String, List<Artifact>> days = new LinkedHashMap<>();
        shownOrder.clear();
        List<Artifact> sorted = new ArrayList<>(all);
        sorted.sort((x, y) -> Long.compare(y.at, x.at));
        for (Artifact a : sorted) {
            if (filter.isEmpty() || filter.equals(a.orb)) {
                days.computeIfAbsent(dayLabel(a.at), d -> new ArrayList<>()).add(a);
            }
        }
        int gap = dp(10);
        int w = (getResources().getDisplayMetrics().widthPixels - list.getPaddingLeft() - list.getPaddingRight() - gap) / 2;
        for (Map.Entry<String, List<Artifact>> day : days.entrySet()) {
            TextView header = text(day.getKey().toUpperCase(Locale.ROOT), 12, R.attr.oFaint);
            header.setLetterSpacing(0.06f);
            header.setPadding(dp(6), dp(14), 0, dp(8));
            list.addView(header);
            List<Artifact> files = day.getValue();
            for (int i = 0; i < files.size(); i += 2) {
                LinearLayout row = new LinearLayout(this);
                for (int k = i; k < Math.min(i + 2, files.size()); k++) {
                    LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT);
                    at.setMarginEnd(k == i ? gap : 0);
                    row.addView(card(files.get(k), w), at);
                    shownOrder.add(files.get(k));
                }
                LinearLayout.LayoutParams rowAt = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                rowAt.bottomMargin = gap;
                list.addView(row, rowAt);
            }
        }
        empty.setVisibility(shownOrder.isEmpty() ? View.VISIBLE : View.GONE);
        empty.setText("No artifacts yet");
    }

    /** One file as a card: its preview, its name, its orb and when it came. */
    private View card(Artifact a, int w) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(themed(R.attr.oPanel));
        bg.setStroke(Math.max(1, dp(1) / 2), themed(R.attr.oCardStroke));
        card.setBackground(bg);
        card.setClipToOutline(true);
        int h = Math.round(w * 0.72f);
        card.addView(Gallery.tile(this, a, w, h, 0, false, io, ui), new LinearLayout.LayoutParams(w, h));
        TextView name = text(a.name, 14, R.attr.oText);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        name.setPadding(dp(12), dp(8), dp(12), 0);
        card.addView(name);
        LinearLayout meta = new LinearLayout(this);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        meta.setPadding(dp(4), 0, dp(12), dp(6));
        meta.addView(Gallery.orbOf(this, a, 28), new LinearLayout.LayoutParams(dp(28), dp(28)));
        TextView who = text(a.title.isEmpty() ? "An orb" : a.title, 12, R.attr.oSoft);
        who.setSingleLine();
        who.setEllipsize(TextUtils.TruncateAt.END);
        meta.addView(who, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        meta.addView(text(new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(a.at)), 12, R.attr.oFaint));
        card.addView(meta);
        card.setOnClickListener(v -> ArtifactActivity.open(this, a, shownOrder)); // a swipe goes on through the grid
        return card;
    }

    private String dayLabel(long at) {
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(at);
        Calendar now = Calendar.getInstance();
        if (then.get(Calendar.YEAR) == now.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)) {
            return "Today";
        }
        now.add(Calendar.DAY_OF_YEAR, -1);
        if (then.get(Calendar.YEAR) == now.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)) {
            return "Yesterday";
        }
        return new SimpleDateFormat("EEEE d MMMM", Locale.ENGLISH).format(new Date(at));
    }

    /** A square: the image's preview, or the kind's mark on the app's tile colours (the same for every orb). */
    static View preview(Context c, Artifact a, int px, ExecutorService io, Handler ui) {
        FrameLayout box = new FrameLayout(c);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Look.color(c, R.attr.oTileA), Look.color(c, R.attr.oTileB)});
        bg.setCornerRadius(px * 0.22f);
        box.setBackground(bg);
        box.setClipToOutline(true);
        TextView mark = new TextView(c); // its kind on a page drawn: PDF, MP4, ZIP… (no emoji)
        String ext = a.name.contains(".") ? a.name.substring(a.name.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT) : "FILE";
        mark.setText(ext.length() > 4 ? ext.substring(0, 4) : ext);
        mark.setTextSize(TypedValue.COMPLEX_UNIT_PX, px * 0.16f);
        mark.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        mark.setTextColor(Look.accent(c));
        mark.setGravity(Gravity.CENTER);
        GradientDrawable sheet = new GradientDrawable();
        sheet.setColor(0xFFFFFFFF);
        sheet.setCornerRadius(px * 0.06f);
        mark.setBackground(sheet);
        box.addView(mark, new FrameLayout.LayoutParams((int) (px * 0.46f), (int) (px * 0.6f), Gravity.CENTER));
        if ("image".equals(a.kind)) {
            ImageView image = new ImageView(c);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            box.addView(image, new FrameLayout.LayoutParams(px, px));
            try {
                Tasks.run(io, () -> {
                    Bitmap bitmap = a.thumb(c);
                    if (bitmap != null) {
                        ui.post(() -> {
                            image.setImageBitmap(bitmap);
                            mark.setVisibility(View.GONE);
                        });
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException closed) {
                // its screen closed meanwhile: the kind's mark stays
            }
        }
        return box;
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
