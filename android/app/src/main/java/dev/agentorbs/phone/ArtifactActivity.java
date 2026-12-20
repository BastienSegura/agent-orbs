package dev.agentorbs.phone;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;
import android.text.util.Linkify;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One artifact, shown as what it is: an image to zoom, a recording or a
 * video playing as it comes, a PDF page by page, text (Markdown formatted);
 * any other file opens in another app. "Open with" and "Share" for all.
 */
public class ArtifactActivity extends Activity {
    private int applied; // the appearance this screen was drawn with
    static final String EXTRA_ID = "artifact";
    static final String EXTRA_JSON = "json";
    private static final long TEXT_MAX = 256L * 1024; // more: another app shows it (the screen would freeze)
    private static final long PDF_BYTES = 64L * 1024 * 1024; // pages kept in memory at most, then "+N more pages"
    private static final int PDF_PAGES = 60;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService handing = Executors.newSingleThreadExecutor(); // Share / Open with: not behind a PDF's pages
    private boolean front; // in front: what plays starts only then
    private int videoAt = -1; // where the video was when the screen was left, or -1
    private boolean videoWasPlaying;
    private Artifact artifact;
    private FrameLayout body;
    private TextView sub;
    private MediaPlayer player;
    private VideoView video;
    private final Runnable tick = this::tick;
    private SeekBar seek;
    private TextView clock;
    private TextView playButton;

    static void open(Context c, Artifact a) {
        JSONObject json = new JSONObject();
        try {
            json.put("id", a.id).put("sid", a.orb).put("title", a.title).put("name", a.name).put("caption", a.caption)
                    .put("kind", a.kind).put("mime", a.mime).put("size", a.size).put("at", a.at);
            org.json.JSONArray colors = new org.json.JSONArray();
            for (int col : a.colors) {
                colors.put(String.format("#%06X", col & 0xFFFFFF));
            }
            json.put("colors", colors);
        } catch (Exception ignored) {
            // the id alone finds it
        }
        c.startActivity(intent(c, a.id).putExtra(EXTRA_JSON, json.toString()));
    }

