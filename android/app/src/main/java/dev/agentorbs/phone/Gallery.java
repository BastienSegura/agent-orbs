package dev.agentorbs.phone;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * The orbs' files as pictures: a tile filled with its preview (a picture, a PDF's first page, a video's
 * frame, a document's first lines, once the file is on the phone; until then a plain page with its kind),
 * its kind in a corner for documents, a play mark on videos, and its orb in the other corner. Which files
 * are new: not opened yet.
 */
final class Gallery {
    private static final LruCache<String, Bitmap> PICTURES = new LruCache<>(60); // drawn before: at once
    private static final LruCache<String, String> WORDS = new LruCache<>(60);
    private static final String SEEN = "artifactsSeen", SEEN_SINCE = "artifactsSeenSince";
    private static final int KEEP_SEEN = 300;

    private Gallery() {
    }

    // new or seen ------------------------------------------------------------------------------------------------
    /** Not opened yet (files from before the phone kept track count as seen). */
    static boolean isNew(Context c, Artifact a) {
        SharedPreferences p = Api.prefs(c);
        long since = p.getLong(SEEN_SINCE, 0);
        if (since == 0) {
            since = System.currentTimeMillis();
            p.edit().putLong(SEEN_SINCE, since).apply();
        }
        return a.at > since && !p.getString(SEEN, "|").contains("|" + a.id + "|");
    }

    /** Opened (anywhere: the strip, the Artifacts screen, a chat): no longer new. */
    static void opened(Context c, Artifact a) {
        SharedPreferences p = Api.prefs(c);
        String all = p.getString(SEEN, "|");
        if (a == null || a.id.isEmpty() || all.contains("|" + a.id + "|")) {
            return;
        }
        String[] ids = (all + a.id + "|").split("\\|");
        StringBuilder kept = new StringBuilder("|");
        for (int i = Math.max(0, ids.length - KEEP_SEEN); i < ids.length; i++) {
            if (!ids[i].isEmpty()) {
                kept.append(ids[i]).append('|');
            }
        }
        p.edit().putString(SEEN, kept.toString()).apply();
    }

