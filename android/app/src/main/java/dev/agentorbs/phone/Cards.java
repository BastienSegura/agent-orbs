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

    private Cards() {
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
            String mimeOf = m.optString("mime");
            boolean media = "photo".equals(kind) || mimeOf.startsWith("image/") || mimeOf.startsWith("video/");
            name = media ? "" : m.optString("name", "File"); // a document's name says which; a picture shows itself
            String mime = m.optString("mime");
            Bitmap thumb = null;
            String path = m.optString("thumb");
            if (!path.isEmpty() && new File(path).isFile()) {
                thumb = BitmapFactory.decodeFile(path);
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

    /** A file an orb sent: its preview (a picture, a PDF's first page once on the phone), else its kind. */
    static View artifact(Activity a, Artifact art, ExecutorService io, Handler ui, View.OnClickListener tap) {
        FrameLayout box = frame(a, Look.color(a, R.attr.oPanel));
        fileShape(a, box, art.name);
        if ("video".equals(art.kind)) {
            fill(box, 0xFF1E2A44);
            box.removeAllViews();
            playMark(a, box, 0);
        }
        if ("image".equals(art.kind) || "pdf".equals(art.kind)) {
            android.content.Context c = a.getApplicationContext();
            Tasks.run(io, () -> {
                Bitmap bitmap = null;
                try {
                    if ("image".equals(art.kind)) {
                        bitmap = art.thumb(c);
                    } else {
                        File local = art.local(c);
                        if (local.isFile() && local.length() == art.size) {
                            bitmap = firstPage(local, dp(a, W) * 2, dp(a, H) * 2);
                        }
                    }
                } catch (Exception ignored) {
                    // its kind stays
                }
                Bitmap shown = bitmap;
                if (shown != null) {
                    ui.post(() -> {
                        box.removeAllViews();
                        picture(a, box, shown, "pdf".equals(art.kind));
                    });
                }
            });
        }
        box.setOnClickListener(tap);
        return holder(a, box, art.name, Artifact.size(art.size));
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
                String view = keepView(c, file, bounds, at); // to look at it full size while you talk about it
                if (!view.isEmpty()) {
                    extra.put("view", view);
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = 1;
                while (Math.max(bounds.outWidth, bounds.outHeight) / opts.inSampleSize > 640) {
                    opts.inSampleSize *= 2;
                }
                bitmap = BitmapFactory.decodeFile(file.getPath(), opts);
            } else if (mime.startsWith("video/")) {
                android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
                try {
                    r.setDataSource(file.getPath());
                    bitmap = r.getScaledFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480);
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
    private static String keepView(android.content.Context c, File file, BitmapFactory.Options bounds, long at) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / opts.inSampleSize > 2400) {
                opts.inSampleSize *= 2;
            }
            Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), opts);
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
