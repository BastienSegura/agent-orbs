package dev.agentorbs.phone;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * Small cards for what goes with a prompt and what an orb sends: a picture shows itself, a video its
 * first frame and length, a PDF its first page, a voice message its wave and first words, a typed
 * message its words, any other file its kind; the name under it on one line. In a row, they scroll
 * sideways. No emoji anywhere: previews, or shapes drawn here.
 */
final class Cards {
    static final int W = 92; // dp
    static final int H = 114;

    /** Pictures kept on the phone for cards (a sent photo's preview), by path. */
    private static final android.util.LruCache<String, Bitmap> KEPT = new android.util.LruCache<String, Bitmap>(
            (int) Math.min(48L << 20, Runtime.getRuntime().maxMemory() / 8)) { // by their size: a sharp one weighs more
        @Override
        protected int sizeOf(String key, Bitmap b) {
            return b.getByteCount();
        }
    };

    private Cards() {
    }

    /** A preview kept on the phone, decoded once. */
    static Bitmap kept(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        Bitmap hit = KEPT.get(path);
        if (hit == null && new File(path).isFile()) {
            hit = BitmapFactory.decodeFile(path);
            if (hit != null) {
                KEPT.put(path, hit);
            }
        }
        return hit;
    }

    /**
     * A picture sent from the phone, sharp at about `side` px on its long side: from the full picture kept on the
     * phone when there is one (else its small preview), decoded once.
     */
    static Bitmap sharp(JSONObject m, int side) {
        String path = m.optString("view");
        if (path.isEmpty() || !new File(path).isFile()) {
            return kept(m.optString("thumb"));
        }
        String key = path + "@" + side;
        Bitmap hit = KEPT.get(key);
        if (hit == null) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, opts);
            int sample = 1;
            while (Math.max(opts.outWidth, opts.outHeight) / (sample * 2) >= side) {
                sample *= 2;
            }
            opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            hit = BitmapFactory.decodeFile(path, opts);
            if (hit == null) {
                return kept(m.optString("thumb"));
            }
            KEPT.put(key, hit);
        }
        return hit;
    }

    /** A picture's own width and height (its full copy's, else its preview's); {1, 1} if unknown. */
    private static int[] shapeOf(JSONObject m) {
        for (String key : new String[]{"view", "thumb"}) {
            String path = m.optString(key);
            if (!path.isEmpty() && new File(path).isFile()) {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, opts);
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    return new int[]{opts.outWidth, opts.outHeight};
                }
            }
        }
        return new int[]{1, 1};
    }

    static int dp(Activity a, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.getResources().getDisplayMetrics());
    }

    /** A row of cards that scrolls sideways; alignEnd: yours (right), else the orb's (left). */
    static HorizontalScrollView row(Activity a, List<View> cards, boolean alignEnd) {
        HorizontalScrollView scroll = new HorizontalScrollView(a);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        LinearLayout line = new LinearLayout(a);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setPadding(dp(a, 12), 0, dp(a, 12), 0);
        for (View card : cards) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(a, W), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(a, 8));
            line.addView(card, lp);
        }
        scroll.addView(line);
        FrameLayout.LayoutParams fill = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        if (alignEnd) { // yours start at the right, as your messages do, and scroll back to the left
            once(scroll, () -> toEnd(scroll));
            line.setMinimumWidth(a.getResources().getDisplayMetrics().widthPixels);
            line.setGravity(Gravity.END);
        }
        return scroll;
    }

    // one line: the queued row's chips, and the voice pills ------------------------------------------------------------
    static final int CHIP = 44; // dp: a chip's height in the queued row

    /** A colour between two (0: the first, 1: the second). */
    private static int mix(int x, int y, float t) {
        return Color.rgb(Math.round(Color.red(x) + (Color.red(y) - Color.red(x)) * t),
                Math.round(Color.green(x) + (Color.green(y) - Color.green(x)) * t),
                Math.round(Color.blue(x) + (Color.blue(y) - Color.blue(x)) * t));
    }

    private static GradientDrawable roundRect(int fill, float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(radius);
        shape.setColor(fill);
        return shape;
    }

    private static int[] peaksOf(JSONObject m, int bars) {
        JSONArray p = m.optJSONArray("peaks");
        int[] peaks = new int[p == null ? 0 : Math.min(bars, p.length())];
        for (int i = 0; i < peaks.length; i++) {
            peaks[i] = p.optInt(i * Math.max(1, p.length() / bars));
        }
        return peaks;
    }

    private static String clock(long ms) {
        long s = Math.round(ms / 1000.0);
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    /**
     * A voice message in one line: ▶, its wave (it fills with the accent as it plays, no dot), its length.
     * stretch: the wave takes the room it is given (in the frame above a prompt); else a fixed width.
     */
    static LinearLayout voicePill(Activity a, JSONObject m, int heightDp, boolean stretch) {
        LinearLayout pill = new LinearLayout(a);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(a, 12), 0, dp(a, 12), 0);
        pill.setMinimumHeight(dp(a, heightDp));
        pill.setBackground(roundRect(Look.color(a, R.attr.oBubbleMe), dp(a, heightDp / 2f)));
        ImageView play = new ImageView(a);
        play.setImageResource(R.drawable.ic_play);
        play.setColorFilter(Look.accent(a));
        pill.addView(play, new LinearLayout.LayoutParams(dp(a, 14), dp(a, 14)));
        WaveView wave = new WaveView(a);
        wave.set(peaksOf(m, stretch ? 36 : 16), Look.accent(a), Look.restBars(a), 0);
        wave.hideDot(); // as it plays, its bars take the accent colour, nothing more
        wave.setTag("clip:" + m.optString("file")); // what plays it: the chat colours it as it goes
        LinearLayout.LayoutParams wl = stretch ? new LinearLayout.LayoutParams(0, dp(a, 22), 1)
                : new LinearLayout.LayoutParams(dp(a, 76), dp(a, 22));
        wl.setMarginStart(dp(a, 10));
        wl.setMarginEnd(dp(a, 10));
        pill.addView(wave, wl);
        TextView length = new TextView(a);
        length.setText(clock(m.optLong("ms")));
        length.setTextSize(12);
        length.setTextColor(Look.color(a, R.attr.oSoft));
        pill.addView(length);
        return pill;
    }

    /** A typed message in a pill: its words (one line in the queued row, up to three above a prompt). */
    private static TextView textPill(Activity a, JSONObject m, int heightDp, int lines) {
        TextView words = new TextView(a);
        words.setText(m.optString("text"));
        words.setTextSize(13);
        words.setTextColor(Look.color(a, R.attr.oText));
        words.setMaxLines(lines);
        words.setEllipsize(TextUtils.TruncateAt.END);
        words.setGravity(Gravity.CENTER_VERTICAL);
        words.setMinHeight(dp(a, heightDp));
        words.setPadding(dp(a, 14), dp(a, 6), dp(a, 14), dp(a, 6));
        words.setBackground(roundRect(Look.color(a, R.attr.oBubbleMe), dp(a, Math.min(heightDp / 2f, 18))));
        return words;
    }

    /** A document in a pill: its kind on a small page, its name. */
    private static LinearLayout filePill(Activity a, JSONObject m, int heightDp) {
        LinearLayout pill = new LinearLayout(a);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(a, 8), 0, dp(a, 14), 0);
        pill.setMinimumHeight(dp(a, heightDp));
        GradientDrawable shape = roundRect(Look.color(a, R.attr.oPanel), dp(a, heightDp / 2f));
        shape.setStroke(Math.max(1, dp(a, 1)), Look.color(a, R.attr.oCardStroke));
        pill.setBackground(shape);
        String name = m.optString("name", "File");
        TextView kind = new TextView(a);
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT) : "FILE";
        kind.setText(ext.length() > 4 ? ext.substring(0, 4) : ext);
        kind.setTextSize(9);
        kind.setTypeface(Typeface.DEFAULT_BOLD);
        kind.setTextColor(Look.accent(a));
        kind.setGravity(Gravity.CENTER);
        kind.setBackground(roundRect(Look.color(a, R.attr.oTileA), dp(a, 5)));
        pill.addView(kind, new LinearLayout.LayoutParams(dp(a, 28), dp(a, 32)));
        TextView label = new TextView(a);
        label.setText(name);
        label.setTextSize(13);
        label.setTextColor(Look.color(a, R.attr.oText));
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        label.setMaxWidth(dp(a, 160));
        label.setPadding(dp(a, 8), 0, 0, 0);
        pill.addView(label);
        return pill;
    }

    /** A photo or a video as a tile: its preview kept on the phone (a video: a play mark and its length). */
    private static FrameLayout mediaTile(Activity a, JSONObject m, float radiusDp) {
        return mediaTile(a, m, radiusDp, 0);
    }

    /** sharpPx: shown big, from the full picture at about this many px (0: its small preview is enough). */
    private static FrameLayout mediaTile(Activity a, JSONObject m, float radiusDp, int sharpPx) {
        FrameLayout tile = new FrameLayout(a);
        tile.setBackground(roundRect(Look.color(a, R.attr.oTileA), dp(a, radiusDp)));
        tile.setClipToOutline(true);
        Bitmap thumb = sharpPx > 0 ? sharp(m, sharpPx) : kept(m.optString("thumb"));
        if (thumb == null && !m.optString("view").isEmpty()) {
            thumb = sharp(m, 480); // its small preview is gone: from the full picture
        }
        if (thumb != null) {
            ImageView view = new ImageView(a);
            view.setScaleType(ImageView.ScaleType.CENTER_CROP);
            view.setImageBitmap(thumb);
            tile.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (m.optString("mime").startsWith("video/")) {
            if (radiusDp >= 14) {
                playMark(a, tile, m.optLong("ms"));
            } else { // a chip: a small mark, no length
                ImageView play = new ImageView(a);
                play.setImageResource(R.drawable.ic_play);
                play.setColorFilter(0xFF15171C);
                play.setPadding(dp(a, 5), dp(a, 5), dp(a, 4), dp(a, 5));
                GradientDrawable disc = new GradientDrawable();
                disc.setShape(GradientDrawable.OVAL);
                disc.setColor(0xEBFFFFFF);
                play.setBackground(disc);
                tile.addView(play, new FrameLayout.LayoutParams(dp(a, 20), dp(a, 20), Gravity.CENTER));
            }
        }
        return tile;
    }

    /**
     * A picture or a video shown as one: its preview is on the phone (or is being made, just sent). One sent
     * before the phone kept previews (0.53 and older) shows as a document, by its name, rather than empty.
     */
    private static boolean isMedia(JSONObject m) {
        String mime = m.optString("mime");
        if (!("photo".equals(m.optString("kind")) || mime.startsWith("image/") || mime.startsWith("video/"))) {
            return false;
        }
        for (String key : new String[]{"thumb", "view"}) {
            String path = m.optString(key);
            if (!path.isEmpty() && new File(path).isFile()) {
                return true;
            }
        }
        return System.currentTimeMillis() - m.optLong("at") < 120_000; // its preview is on its way
    }

    /**
     * A chip of the queued row, one line high: a voice pill, a typed message's words, a picture's square, a
     * document's name. remove: its ✕ (a white disc on its corner); tap: what a tap does.
     */
    static View chip(Activity a, JSONObject m, Runnable remove, View.OnClickListener tap) {
        String kind = m.optString("kind");
        View body;
        if ("voice".equals(kind)) {
            body = voicePill(a, m, CHIP, false);
        } else if ("text".equals(kind)) {
            TextView words = textPill(a, m, CHIP, 1);
            words.setMaxWidth(dp(a, 190));
            body = words;
        } else if (isMedia(m)) {
            body = mediaTile(a, m, 12);
        } else {
            body = filePill(a, m, CHIP);
        }
        FrameLayout chip = new FrameLayout(a); // room above and right for the ✕ on its corner
        chip.setClipChildren(false);
        chip.setClipToPadding(false);
        chip.setPadding(0, dp(a, 7), dp(a, 7), 0);
        boolean square = isMedia(m) && !"voice".equals(kind);
        chip.addView(body, new FrameLayout.LayoutParams(square ? dp(a, CHIP) : ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(a, CHIP)));
        if (tap != null) {
            body.setOnClickListener(tap);
        }
        if (remove != null) {
            ImageView x = new ImageView(a);
            x.setImageResource(R.drawable.ic_close);
            x.setColorFilter(0xFF15171C);
            x.setPadding(dp(a, 3), dp(a, 3), dp(a, 3), dp(a, 3));
            GradientDrawable disc = new GradientDrawable();
            disc.setShape(GradientDrawable.OVAL);
            disc.setColor(0xFFFFFFFF);
            x.setBackground(disc);
            x.setElevation(dp(a, 3));
            x.setContentDescription("Remove");
            x.setOnClickListener(v -> remove.run());
            chip.addView(x, new FrameLayout.LayoutParams(dp(a, 19), dp(a, 19), Gravity.TOP | Gravity.END));
        }
        return chip;
    }

    /** The queued row: its chips in one line that scrolls sideways. */
    static HorizontalScrollView chipRow(Activity a, List<View> chips) {
        HorizontalScrollView scroll = new HorizontalScrollView(a);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        LinearLayout line = new LinearLayout(a);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setClipChildren(false);
        line.setPadding(dp(a, 12), 0, dp(a, 12), 0);
        for (View chip : chips) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(a, 6));
            line.addView(chip, lp);
        }
        scroll.addView(line);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    // the bag: what went with a prompt, in one light frame above it -----------------------------------------------------
    private static final int GAP = 6; // dp between the things in the bag

    private static View inBag(Activity a, JSONObject m, java.util.function.Function<JSONObject, View.OnClickListener> tapOf) {
        String kind = m.optString("kind");
        View v = "voice".equals(kind) ? voicePill(a, m, 40, true)
                : "text".equals(kind) ? textPill(a, m, 40, 3) : filePill(a, m, 40);
        View.OnClickListener tap = tapOf.apply(m);
        if (tap != null) {
            v.setOnClickListener(tap);
        }
        return v;
    }

    private static View tileIn(Activity a, JSONObject m, java.util.function.Function<JSONObject, View.OnClickListener> tapOf) {
        FrameLayout tile = mediaTile(a, m, 14);
        View.OnClickListener tap = tapOf.apply(m);
        if (tap != null) {
            tile.setOnClickListener(tap);
        }
        return tile;
    }

    /**
     * Voice messages, words and documents under one another; three voice messages or more go three a row
     * (a long run of them reads as a grid, not a wall), their places kept the same size.
     */
    private static void pillRows(Activity a, LinearLayout into, List<JSONObject> pills,
                                 java.util.function.Function<JSONObject, View.OnClickListener> tapOf) {
        int voices = 0;
        for (JSONObject m : pills) {
            voices += "voice".equals(m.optString("kind")) ? 1 : 0;
        }
        boolean grid = voices >= 3;
        LinearLayout row = null;
        for (JSONObject m : pills) {
            boolean voice = "voice".equals(m.optString("kind"));
            if (grid && voice) {
                if (row == null || row.getChildCount() == 3) {
                    row = new LinearLayout(a);
                    LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (into.getChildCount() > 0) {
                        rl.topMargin = dp(a, GAP);
                    }
                    into.addView(row, rl);
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                if (row.getChildCount() > 0) {
                    lp.setMarginStart(dp(a, GAP));
                }
                LinearLayout pill = voicePill(a, m, 40, true);
                pill.setPadding(dp(a, 10), 0, dp(a, 10), 0);
                View.OnClickListener tap = tapOf.apply(m);
                if (tap != null) {
                    pill.setOnClickListener(tap);
                }
                row.addView(pill, lp);
                continue;
            }
            fillRow(a, row);
            row = null;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (into.getChildCount() > 0) {
                lp.topMargin = dp(a, GAP);
            }
            into.addView(inBag(a, m, tapOf), lp);
        }
        fillRow(a, row);
    }

    /** A row of voice messages short of three: empty places, so each keeps the size of the others. */
    private static void fillRow(Activity a, LinearLayout row) {
        while (row != null && row.getChildCount() < 3) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, 1, 1);
            lp.setMarginStart(dp(a, GAP));
            row.addView(new View(a), lp);
        }
    }

    /** Pictures in rows: n per row, each `heightDp` high, sharing the width. */
    private static void tileRows(Activity a, LinearLayout into, List<JSONObject> media, int from, int perRow,
                                 int heightDp, java.util.function.Function<JSONObject, View.OnClickListener> tapOf) {
        for (int i = from; i < media.size(); i += perRow) {
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int k = 0; k < perRow; k++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(a, heightDp), 1);
                if (k > 0) {
                    lp.setMarginStart(dp(a, GAP));
                }
                if (i + k < media.size()) {
                    row.addView(tileIn(a, media.get(i + k), tapOf), lp);
                } else {
                    row.addView(new View(a), lp); // the row's last places stay empty, the tiles keep their size
                }
            }
            LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (into.getChildCount() > 0) {
                rl.topMargin = dp(a, GAP);
            }
            into.addView(row, rl);
        }
    }

    /**
     * What went with a prompt, right above it. A few (up to four, three pictures at most): each at its own size
     * (loose). More: in one light frame across the width: the first picture big at
     * the left, the voice messages, typed words and documents stacked beside it, the next picture under them,
     * any more in rows below. Without pictures, the pills stacked; without pills, the pictures in rows.
     */
    static View bag(Activity a, List<JSONObject> items, java.util.function.Function<JSONObject, View.OnClickListener> tapOf) {
        List<JSONObject> media = new java.util.ArrayList<>();
        List<JSONObject> pills = new java.util.ArrayList<>();
        for (JSONObject m : items) {
            (isMedia(m) && !"voice".equals(m.optString("kind")) ? media : pills).add(m);
        }
        if (media.size() <= 3 && items.size() <= 4) {
            return loose(a, media, pills, tapOf); // a few: each at its own size; the frame is for many
        }
        LinearLayout frame = new LinearLayout(a);
        frame.setOrientation(LinearLayout.VERTICAL);
        frame.setPadding(dp(a, GAP), dp(a, GAP), dp(a, GAP), dp(a, GAP));
        frame.setBackground(roundRect(mix(Look.color(a, R.attr.oBg), Look.color(a, R.attr.oBubbleMe), 0.55f), dp(a, 20)));
        if (media.isEmpty()) {
            pillRows(a, frame, pills, tapOf);
        } else if (pills.isEmpty()) {
            if (media.size() == 1) {
                tileRows(a, frame, media, 0, 1, 190, tapOf);
            } else {
                tileRows(a, frame, media.subList(0, 2), 0, 2, 150, tapOf);
                tileRows(a, frame, media, 2, 3, 104, tapOf);
            }
        } else {
            int columnDp = pills.size() * (40 + GAP) - GAP + (media.size() > 1 ? 110 + GAP : 0);
            if (columnDp < 120) { // too little beside a picture: the pictures first, across, the pills under them
                if (media.size() == 1) {
                    tileRows(a, frame, media, 0, 1, 170, tapOf);
                } else {
                    tileRows(a, frame, media.subList(0, 2), 0, 2, 140, tapOf);
                    tileRows(a, frame, media, 2, 3, 104, tapOf);
                }
                pillRows(a, frame, pills, tapOf);
                return frame;
            }
            LinearLayout top = new LinearLayout(a); // the first picture beside the pills, as tall as they are
            top.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout column = new LinearLayout(a);
            column.setOrientation(LinearLayout.VERTICAL);
            for (JSONObject m : pills) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                if (column.getChildCount() > 0) {
                    lp.topMargin = dp(a, GAP);
                }
                column.addView(inBag(a, m, tapOf), lp);
            }
            if (media.size() > 1) { // the next picture under the pills, across their width
                tileRows(a, column, media.subList(1, 2), 0, 1, 110, tapOf);
            }
            View first = tileIn(a, media.get(0), tapOf);
            LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(0, dp(a, columnDp), 42);
            fl.setMarginEnd(dp(a, GAP));
            top.addView(first, fl);
            top.addView(column, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 58));
            frame.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            tileRows(a, frame, media, 2, 3, 104, tapOf); // any more: in rows of three under all of it
        }
        return frame;
    }

    /**
     * A few things that went with a prompt, at your side, each at its own size, with no frame (as WhatsApp
     * shows them): one picture in its own shape, sharp; two or three side by side; voice messages, words and
     * documents at a natural width, one under the other.
     */
    private static View loose(Activity a, List<JSONObject> media, List<JSONObject> pills,
                              java.util.function.Function<JSONObject, View.OnClickListener> tapOf) {
        LinearLayout column = new LinearLayout(a);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.END);
        if (media.isEmpty()) { // only voices, words, documents: in the light frame, hugging them, as attachments
            column.setPadding(dp(a, GAP), dp(a, GAP), dp(a, GAP), dp(a, GAP));
            column.setBackground(roundRect(mix(Look.color(a, R.attr.oBg), Look.color(a, R.attr.oBubbleMe), 0.55f), dp(a, 20)));
            LinearLayout wrap = new LinearLayout(a); // at your side, only as wide as they are
            wrap.setGravity(Gravity.END);
            wrap.addView(column, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            fillLoose(a, column, media, pills, tapOf);
            return wrap;
        }
        fillLoose(a, column, media, pills, tapOf);
        return column;
    }

    private static void fillLoose(Activity a, LinearLayout column, List<JSONObject> media, List<JSONObject> pills,
                                  java.util.function.Function<JSONObject, View.OnClickListener> tapOf) {
        if (media.size() == 1) {
            JSONObject m = media.get(0);
            int[] shape = shapeOf(m);
            float aspect = shape[0] / (float) shape[1];
            int maxW = dp(a, 240), maxH = dp(a, 300);
            int w, h;
            if (aspect >= 1) { // wide: as wide as allowed, its height follows
                w = maxW;
                h = Math.max(dp(a, 110), Math.round(w / aspect));
            } else { // tall (a screenshot): as tall as allowed, its width follows
                h = maxH;
                w = Math.min(maxW, Math.max(dp(a, 120), Math.round(h * aspect)));
            }
            FrameLayout tile = mediaTile(a, m, 15, Math.max(w, h));
            View.OnClickListener tap = tapOf.apply(m);
            if (tap != null) {
                tile.setOnClickListener(tap);
            }
            FrameLayout bubble = bubble(a); // in your bubble's colour, as WhatsApp frames a photo: a light one shows
            bubble.addView(tile, new FrameLayout.LayoutParams(w, h));
            column.addView(bubble, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)); // only as wide as the picture, at your side
        } else if (media.size() > 1) {
            LinearLayout row = new LinearLayout(a);
            int side = dp(a, media.size() == 2 ? 132 : 104);
            for (int k = 0; k < media.size(); k++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(side, side);
                if (k > 0) {
                    lp.setMarginStart(dp(a, GAP));
                }
                row.addView(tileIn(a, media.get(k), tapOf), lp);
            }
            FrameLayout bubble = bubble(a);
            bubble.addView(row);
            column.addView(bubble, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        for (JSONObject m : pills) {
            String kind = m.optString("kind");
            View v;
            int width = ViewGroup.LayoutParams.WRAP_CONTENT;
            if ("voice".equals(kind)) {
                v = voicePill(a, m, 40, true);
                width = dp(a, 220);
            } else if ("text".equals(kind)) {
                TextView words = textPill(a, m, 40, 3);
                words.setMaxWidth(dp(a, 260));
                v = words;
            } else {
                v = filePill(a, m, 40);
            }
            View.OnClickListener tap = tapOf.apply(m);
            if (tap != null) {
                v.setOnClickListener(tap);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (column.getChildCount() > 0) {
                lp.topMargin = dp(a, GAP);
            }
            column.addView(v, lp);
        }
    }

    /** A thin frame in your bubble's colour around pictures you sent. */
    private static FrameLayout bubble(Activity a) {
        FrameLayout bubble = new FrameLayout(a);
        bubble.setBackground(roundRect(Look.color(a, R.attr.oBubbleMe), dp(a, 18)));
        bubble.setPadding(dp(a, 3), dp(a, 3), dp(a, 3), dp(a, 3));
        return bubble;
    }

    /** Runs once the row is laid out, before it is drawn: a scroll then lands where it should, unseen. */
    static void once(View row, Runnable then) {
        row.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                row.getViewTreeObserver().removeOnPreDrawListener(this);
                then.run();
                return true;
            }
        });
    }

    /** A row scrolled to its last card. */
    static void toEnd(HorizontalScrollView row) {
        View line = row.getChildAt(0);
        if (line != null) {
            row.scrollTo(Math.max(0, line.getWidth() - row.getWidth()), 0);
        }
    }

    /** The card's frame: rounded, its content clipped to the corners. */
    private static FrameLayout frame(Activity a, int fill) {
        FrameLayout box = new FrameLayout(a);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(a, 14));
        shape.setColor(fill);
        shape.setStroke(Math.max(1, dp(a, 1) / 2), Look.color(a, R.attr.oCardStroke));
        box.setBackground(shape);
        box.setClipToOutline(true);
        return box;
    }

    /** Recolours a card, keeping its rounded corners (a plain colour would square them). */
    private static void fill(FrameLayout box, int color) {
        if (box.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) box.getBackground()).setColor(color);
        } else {
            box.setBackgroundColor(color);
        }
    }

    private static LinearLayout holder(Activity a, FrameLayout box, String name, String meta) {
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.addView(box, new LinearLayout.LayoutParams(dp(a, W), dp(a, H)));
        if (name.isEmpty() && (meta == null || meta.isEmpty())) {
            return card; // a picture, a voice, a text: no label under it
        }
        TextView label = new TextView(a);
        label.setText(name);
        label.setTextSize(11);
        label.setTextColor(Look.color(a, R.attr.oSoft));
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(dp(a, 2), dp(a, 4), dp(a, 2), 0);
        card.addView(label);
        if (meta != null && !meta.isEmpty()) {
            TextView more = new TextView(a);
            more.setText(meta);
            more.setTextSize(10);
            more.setTextColor(Look.color(a, R.attr.oFaint));
            more.setSingleLine();
            more.setPadding(dp(a, 2), 0, dp(a, 2), 0);
            card.addView(more);
        }
        return card;
    }

    /** The small ✕ in a card's corner: a white disc, a dark cross, a soft shadow to read on any picture. */
    private static void removable(Activity a, FrameLayout box, Runnable remove) {
        ImageView x = new ImageView(a);
        x.setImageResource(R.drawable.ic_close);
        x.setColorFilter(0xFF15171C);
        x.setPadding(dp(a, 4), dp(a, 4), dp(a, 4), dp(a, 4));
        GradientDrawable disc = new GradientDrawable();
        disc.setShape(GradientDrawable.OVAL);
        disc.setColor(0xFFFFFFFF);
        x.setBackground(disc);
        x.setElevation(dp(a, 3));
        x.setContentDescription("Remove");
        x.setOnClickListener(v -> remove.run());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(a, 22), dp(a, 22), Gravity.TOP | Gravity.END);
        lp.setMargins(0, dp(a, 5), dp(a, 5), 0);
        box.addView(x, lp);
    }

    private static void playMark(Activity a, FrameLayout box, long ms) {
        ImageView play = new ImageView(a);
        play.setImageResource(R.drawable.ic_play);
        play.setColorFilter(0xFF15171C);
        play.setPadding(dp(a, 8), dp(a, 8), dp(a, 6), dp(a, 8));
        GradientDrawable disc = new GradientDrawable();
        disc.setShape(GradientDrawable.OVAL);
        disc.setColor(0xEBFFFFFF);
        play.setBackground(disc);
        box.addView(play, new FrameLayout.LayoutParams(dp(a, 32), dp(a, 32), Gravity.CENTER));
        if (ms > 0) {
            TextView length = new TextView(a);
            long s = Math.round(ms / 1000.0);
            length.setText(String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60));
            length.setTextColor(0xFFFFFFFF);
            length.setTextSize(11);
            length.setTypeface(Typeface.DEFAULT_BOLD);
            length.setShadowLayer(4, 0, 1, 0x99000000);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
            lp.setMargins(0, 0, dp(a, 8), dp(a, 6));
            box.addView(length, lp);
        }
    }

    /** Any file without a preview: a page drawn, with its kind on it (PDF, ZIP, TXT…). */
    private static void fileShape(Activity a, FrameLayout box, String name) {
        fill(box, Look.color(a, R.attr.oTileA));
        TextView page = new TextView(a);
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT) : "FILE";
        page.setText(ext.length() > 4 ? ext.substring(0, 4) : ext);
        page.setTextColor(Look.accent(a));
        page.setTypeface(Typeface.DEFAULT_BOLD);
        page.setTextSize(12);
        page.setGravity(Gravity.CENTER);
        GradientDrawable sheet = new GradientDrawable();
        sheet.setColor(0xFFFFFFFF);
        sheet.setCornerRadius(dp(a, 6));
        page.setBackground(sheet);
        box.addView(page, new FrameLayout.LayoutParams(dp(a, 40), dp(a, 52), Gravity.CENTER));
    }

    private static ImageView picture(Activity a, FrameLayout box, Bitmap bitmap, boolean whole) {
        ImageView view = new ImageView(a);
        view.setScaleType(whole ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER_CROP);
        view.setImageBitmap(bitmap);
        if (whole) {
            view.setBackgroundColor(0xFFFFFFFF);
        }
        box.addView(view, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return view;
    }

    /**
     * Something of yours (a Sent message): what is queued (remove: its ✕), or what went with a prompt.
     * tap: what a tap does (plays a voice message), or null.
     */
    static View sent(Activity a, JSONObject m, Runnable remove, View.OnClickListener tap) {
        String kind = m.optString("kind");
        String name;
        FrameLayout box;
        int bubble = Look.color(a, R.attr.oBubbleMe);
        if ("voice".equals(kind)) { // its wave, its length, its first words
            box = frame(a, bubble);
            LinearLayout inside = new LinearLayout(a);
            inside.setOrientation(LinearLayout.VERTICAL);
            inside.setPadding(dp(a, 9), dp(a, 8), dp(a, 9), dp(a, 6));
            TextView top = new TextView(a);
            long s = Math.round(m.optLong("ms") / 1000.0);
            top.setText(String.format(Locale.ROOT, "▶  %d:%02d", s / 60, s % 60));
            top.setTextColor(Look.accent(a));
            top.setTextSize(11);
            inside.addView(top);
            WaveView wave = new WaveView(a);
            JSONArray p = m.optJSONArray("peaks");
            int[] peaks = new int[p == null ? 0 : Math.min(18, p.length())];
            for (int i = 0; i < peaks.length; i++) {
                peaks[i] = p.optInt(i * Math.max(1, p.length() / 18));
            }
            wave.set(peaks, Look.accent(a), Look.restBars(a), 0);
            wave.hideDot(); // as it plays, its bars take the accent colour, nothing more
            wave.setTag("clip:" + m.optString("file")); // what plays it: the chat colours it as it goes
            LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 24));
            wl.topMargin = dp(a, 4);
            inside.addView(wave, wl);
            TextView words = new TextView(a);
            words.setText(m.optString("text"));
            words.setTextSize(11);
            words.setTextColor(Look.color(a, R.attr.oText));
            words.setMaxLines(3);
            words.setEllipsize(TextUtils.TruncateAt.END);
            words.setPadding(0, dp(a, 4), 0, 0);
            inside.addView(words);
            box.addView(inside);
            name = ""; // its wave says it
        } else if ("text".equals(kind)) { // its words
            box = frame(a, bubble);
            TextView words = new TextView(a);
            words.setText(m.optString("text"));
            words.setTextSize(11);
            words.setTextColor(Look.color(a, R.attr.oText));
            words.setMaxLines(6);
            words.setEllipsize(TextUtils.TruncateAt.END);
            boolean xComes = remove != null || m.optString("result").isEmpty() && m.optBoolean("queued"); // its ✕ (soon): room for it
            words.setPadding(dp(a, 9), dp(a, xComes ? 26 : 9), dp(a, 9), dp(a, 6));
            box.addView(words);
            name = ""; // its words say it
        } else { // a photo, a video, a document: its preview, kept on the phone when it was sent
            box = frame(a, Look.color(a, R.attr.oPanel));
            boolean media = isMedia(m);
            name = media ? "" : m.optString("name", "File"); // a document's name says which; a picture shows itself
            String mime = m.optString("mime");
            Bitmap thumb = null;
            String path = m.optString("thumb");
            if (!path.isEmpty()) {
                thumb = kept(path); // decoded once, not at every redraw
            }
            if (thumb != null) {
                picture(a, box, thumb, mime.equals("application/pdf"));
                if (mime.startsWith("video/")) {
                    playMark(a, box, m.optLong("ms"));
                }
            } else {
                fileShape(a, box, name);
            }
        }
        if (tap != null) {
            box.setOnClickListener(tap);
        }
        if (remove != null) {
            removable(a, box, remove);
        }
        return holder(a, box, name, null);
    }

    /**
     * A file an orb sent: its preview as on the home strip and the Artifacts screen (a picture, a PDF's first
     * page, a video's frame, a document's first lines, once on the phone), else its kind.
     */
    static View artifact(Activity a, Artifact art, ExecutorService io, Handler ui, View.OnClickListener tap) {
        FrameLayout box = Gallery.tile(a, art, dp(a, W), dp(a, H), 14, false, io, ui);
        if (box.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) box.getBackground()).setStroke(Math.max(1, dp(a, 1) / 2), Look.color(a, R.attr.oCardStroke));
        }
        box.setOnClickListener(tap);
        return holder(a, box, art.name, null); // the name says which; its size doesn't matter
    }

    /** A PDF's first page, small (null if it can't be read). */
    static Bitmap firstPage(File file, int w, int h) {
        try (android.os.ParcelFileDescriptor fd = android.os.ParcelFileDescriptor.open(file,
                android.os.ParcelFileDescriptor.MODE_READ_ONLY);
             android.graphics.pdf.PdfRenderer pdf = new android.graphics.pdf.PdfRenderer(fd);
             android.graphics.pdf.PdfRenderer.Page page = pdf.openPage(0)) {
            int height = Math.min(h * 2, (int) ((long) w * page.getHeight() / Math.max(1, page.getWidth())));
            Bitmap bitmap = Bitmap.createBitmap(w, Math.max(1, height), Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.WHITE);
            page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            return bitmap;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * A small preview of a file being sent, kept on the phone (thumbs/<at>.jpg) so its card shows it
     * now and later; a video's length too. Blocking: on a worker.
     */
    static String keepPreview(android.content.Context c, File file, String mime, long at, JSONObject extra) {
        Bitmap bitmap = null;
        try {
            if (mime.startsWith("image/")) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getPath(), bounds);
                int turn = orientation(file); // a camera's portrait photo lies sideways, with a tag saying so
                extra.put("turned", turn); // its previews are made upright: nothing to repair later
                String view = keepView(c, file, bounds, at, turn); // to look at it full size while you talk about it
                if (!view.isEmpty()) {
                    extra.put("view", view);
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = 1;
                while (Math.max(bounds.outWidth, bounds.outHeight) / opts.inSampleSize > 640) {
                    opts.inSampleSize *= 2;
                }
                bitmap = upright(BitmapFactory.decodeFile(file.getPath(), opts), turn);
            } else if (mime.startsWith("video/")) {
                android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
                try {
                    r.setDataSource(file.getPath());
                    bitmap = r.getScaledFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 720, 720);
                    String ms = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (ms != null) {
                        extra.put("ms", Long.parseLong(ms));
                    }
                } finally {
                    r.release();
                }
            } else if (mime.equals("application/pdf")) {
                bitmap = firstPage(file, 360, 460);
            }
            if (bitmap == null) {
                return "";
            }
            File dir = new File(c.getFilesDir(), "thumbs");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File out = new File(dir, at + ".jpg");
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(out)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, stream);
            }
            tidy(dir, 300);
            return out.getPath();
        } catch (Throwable e) {
            return "";
        }
    }

    /** A picture as sent, up to 2400 pixels (a phone's screenshot whole): files/views/<at>.jpg, the last 60. */
    private static String keepView(android.content.Context c, File file, BitmapFactory.Options bounds, long at,
                                   int turn) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / opts.inSampleSize > 2400) {
                opts.inSampleSize *= 2;
            }
            Bitmap bitmap = upright(BitmapFactory.decodeFile(file.getPath(), opts), turn);
            if (bitmap == null) {
                return "";
            }
            File dir = new File(c.getFilesDir(), "views");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File out = new File(dir, at + ".jpg");
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(out)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, stream);
            }
            bitmap.recycle();
            tidy(dir, 60);
            return out.getPath();
        } catch (Throwable e) {
            return "";
        }
    }

    /** A picture's EXIF orientation (1-8), 0 if it has none or can't be read. */
    static int orientation(File file) {
        try {
            return new android.media.ExifInterface(file.getPath()).getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION, 0);
        } catch (Throwable e) {
            return 0;
        }
    }

    /**
     * The picture turned as its EXIF orientation says, so it stands upright: BitmapFactory ignores the tag,
     * and a preview re-encoded from it loses the tag, so the turn must be made in its pixels.
     */
    static Bitmap upright(Bitmap b, int orientation) {
        if (b == null || orientation <= 1 || orientation > 8) {
            return b;
        }
        android.graphics.Matrix m = new android.graphics.Matrix();
        switch (orientation) {
            case 2: m.setScale(-1, 1); break; // mirrored
            case 3: m.setRotate(180); break;
            case 4: m.setScale(1, -1); break; // flipped
            case 5: m.setRotate(90); m.postScale(-1, 1); break; // transposed
            case 6: m.setRotate(90); break; // a phone held upright
            case 7: m.setRotate(-90); m.postScale(-1, 1); break; // transversed
            default: m.setRotate(-90); break; // 8
        }
        try {
            Bitmap turned = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (turned != b) {
                b.recycle();
            }
            return turned;
        } catch (Throwable e) { // short of memory: sideways rather than nothing
            return b;
        }
    }

    /**
     * Photos sent before 0.83 kept previews made without the camera's tag, so a portrait photo shows sideways.
     * The laptop still has each as sent: it says how each stands, and its previews here are turned once, in
     * place. Blocking: on a worker. True if a preview changed (the chat should redraw).
     */
    static boolean turnOld(android.content.Context c, String orbId) {
        boolean changed = false;
        for (JSONObject m : Sent.list(c, orbId)) {
            boolean picture = "photo".equals(m.optString("kind")) || m.optString("mime").startsWith("image/");
            if (!picture || m.has("turned") || m.optString("result").isEmpty()) {
                continue; // not a picture, already upright, or still on its way (its preview is made upright)
            }
            String thumb = m.optString("thumb");
            String view = m.optString("view");
            boolean any = !thumb.isEmpty() && new File(thumb).isFile() || !view.isEmpty() && new File(view).isFile();
            int turn = 0;
            if (any) {
                try {
                    Api.Reply reply = Api.call(c, "GET", "/api/orbs/" + Api.enc(orbId) + "/turn?name="
                            + Api.enc(m.optString("name")) + "&at=" + m.optLong("at"), null, null, 15_000);
                    if (reply.status != 200) {
                        return changed; // a laptop without this yet, or away: another time
                    }
                    turn = reply.json().optInt("orientation", 0);
                } catch (Exception e) {
                    return changed; // unreachable: another time
                }
                if (turn > 1) {
                    for (String path : new String[]{thumb, view}) {
                        if (!path.isEmpty() && turnFile(path, turn)) {
                            changed = true;
                        }
                    }
                }
            }
            Sent.put(c, orbId, m.optLong("at"), "turned", turn);
        }
        return changed;
    }

    /** A kept preview turned upright in place, and forgotten by the memory cache. */
    private static boolean turnFile(String path, int turn) {
        File file = new File(path);
        if (!file.isFile()) {
            return false;
        }
        try {
            Bitmap bitmap = upright(BitmapFactory.decodeFile(path), turn);
            if (bitmap == null) {
                return false;
            }
            File next = new File(path + ".turning");
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(next)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, stream);
            }
            bitmap.recycle();
            if (!next.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                next.delete();
                return false;
            }
            for (String key : KEPT.snapshot().keySet()) {
                if (key.equals(path) || key.startsWith(path + "@")) {
                    KEPT.remove(key);
                }
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** The last 300 previews kept. */
    private static void tidy(File dir, int keep) {
        File[] all = dir.listFiles();
        if (all == null || all.length <= keep + keep / 15) {
            return;
        }
        java.util.Arrays.sort(all, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
        for (int i = 0; i < all.length - keep; i++) {
            //noinspection ResultOfMethodCallIgnored
            all[i].delete();
        }
    }
}