    // a tile -------------------------------------------------------------------------------------------------------
    /** A file's tile, w × h px, its corners rounded (0: square, for a card that rounds them itself). */
    static FrameLayout tile(Activity a, Artifact art, int w, int h, float radiusDp, boolean withOrb,
                            ExecutorService io, Handler ui) {
        FrameLayout box = new FrameLayout(a);
        boolean video = "video".equals(art.kind);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, video
                ? new int[]{0xFF1E2A44, 0xFF2E3D60}
                : new int[]{Look.color(a, R.attr.oTileA), Look.color(a, R.attr.oTileB)});
        bg.setCornerRadius(dp(a, radiusDp));
        box.setBackground(bg);
        box.setClipToOutline(true);
        FrameLayout face = new FrameLayout(a); // what it shows: its kind on a page, then its preview
        box.addView(face, new FrameLayout.LayoutParams(w, h));
        if (!video) {
            face.addView(plainPage(a, art, w, h));
        }
        String key = art.kind + ":" + art.id + ":" + (w * 100 / Math.max(1, h)); // a card's and a square's differ
        Bitmap known = PICTURES.get(key);
        String words = WORDS.get(art.id);
        if (known != null) {
            showPicture(a, face, known);
        } else if (words != null) {
            showWords(a, face, words, w, h);
        } else if (!"audio".equals(art.kind) && !"file".equals(art.kind)) {
            Context app = a.getApplicationContext();
            Tasks.run(io, () -> {
                Bitmap picture = null;
                String text = null;
                try {
                    File local = art.local(app);
                    boolean here = local.isFile() && art.size > 0 && local.length() == art.size;
                    switch (art.kind) {
                        case "image":
                            picture = art.thumb(app);
                            break;
                        case "pdf":
                            picture = here ? topOf(Cards.firstPage(local, Math.max(w, 240), Math.max(w, 240) * 2), w, h) : null;
                            break;
                        case "video":
                            picture = here ? frameOf(local, w) : null;
                            break;
                        case "text":
                            text = here ? firstLines(local) : null;
                            break;
                        default:
                            break;
                    }
                } catch (Throwable ignored) {
                    // its plain page stays
                }
                Bitmap shown = picture;
                String said = text;
                if (shown != null) {
                    PICTURES.put(key, shown);
                } else if (said != null) {
                    WORDS.put(art.id, said);
                }
                if (shown != null || said != null) {
                    ui.post(() -> {
                        if (shown != null) {
                            showPicture(a, face, shown);
                        } else {
                            showWords(a, face, said, w, h);
                        }
                    });
                }
            });
        }
        if (video) {
            ImageView play = new ImageView(a);
            play.setImageResource(R.drawable.ic_play);
            play.setColorFilter(0xFFFFFFFF);
            int size = Math.round(Math.min(w, h) * 0.34f);
            play.setPadding(size / 4, size / 4, size / 5, size / 4);
            GradientDrawable disc = new GradientDrawable();
            disc.setShape(GradientDrawable.OVAL);
            disc.setColor(0x7A000000);
            play.setBackground(disc);
            box.addView(play, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        } else if (!"image".equals(art.kind)) { // a document: its kind in a corner
            TextView kind = new TextView(a);
            kind.setText(kindOf(art));
            kind.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(a, 9), Math.min(w, h) * 0.085f));
            kind.setTypeface(Typeface.DEFAULT_BOLD);
            kind.setTextColor(0xFFFFFFFF);
            kind.setPadding(dp(a, 6), dp(a, 1), dp(a, 6), dp(a, 1));
            GradientDrawable pill = new GradientDrawable();
            pill.setCornerRadius(dp(a, 10));
            pill.setColor(0xAA15171C);
            kind.setBackground(pill);
            FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            at.setMargins(0, dp(a, 6), dp(a, 6), 0);
            box.addView(kind, at);
        }
        if (withOrb) {
            box.addView(orbOf(a, art, 26), corner(a, 26));
        }
        return box;
    }

    /** Its orb, small and alive (it barely redraws: easy on the battery). */
    static OrbView orbOf(Activity a, Artifact art, int sizeDp) {
        OrbView view = new OrbView(a);
        view.setRestFps(4);
        Orb orb = MiniPlayer.orbFor(a, art.orb);
        if (orb.title.equals("An orb")) { // not listed (any more): the file's own colours
            System.arraycopy(art.colors, 0, orb.colors, 0, 4);
        }
        view.setOrb(orb);
        return view;
    }

    private static FrameLayout.LayoutParams corner(Activity a, int sizeDp) {
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(dp(a, sizeDp), dp(a, sizeDp), Gravity.BOTTOM | Gravity.START);
        at.setMargins(dp(a, 1), 0, 0, dp(a, 1));
        return at;
    }

    private static String kindOf(Artifact art) {
        if ("pdf".equals(art.kind)) {
            return "PDF";
        }
        String n = art.name;
        String ext = n.contains(".") ? n.substring(n.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT) : "FILE";
        return ext.length() > 4 ? ext.substring(0, 4) : ext.isEmpty() ? "FILE" : ext;
    }

    /** Until its preview comes (or for a file with none): a white page with its kind. */
    private static View plainPage(Activity a, Artifact art, int w, int h) {
        FrameLayout holder = new FrameLayout(a);
        TextView mark = new TextView(a);
        mark.setText(kindOf(art));
        mark.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.min(w, h) * 0.13f);
        mark.setTypeface(Typeface.DEFAULT_BOLD);
        mark.setTextColor(Look.accent(a));
        mark.setGravity(Gravity.CENTER);
        GradientDrawable sheet = new GradientDrawable();
        sheet.setColor(0xFFFFFFFF);
        sheet.setCornerRadius(Math.min(w, h) * 0.05f);
        mark.setBackground(sheet);
        int pw = Math.round(Math.min(w, h * 0.8f) * 0.5f);
        holder.addView(mark, new FrameLayout.LayoutParams(pw, Math.round(pw * 1.3f), Gravity.CENTER));
        return holder;
    }

    private static void showPicture(Activity a, FrameLayout face, Bitmap picture) {
        face.removeAllViews();
        ImageView image = new ImageView(a);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImageBitmap(picture);
        face.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** A document: its first lines on a page, the first one as its title. */
    private static void showWords(Activity a, FrameLayout face, String words, int w, int h) {
        face.removeAllViews();
        TextView page = new TextView(a);
        int end = words.indexOf('\n');
        SpannableString s = new SpannableString(words);
        if (end > 0) {
            s.setSpan(new StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            s.setSpan(new ForegroundColorSpan(0xFF15171C), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        page.setText(s);
        page.setTextColor(0xFF6B7180);
        page.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(a, 3.6f), w * 0.04f));
        page.setLineSpacing(0, 1.05f);
        int m = Math.round(w * 0.09f);
        page.setPadding(m, Math.round(m * 0.8f), m, 0);
        GradientDrawable sheet = new GradientDrawable();
        sheet.setColor(0xFFFFFFFF);
        sheet.setCornerRadius(Math.min(w, h) * 0.04f);
        page.setBackground(sheet);
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.round(h * 1.2f), Gravity.TOP);
        at.setMargins(Math.round(w * 0.08f), Math.round(h * 0.08f), Math.round(w * 0.08f), 0);
        face.addView(page, at);
    }

    /** The top of a page, cut to the tile's shape. */
    private static Bitmap topOf(Bitmap page, int w, int h) {
        if (page == null) {
            return null;
        }
        int cut = Math.min(page.getHeight(), Math.max(1, page.getWidth() * h / Math.max(1, w)));
        return Bitmap.createBitmap(page, 0, 0, page.getWidth(), cut);
    }

    /** A frame a second in, about w px wide. */
    private static Bitmap frameOf(File video, int w) {
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(video.getPath());
            Bitmap frame = r.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null || frame.getWidth() <= w) {
                return frame;
            }
            return Bitmap.createScaledBitmap(frame, w, Math.max(1, frame.getHeight() * w / frame.getWidth()), true);
        } catch (Exception e) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
                // released
            }
        }
    }

    /** A text file's first lines, its Markdown marks left out. */
    private static String firstLines(File text) throws java.io.IOException {
        byte[] head = new byte[900];
        int n;
        try (FileInputStream in = new FileInputStream(text)) {
            n = Math.max(0, in.read(head));
        }
        String s = new String(head, 0, n, StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) {
            String t = line.replaceAll("^\\s*#+\\s*", "").replaceAll("[*_`>|]", "").trim();
            if (!t.isEmpty()) {
                out.append(t).append('\n');
            }
        }
        return out.toString().trim();
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
