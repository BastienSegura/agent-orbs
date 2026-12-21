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
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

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
 * any other file opens in another app. One menu for all: Open with, Share, Copy name.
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
    private List<Artifact> around = new java.util.ArrayList<>(); // what a sideways swipe goes through
    private TextView nameView;
    private ZoomImageView zoomView; // the picture shown, if any
    private android.view.GestureDetector swipes;
    private PullDown pull; // swipe down to close, as in a photo viewer
    private FrameLayout body;
    private TextView sub;
    private MediaPlayer player;
    private VideoPane video;
    private MediaPlayer videoPlayer; // the video's own player, to loop it or not
    private boolean looping = true; // a video plays round and round, until its loop button stops it
    private ImageView loopButton;
    private final Runnable tick = this::tick;
    private SeekBar seek;
    private TextView clock;
    private TextView playButton;

    /**
     * The files around the one opened, in the order the screen that opened it shows them (a chat's,
     * or the Artifacts list): a sideways swipe goes to the next or the previous one, as in a gallery.
     */
    static List<Artifact> browse = new java.util.ArrayList<>();

    static void open(Context c, Artifact a, List<Artifact> around) {
        browse = new java.util.ArrayList<>(around);
        open(c, a);
    }

    static void open(Context c, Artifact a) {
        JSONObject json = new JSONObject();
        try {
            json.put("id", a.id).put("sid", a.orb).put("title", a.title).put("name", a.name).put("caption", a.caption)
                    .put("kind", a.kind).put("mime", a.mime).put("size", a.size).put("at", a.at).put("kept", a.kept);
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
        nameView = name;
        around = browse;
        browse = new java.util.ArrayList<>();
        swipes = new android.view.GestureDetector(this, new android.view.GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(android.view.MotionEvent e1, android.view.MotionEvent e2, float vx, float vy) {
                if (e1 == null || artifact == null || around.size() < 2 || (zoomView != null && zoomView.zoomed())) {
                    return false;
                }
                float dx = e2.getX() - e1.getX();
                if (Math.abs(dx) < dp(80) || Math.abs(vx) < Math.abs(vy) * 1.5f) {
                    return false; // a scroll up or down (a PDF, a text), not a swipe
                }
                int at = indexOf(artifact);
                switchTo(dx < 0 ? at + 1 : at - 1);
                return true;
            }
        });
        ImageView more = new ImageView(this); // one button, its menu: the name gets the room
        more.setImageResource(R.drawable.ic_more);
        more.setScaleType(ImageView.ScaleType.CENTER);
        more.setContentDescription("More");
        android.util.TypedValue ripple = new android.util.TypedValue(); // plain, as the back arrow
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        more.setBackgroundResource(ripple.resourceId);
        more.setOnClickListener(this::more);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(dp(40), dp(40));
        at.setMarginStart(dp(6));
        bar.addView(more, at);
        root.addView(bar);

        body = new FrameLayout(this);
        pull = new PullDown(body, () -> {
            finish();
            overridePendingTransition(0, android.R.anim.fade_out);
        });
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        MiniPlayer.install(this, "").glass(); // over a file: glass, the file showing through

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
        if (video != null && videoAt >= 0) { // back to the screen: where it was, playing only if it was
            video.seekTo(videoAt);
            videoAt = -1;
            if (videoWasPlaying) {
                Audio.pause();
                video.start();
            }
        }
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
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (pull != null && pull.onTouch(ev, // not while a picture is zoomed in, nor while a PDF or a text can scroll up
                () -> artifact != null && (zoomView == null || !zoomView.zoomed()) && !scrollsUp(body)
                        && !MiniPlayer.isUnder(this, ev.getRawX(), ev.getRawY()),
                cancel -> ArtifactActivity.super.dispatchTouchEvent(cancel))) {
            return true;
        }
        if (swipes != null && swipes.onTouchEvent(ev)) {
            ev.setAction(android.view.MotionEvent.ACTION_CANCEL); // the swipe was ours: the views below let go
        }
        return super.dispatchTouchEvent(ev);
    }

    /** Something in it can still scroll up (a PDF's pages, a text): a finger moving down scrolls it. */
    static boolean scrollsUp(View view) {
        if (view.canScrollVertically(-1)) {
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (scrollsUp(group.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private int indexOf(Artifact a) {
        for (int i = 0; i < around.size(); i++) {
            if (around.get(i).id.equals(a.id)) {
                return i;
            }
        }
        return -1;
    }

    /** The next (or previous) file, in place: what played stops, the new one shows. */
    private void switchTo(int i) {
        if (i < 0 || i >= around.size()) {
            return;
        }
        ui.removeCallbacks(tick);
        if (player != null) {
            player.release();
            player = null;
        }
        if (video != null) {
            video.release();
            video = null;
        }
        videoPlayer = null;
        loopButton = null;
        looping = true; // the next video loops again
        videoAt = -1;
        if (pdf != null) {
            PdfRenderer open = pdf;
            ParcelFileDescriptor fd = pdfFd;
            pdf = null;
            Tasks.run(io, () -> closePdf(open, fd)); // after the pages still being drawn
            pageCache.evictAll();
        }
        zoomView = null;
        body.setBackgroundColor(Color.TRANSPARENT);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        show(nameView, around.get(i));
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
            video.release();
        }
        io.shutdownNow();
        handing.shutdown();
        if (pdf != null) {
            PdfRenderer open = pdf;
            ParcelFileDescriptor fd = pdfFd;
            pdf = null;
            ExecutorService drawing = io;
            new Thread(() -> { // once the page being drawn, if any, is done
                try {
                    drawing.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // close anyway
                }
                closePdf(open, fd);
            }).start();
        }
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

    /** The file's menu: open it in another app, share it, or copy its name for an agent. */
    private void more(View button) {
        if (artifact == null) {
            return;
        }
        android.content.Context look = new android.view.ContextThemeWrapper(this, Look.light(this) // the app's appearance
                ? android.R.style.Theme_Material_Light : android.R.style.Theme_Material);
        android.widget.PopupMenu menu = new android.widget.PopupMenu(look, button, Gravity.END);
        menu.getMenu().add(0, 1, 0, "Open with");
        menu.getMenu().add(0, 2, 1, "Share");
        menu.getMenu().add(0, 3, 2, "Copy name");
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    handOver(false);
                    break;
                case 2:
                    handOver(true);
                    break;
                default:
                    copyName();
            }
            return true;
        });
        menu.show();
    }

    /**
     * Its name, with who sent it and where the laptop keeps it: pasted to any agent, that agent
     * opens the file straight away (the original is often gone, made in a scratch folder).
     */
    private void copyName() {
        String day = new SimpleDateFormat("d MMM", Locale.ENGLISH).format(new Date(artifact.at));
        String words = artifact.kept.isEmpty() ? artifact.name
                : artifact.name + ", sent by " + (artifact.title.isEmpty() ? "an orb" : artifact.title)
                + " on " + day + ": " + artifact.kept;
        android.content.ClipboardManager clips = getSystemService(android.content.ClipboardManager.class);
        if (clips == null) {
            return;
        }
        clips.setPrimaryClip(android.content.ClipData.newPlainText(artifact.name, words));
        if (android.os.Build.VERSION.SDK_INT < 33) { // from Android 13 the system shows what was copied
            android.widget.Toast.makeText(this, "Copied", android.widget.Toast.LENGTH_SHORT).show();
        }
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
        Gallery.opened(this, a); // no longer new
        name.setText(a.name);
        String when = new SimpleDateFormat("d MMM, HH:mm", Locale.ENGLISH).format(new Date(a.at));
        sub.setText((a.title.isEmpty() ? "An orb" : a.title) + " · " + when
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
            } catch (Exception e) { // the laptop answered, but not with the whole file: say that, not "unreachable"
                boolean answered = e.getMessage() != null && (e.getMessage().startsWith("HTTP") || e.getMessage().equals("cut off"));
                ui.post(() -> message(answered ? "Couldn't download it" : "Laptop unreachable"));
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
                zoomView = view;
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
        File local = artifact.local(this);
        boolean here = local.isFile() && local.length() == artifact.size;
        // in a TextureView: its frames are part of the screen's drawing, so the glass mini player shows them
        video = new VideoPane(this, here ? local.getPath() : null, Uri.parse(artifact.fileUrl(this)), Artifact.headers(),
                new VideoPane.Listener() {
                    @Override
                    public void onPrepared(MediaPlayer p) {
                        videoPlayer = p;
                        p.setLooping(looping);
                        if (front) {
                            Audio.pause();
                            video.start();
                        }
                        video.showControls();
                    }

                    @Override
                    public void onError() {
                        message("Can't play this here");
                    }
                });
        body.addView(video, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loopButton = new ImageView(this); // in its corner: round and round (lit), or once (dim)
        loopButton.setImageResource(R.drawable.ic_repeat);
        loopButton.setPadding(dp(10), dp(10), dp(10), dp(10));
        loopButton.setContentDescription("Loop");
        loopButton.setOnClickListener(v -> {
            looping = !looping;
            showLoop();
            try {
                if (videoPlayer != null) {
                    videoPlayer.setLooping(looping);
                }
            } catch (IllegalStateException ignored) {
                // released: the next start takes it
            }
        });
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.END);
        at.setMargins(0, dp(12), dp(12), 0);
        body.addView(loopButton, at);
        showLoop();
    }

    /** The loop button as it is: lit on the accent while it loops, dim when it plays once. */
    private void showLoop() {
        if (loopButton == null) {
            return;
        }
        android.graphics.drawable.GradientDrawable disc = new android.graphics.drawable.GradientDrawable();
        disc.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        disc.setColor(looping ? Look.accent(this) : 0x66000000);
        loopButton.setBackground(disc);
        loopButton.setAlpha(looping ? 1f : 0.6f);
    }

    // PDF: page by page -------------------------------------------------------------------
    private void showPdf() {
        fetch(file -> Tasks.run(io, () -> {
            try {
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
                PdfRenderer pdf = new PdfRenderer(fd);
                int width = getResources().getDisplayMetrics().widthPixels;
                int[] heights = new int[pdf.getPageCount()]; // known first: the list doesn't jump as pages come
                for (int i = 0; i < heights.length; i++) {
                    try (PdfRenderer.Page page = pdf.openPage(i)) {
                        heights[i] = (int) Math.max(1, Math.min(8192, (long) width * page.getHeight() / Math.max(1, page.getWidth())));
                    }
                }
                ui.post(() -> {
                    if (isDestroyed()) {
                        closePdf(pdf, fd);
                        return;
                    }
                    this.pdf = pdf;
                    this.pdfFd = fd;
                    showPages(pdf, heights, width);
                });
            } catch (Throwable e) { // not a PDF this phone can read: another app may
                ui.post(this::showFile);
            }
        }));
    }

    private PdfRenderer pdf;
    private ParcelFileDescriptor pdfFd;
    // the pages drawn lately, at most about 48 MB: those scrolled away are drawn again when they come back
    private final android.util.LruCache<Integer, Bitmap> pageCache = new android.util.LruCache<Integer, Bitmap>(48 * 1024 * 1024) {
        @Override
        protected int sizeOf(Integer key, Bitmap value) {
            return value.getByteCount();
        }
    };

    private static void closePdf(PdfRenderer pdf, ParcelFileDescriptor fd) {
        try {
            pdf.close();
            fd.close();
        } catch (Exception ignored) {
            // closed already
        }
    }

    /** Every page in a list, each drawn when it scrolls into view (one at a time: PdfRenderer is not shared). */
    private void showPages(PdfRenderer pdf, int[] heights, int width) {
        body.removeAllViews();
        android.widget.ListView list = new android.widget.ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setDividerHeight(dp(6));
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setAdapter(new android.widget.BaseAdapter() {
            @Override
            public int getCount() {
                return heights.length;
            }

            @Override
            public Object getItem(int i) {
                return i;
            }

            @Override
            public long getItemId(int i) {
                return i;
            }

            @Override
            public View getView(int i, View cell, ViewGroup parent) {
                ImageView view = cell instanceof ImageView ? (ImageView) cell : new ImageView(ArtifactActivity.this);
                view.setLayoutParams(new android.widget.AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heights[i]));
                view.setScaleType(ImageView.ScaleType.FIT_XY);
                view.setBackgroundColor(Color.WHITE);
                view.setTag(i);
                Bitmap kept = pageCache.get(i);
                view.setImageBitmap(kept);
                if (kept == null) {
                    Tasks.run(io, () -> {
                        Bitmap drawn = pageCache.get(i);
                        if (drawn == null && Integer.valueOf(i).equals(view.getTag()) && !isDestroyed()) {
                            try (PdfRenderer.Page page = pdf.openPage(i)) {
                                drawn = Bitmap.createBitmap(width, heights[i], Bitmap.Config.ARGB_8888);
                                drawn.eraseColor(Color.WHITE);
                                page.render(drawn, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                                pageCache.put(i, drawn);
                            } catch (Throwable e) {
                                return; // stays blank; the file still opens in another app
                            }
                        }
                        Bitmap shown = drawn;
                        ui.post(() -> {
                            if (Integer.valueOf(i).equals(view.getTag())) { // still that page (rows are reused)
                                view.setImageBitmap(shown);
                            }
                        });
                    });
                }
                return view;
            }
        });
        body.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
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
        box.addView(name); // "Open with" is in the top bar's menu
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