    static Intent intent(Context c, String id) {
        return new Intent(c, ArtifactActivity.class).putExtra(EXTRA_ID, id);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        applied = Look.apply(this); // the chosen appearance, before anything is drawn
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(themed(R.attr.oBg));

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(6), dp(10), dp(6));
        TextView back = text("‹", 30, themed(R.attr.oSoft));
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(40), dp(48)));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView name = text("", 17, themed(R.attr.oText));
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        name.setId(View.generateViewId());
        titles.addView(name);
        sub = text("", 12, themed(R.attr.oFaint));
        sub.setSingleLine();
        sub.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(sub);
        bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(pill("Open with", v -> handOver(false)));
        bar.addView(pill("Share", v -> handOver(true)));
        root.addView(bar);

        body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        NowBar.install(this, "");

        String json = getIntent().getStringExtra(EXTRA_JSON);
        String id = getIntent().getStringExtra(EXTRA_ID);
        if (json != null) {
            try {
                show(name, Artifact.from(new JSONObject(json)));
                return;
            } catch (Exception ignored) {
                // found by its id below
            }
        }
        message("Loading…");
        Tasks.run(io, () -> { // from a notification: the id alone
            try {
                List<Artifact> all = Artifact.list(this, null);
                for (Artifact a : all) {
                    if (a.id.equals(id)) {
                        ui.post(() -> show(name, a));
                        return;
                    }
                }
                ui.post(() -> message("This file is no longer on the laptop"));
            } catch (Exception e) {
                ui.post(() -> message("The laptop can't be reached"));
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        Look.refresh(this, applied);
        WatchService.appInFront(this, true);
        front = true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        WatchService.appInFront(this, false);
        front = false;
        if (player != null && player.isPlaying()) {
            player.pause();
            showPlaying();
        }
        if (video != null) {
            videoWasPlaying = video.isPlaying();
            videoAt = video.getCurrentPosition();
            video.pause();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(tick);
        if (player != null) {
            player.release();
            player = null;
        }
        if (video != null) {
            video.stopPlayback();
        }
        io.shutdownNow();
        handing.shutdown();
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

    private View pill(String label, View.OnClickListener click) {
        TextView t = text(label, 13, themed(R.attr.oText));
        t.setBackgroundResource(R.drawable.bg_pill);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(12), 0, dp(12), 0);
        t.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        lp.setMarginStart(dp(6));
        t.setLayoutParams(lp);
        return t;
    }

    private void message(String words) {
        body.removeAllViews();
        body.setBackgroundColor(Color.TRANSPARENT); // not the video's black, under grey text
        TextView t = text(words, 15, themed(R.attr.oSoft));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(32), dp(32), dp(32), dp(32));
        body.addView(t, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void show(TextView name, Artifact a) {
        artifact = a;
        name.setText(a.name);
        String when = new SimpleDateFormat("d MMM, HH:mm", Locale.ENGLISH).format(new Date(a.at));
        sub.setText((a.title.isEmpty() ? "An orb" : a.title) + " · " + when + " · " + Artifact.size(a.size)
                + (a.caption.isEmpty() ? "" : " · " + a.caption));
        switch (a.kind) {
            case "image":
                showImage();
                break;
            case "audio":
                showAudio();
                break;
            case "video":
                showVideo();
                break;
            case "pdf":
                showPdf();
                break;
            case "text":
                if (a.size <= TEXT_MAX) {
                    showText();
                    break;
                }
                showFile();
                break;
            default:
                showFile();
        }
    }

    /** Downloads it, saying how far it got, then hands the file on. */
    private void fetch(java.util.function.Consumer<File> then) {
        message("Downloading…");
        TextView status = (TextView) body.getChildAt(0);
        Tasks.run(io, () -> {
            try {
                File file = artifact.download(this, (done, total) -> {
                    if (total > 0) {
                        int pct = (int) (100 * done / total);
                        ui.post(() -> status.setText("Downloading… " + pct + " %"));
                    }
                });
                ui.post(() -> then.accept(file));
            } catch (Exception e) {
                ui.post(() -> message("Laptop unreachable"));
            }
        });
    }

    // image ------------------------------------------------------------------------------
    private void showImage() {
        fetch(file -> Tasks.run(io, () -> {
            Bitmap bitmap;
            try { // ImageDecoder turns it the way the camera's tag says, and shrinks a huge one
                bitmap = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file),
                        (decoder, info, source) -> {
                            int side = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                            int sample = 1;
                            while (side / sample > 3000) {
                                sample *= 2;
                            }
                            decoder.setTargetSampleSize(sample);
                        });
            } catch (Throwable e) {
                bitmap = null;
            }
            Bitmap shown = bitmap;
            ui.post(() -> {
                if (isDestroyed()) {
                    return;
                }
                if (shown == null) {
                    showFile();
                    return;
                }
                body.removeAllViews();
                ZoomImageView view = new ZoomImageView(this);
                view.setBackgroundColor(Color.BLACK);
                body.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                view.setImageBitmap(shown);
            });
        }));
    }

    // audio: plays as it comes ----------------------------------------------------------------
    private void showAudio() {
        body.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(28), 0, dp(28), 0);
        playButton = text("…", 40, Color.WHITE);
        playButton.setGravity(Gravity.CENTER);
        int accent = Look.accent(this);
        GradientDrawable ball = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Look.mix(accent, 0xFFFFFFFF, 0.45f), accent, Look.mix(accent, 0xFF000000, 0.25f)});
        ball.setShape(GradientDrawable.OVAL);
        ball.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        ball.setGradientRadius(dp(80));
        ball.setGradientCenter(0.35f, 0.3f);
        playButton.setBackground(ball);
        playButton.setOnClickListener(v -> toggle());
        box.addView(playButton, new LinearLayout.LayoutParams(dp(132), dp(132)));
        seek = new SeekBar(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(36);
        box.addView(seek, lp);
        clock = text("0:00", 14, themed(R.attr.oSoft));
        clock.setGravity(Gravity.CENTER);
        box.addView(clock);
        body.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int value, boolean byUser) {
                if (byUser && player != null) {
                    player.seekTo(value);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });
        player = new MediaPlayer();
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
        try {
            File local = artifact.local(this);
            if (local.isFile() && local.length() == artifact.size) {
                player.setDataSource(local.getPath());
            } else {
                player.setDataSource(this, Uri.parse(artifact.fileUrl(this)), Artifact.headers());
            }
            player.setOnPreparedListener(p -> {
                seek.setMax(p.getDuration());
                if (front) { // loaded after you left: it waits for ▶
                    Audio.pause();
                    p.start();
                }
                showPlaying();
                tick();
            });
            player.setOnCompletionListener(p -> showPlaying());
            player.setOnErrorListener((p, what, extra) -> {
                clock.setText("Can't play this here");
                return true;
            });
            player.prepareAsync();
        } catch (Exception e) {
            clock.setText("Can't play this here");
        }
    }

    private void toggle() {
        if (player == null) {
            return;
        }
        try {
            if (player.isPlaying()) {
                player.pause();
            } else {
                Audio.pause(); // one thing at a time: an answer playing pauses
                player.start();
                tick();
            }
        } catch (IllegalStateException ignored) {
            // still preparing
        }
        showPlaying();
    }

    private void showPlaying() {
        boolean on = player != null && player.isPlaying();
        playButton.setText(on ? "❚❚" : "▶");
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void tick() {
        ui.removeCallbacks(tick);
        if (player == null) {
            return;
        }
        try {
            int at = player.getCurrentPosition();
            seek.setProgress(at);
            clock.setText(mmss(at) + " / " + mmss(player.getDuration()));
            if (player.isPlaying()) {
                ui.postDelayed(tick, 250);
            }
        } catch (IllegalStateException ignored) {
            // released
        }
    }

    private static String mmss(int ms) {
        int s = Math.max(0, ms / 1000);
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    // video: plays as it comes ----------------------------------------------------------------
    private void showVideo() {
        body.removeAllViews();
        body.setBackgroundColor(Color.BLACK);
        video = new VideoView(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        body.addView(video, lp);
        MediaController controls = new MediaController(this);
        controls.setAnchorView(video);
        video.setMediaController(controls);
        File local = artifact.local(this);
        if (local.isFile() && local.length() == artifact.size) {
            video.setVideoPath(local.getPath());
        } else {
            video.setVideoURI(Uri.parse(artifact.fileUrl(this)), Artifact.headers());
        }
        video.setOnPreparedListener(p -> {
            if (videoAt >= 0) { // back to the screen: where it was, playing only if it was
                video.seekTo(videoAt);
                videoAt = -1;
                if (!videoWasPlaying) {
                    controls.show(3000);
                    return;
                }
            }
            if (front) {
                Audio.pause();
                video.start();
            }
            controls.show(3000);
        });
        video.setOnErrorListener((p, what, extra) -> {
            message("Can't play this here");
            return true;
        });
    }

    // PDF: page by page -------------------------------------------------------------------
    private void showPdf() {
        fetch(file -> {
            body.removeAllViews();
            ScrollView scroll = new ScrollView(this);
            LinearLayout pages = new LinearLayout(this);
            pages.setOrientation(LinearLayout.VERTICAL);
            pages.setPadding(0, dp(4), 0, dp(24));
            scroll.addView(pages);
            body.addView(scroll);
            int width = getResources().getDisplayMetrics().widthPixels;
            Tasks.run(io, () -> {
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
                     PdfRenderer pdf = new PdfRenderer(fd)) {
                    int count = Math.min(PDF_PAGES, pdf.getPageCount());
                    long used = 0;
                    for (int i = 0; i < count; i++) {
                        if (isDestroyed()) {
                            return;
                        }
                        Bitmap bitmap;
                        try (PdfRenderer.Page page = pdf.openPage(i)) {
                            int height = (int) Math.min(8192, (long) width * page.getHeight() / Math.max(1, page.getWidth()));
                            if (used + (long) width * height * 4 > PDF_BYTES) {
                                count = i; // the rest: "+N more pages"
                                break;
                            }
                            used += (long) width * height * 4;
                            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                            bitmap.eraseColor(Color.WHITE);
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        }
                        Bitmap shown = bitmap;
                        ui.post(() -> {
                            ImageView view = new ImageView(this);
                            view.setAdjustViewBounds(true);
                            view.setImageBitmap(shown);
                            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                            lp.bottomMargin = dp(6);
                            pages.addView(view, lp);
                        });
                    }
                    if (pdf.getPageCount() > count) {
                        int more = pdf.getPageCount() - count;
                        ui.post(() -> pages.addView(text("+" + more + " more pages", 14, themed(R.attr.oSoft))));
                    }
                } catch (Throwable e) { // out of memory too: the file still opens in another app
                    ui.post(this::showFile);
                }
            });
        });
    }

    // text: Markdown formatted, code in a fixed font -------------------------------------------
    private void showText() {
        fetch(file -> Tasks.run(io, () -> { // read and formatted off the main thread
            String lower = artifact.name.toLowerCase(Locale.ROOT);
            boolean markdown = lower.endsWith(".md") || lower.endsWith(".markdown");
            CharSequence shown;
            try {
                String words = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                shown = markdown ? Markdown.render(this, words, Look.accent(this)) : words;
            } catch (Exception e) {
                shown = null;
            }
            CharSequence ready = shown;
            ui.post(() -> {
                if (isDestroyed()) {
                    return;
                }
                if (ready == null) {
                    showFile();
                    return;
                }
                body.removeAllViews();
                ScrollView scroll = new ScrollView(this);
                TextView t = text("", 15, themed(R.attr.oText));
                t.setTextIsSelectable(true);
                t.setLineSpacing(0, 1.12f);
                t.setPadding(dp(18), dp(12), dp(18), dp(28));
                t.setText(ready);
                if (markdown) {
                    t.setAutoLinkMask(Linkify.WEB_URLS);
                } else if (!lower.endsWith(".txt")) {
                    t.setTypeface(Typeface.MONOSPACE);
                    t.setTextSize(13);
                }
                scroll.addView(t);
                body.addView(scroll);
            });
        }));
    }

    // any other file ----------------------------------------------------------------------
    private void showFile() {
        body.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(32), 0, dp(32), 0);
        box.addView(ArtifactsActivity.preview(this, artifact, dp(110), io, ui), new LinearLayout.LayoutParams(dp(110), dp(110)));
        TextView name = text(artifact.name, 17, themed(R.attr.oText));
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, dp(16), 0, dp(4));
        box.addView(name);
        TextView size = text(Artifact.size(artifact.size), 13, themed(R.attr.oFaint)); // "Open with" is in the top bar
        size.setGravity(Gravity.CENTER);
        box.addView(size);
        body.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** To another app: open it there, or share it. Downloaded first. */
    private void handOver(boolean share) {
        if (artifact == null) {
            return;
        }
        File local = artifact.local(this);
        if (!(local.isFile() && local.length() == artifact.size)) {
            Toast.makeText(this, "Downloading…", Toast.LENGTH_SHORT).show();
        }
        Tasks.run(handing, () -> {
            try {
                File file = artifact.download(this, null);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return; // left meanwhile: no share sheet over another screen
                    }
                    try {
                        startActivity(share ? FilesProvider.share(this, file, artifact.mime, artifact.caption)
                                : Intent.createChooser(FilesProvider.open(this, file, artifact.mime), "Open with"));
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(this, "No app on this phone opens this kind of file", Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(this, "Laptop unreachable", Toast.LENGTH_LONG).show());
            }
        });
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
