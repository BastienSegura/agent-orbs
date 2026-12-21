package dev.agentorbs.phone;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The mini player, floating at the foot of every screen (over a file too) but the chat it belongs to: the
 * message you record, or the answer that plays. A card (the time, and the voice's last seconds sliding from
 * right to left) and under it, part of it, a light bar (the orb and the start of its name; Queue and Send
 * while you record; pause and close while it plays), the card only as wide as they need. A tap on the waves
 * plays or pauses; hold them, then drag, to go back or forward (what is under the finger stays under it). A
 * tap on the orb or its name opens its chat. Swipe it away: a recording is dropped, with Undo for five
 * seconds; an answer stops.
 */
final class MiniPlayer extends FrameLayout {
    private static final long UNDO_MS = 5000;
    private static final long HOLD_MS = 280; // held this long on the waves without moving: it scrubs
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final List<MiniPlayer> SHOWN = new ArrayList<>(); // every screen's: all redrawn together
    private static String discarding; // a recording swiped away: it runs on until Undo, or is dropped
    private static Audio dropper; // the recorder object that drops it (any: the recording is the app's)
    private static final Runnable DROP = MiniPlayer::dropNow;
    private static final Map<String, Orb> ORBS = new HashMap<>(); // id → name and colours, from the saved list

    private final Activity activity;
    private final String here; // this screen's orb ("" for none): its own chat shows what it records or plays
    private final Piece piece;
    private final LinearLayout card;
    private final Hang bar;
    private Audio audio; // to Queue or Send what you record (made on first use)
    private String mode = ""; // "", "recording", "playing", "undo"
    private String shownFor = ""; // the orb (and what plays) the views were made for
    private TextView timer, time, playButton, speedButton;
    private OrbView face; // the orb in the bar
    // glass (on a file): the page behind is drawn again through the piece, blurred and bent on the GPU
    // (as Haze and Kyant's Backdrop do in Compose): no pixels read back, the latest frame every time
    private boolean glass;
    private Object backdrop; // a RenderNode (API 29+), holding the page as drawn
    private Object lens; // a RuntimeShader (API 33+): the rim bends what is behind it
    private int recordingWidth; // px: the undo card keeps the recording's width
    private int inset, lift; // px: the system bars below, a chat's message box below
    private java.util.function.IntConsumer onShown;
    private final Runnable changed = this::refresh;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            if (glass && piece.getVisibility() == VISIBLE) {
                piece.invalidate(); // its picture of the page drawn again (a video or a scroll shows by itself)
            }
            UI.postDelayed(this, "".equals(mode) ? 300 : 100);
        }
    };

    /** Puts the mini player on the activity's screen (here: the orb whose chat it is, or ""). */
    static MiniPlayer install(Activity a, String here) {
        ViewGroup content = a.findViewById(android.R.id.content);
        MiniPlayer player = new MiniPlayer(a, here);
        content.addView(player, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        content.setTag(R.id.mini_player, player);
        return player;
    }

    /** In a chat: it floats above these (the message box, the queued row), whichever is highest. */
    static void liftAbove(Activity a, View... below) {
        ViewGroup content = a.findViewById(android.R.id.content);
        Object tag = content.getTag(R.id.mini_player);
        if (!(tag instanceof MiniPlayer)) {
            return;
        }
        MiniPlayer player = (MiniPlayer) tag;
        content.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            int[] at = new int[2];
            content.getLocationInWindow(at);
            int bottom = at[1] + content.getHeight();
            int top = bottom;
            for (View v : below) {
                if (v != null && v.getVisibility() == VISIBLE && v.getHeight() > 0) {
                    v.getLocationInWindow(at);
                    top = Math.min(top, at[1]);
                }
            }
            int lift = Math.max(0, bottom - top);
            if (lift != player.lift) {
                player.lift = lift;
                player.place();
            }
        });
    }

    /** The point (on the screen) is on the mini player: a gesture there is its own. */
    static boolean isUnder(Activity a, float rawX, float rawY) {
        ViewGroup content = a.findViewById(android.R.id.content);
        Object tag = content == null ? null : content.getTag(R.id.mini_player);
        if (!(tag instanceof MiniPlayer) || ((MiniPlayer) tag).piece.getVisibility() != VISIBLE) {
            return false;
        }
        View p = ((MiniPlayer) tag).piece;
        int[] at = new int[2];
        p.getLocationOnScreen(at);
        return rawX >= at[0] && rawX <= at[0] + p.getWidth() && rawY >= at[1] && rawY <= at[1] + p.getHeight();
    }

    /**
     * Over a file: the card and its bar turn to glass, the file showing through them, blurred and bent at
     * their rims as through a lens, under a light frost; what is on them stays solid and works as before.
     */
    MiniPlayer glass() {
        glass = true;
        card.setElevation(0); // a shadow would show through the glass
        card.setBackground(new Drawable() { // the card's rim only: the glass is drawn by the piece, under both
            private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override
            public void draw(Canvas canvas) {
                // nothing of its own: the piece draws the glass and one rim round the card and its bar together
                // (the card's own rim would cut across where the bar joins it)
            }

            @Override
            public void setAlpha(int alpha) {
            }

            @Override
            public void setColorFilter(ColorFilter filter) {
            }

            @Override
            public int getOpacity() {
                return PixelFormat.TRANSLUCENT;
            }
        });
        piece.setWillNotDraw(false);
        return this;
    }

    /** On clear glass: light words with a soft shadow, readable over a dark video as over a white page (the timer keeps its red). */
    private TextView onGlass(TextView t) {
        if (glass) {
            if (t.getCurrentTextColor() != getContext().getColor(R.color.coral_text)) {
                t.setTextColor(0xFFFFFFFF);
            }
            t.setShadowLayer(dp(4), 0, dp(1), 0xCC000000);
        }
        return t;
    }

    /** The card's and the bar's outline together, in the piece's coordinates. */
    private Path glassShape() {
        Path shape = new Path();
        shape.addRoundRect(new android.graphics.RectF(card.getLeft(), card.getTop(), card.getRight(), card.getBottom()),
                dp(22), dp(22), Path.Direction.CW);
        if (bar.getVisibility() == VISIBLE && bar.getWidth() > 0) {
            Path hang = bar.outline();
            hang.offset(bar.getLeft(), bar.getTop());
            shape.op(hang, Path.Op.UNION);
        }
        return shape;
    }

    /**
     * Under the card and its bar: the page behind them, drawn again into a render node (its views'
     * own nodes, so a playing video or a scroll shows at once), blurred, its rims bent by a lens shader,
     * then a light frost and a gleam along the top.
     */
    private void drawGlass(Canvas canvas) {
        Path shape = glassShape();
        boolean drawn = false;
        if (Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated()) {
            ViewGroup content = activity.findViewById(android.R.id.content);
            View page = content == null || content.getChildCount() == 0 ? null : content.getChildAt(0);
            if (page != null && page != this && piece.getWidth() > 0) {
                android.graphics.RenderNode node = backdrop instanceof android.graphics.RenderNode
                        ? (android.graphics.RenderNode) backdrop : new android.graphics.RenderNode("glass");
                backdrop = node;
                int[] at = new int[2];
                piece.getLocationInWindow(at);
                int[] pageAt = new int[2];
                page.getLocationInWindow(pageAt);
                node.setPosition(0, 0, piece.getWidth(), piece.getHeight());
                android.graphics.RecordingCanvas rc = node.beginRecording();
                rc.drawColor(Color.BLACK);
                rc.translate(pageAt[0] - at[0], pageAt[1] - at[1]);
                page.draw(rc);
                node.endRecording();
                android.graphics.RenderEffect blur = android.graphics.RenderEffect.createBlurEffect(dp(1.5f), dp(1.5f),
                        android.graphics.Shader.TileMode.CLAMP);
                android.graphics.RenderEffect effect = blur;
                if (Build.VERSION.SDK_INT >= 33) {
                    android.graphics.RuntimeShader shader = lens instanceof android.graphics.RuntimeShader
                            ? (android.graphics.RuntimeShader) lens : new android.graphics.RuntimeShader(LENS);
                    lens = shader;
                    shader.setFloatUniform("cardRect", card.getLeft(), card.getTop(), card.getRight(), card.getBottom());
                    shader.setFloatUniform("cardRadius", dp(22));
                    boolean withBar = bar.getVisibility() == VISIBLE && bar.getWidth() > 0;
                    int fillet = dp(10);
                    shader.setFloatUniform("barRect", withBar ? bar.getLeft() + fillet : -1, withBar ? card.getBottom() - dp(20) : -1,
                            withBar ? bar.getRight() - fillet : -1, withBar ? bar.getBottom() : -1);
                    shader.setFloatUniform("barRadius", dp(16));
                    shader.setFloatUniform("bend", dp(16));
                    shader.setFloatUniform("rim", dp(24));
                    effect = android.graphics.RenderEffect.createChainEffect(
                            android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content"), blur);
                }
                node.setRenderEffect(effect);
                canvas.save();
                canvas.clipPath(shape);
                canvas.drawRenderNode(node);
                canvas.restore();
                drawn = true;
            }
        }
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(drawn ? 0x14FFFFFF : 0xE6FFFFFF); // clear, as glass is (its words carry a shadow); older Android: frosted
        canvas.drawPath(shape, p);
        p.setShader(new android.graphics.LinearGradient(0, 0, 0, card.getHeight() * 0.5f, 0x2EFFFFFF, 0x00FFFFFF,
                android.graphics.Shader.TileMode.CLAMP));
        canvas.save();
        canvas.clipPath(shape);
        canvas.drawRect(0, 0, piece.getWidth(), card.getHeight(), p);
        canvas.restore();
        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG); // one rim round the card and its bar: no line where they join
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(1, dp(1) / 2f));
        rim.setColor(0x33000000); // a hairline shade, so it holds on a white page
        canvas.drawPath(shape, rim);
        rim.setStrokeWidth(Math.max(1, dp(1)));
        rim.setColor(0x99FFFFFF);
        canvas.save();
        canvas.clipPath(shape);
        canvas.drawPath(shape, rim); // the light half inside the edge
        canvas.restore();
    }

    /** The lens: near the rim of either shape, what is seen comes from a little further inside. */
    private static final String LENS = ""
            + "uniform shader content;"
            + "uniform float4 cardRect; uniform float cardRadius;"
            + "uniform float4 barRect; uniform float barRadius;"
            + "uniform float bend; uniform float rim;"
            + "float box(float2 p, float4 r, float rad) {"
            + "  if (r.z < r.x) { return 1e5; }"
            + "  float2 c = (r.xy + r.zw) * 0.5; float2 h = (r.zw - r.xy) * 0.5 - rad;"
            + "  float2 q = abs(p - c) - h;"
            + "  return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - rad; }"
            + "float sd(float2 p) {"
            + "  float a = box(p, cardRect, cardRadius); float b = box(p, barRect, barRadius);"
            + "  float k = 40.0; float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0);"
            + "  return mix(b, a, h) - k * h * (1.0 - h); }"
            + "half4 main(float2 p) {"
            + "  float d = sd(p);"
            // the slope over 16 px, not normalised: where the nearest edge changes inside (where the bar
            // meets the card: no edge there, a seam before 0.71), the bend fades through zero instead of flipping
            + "  float2 g = float2(sd(p + float2(8.0, 0.0)) - sd(p - float2(8.0, 0.0)),"
            + "                    sd(p + float2(0.0, 8.0)) - sd(p - float2(0.0, 8.0))) / 16.0;"
            + "  float2 n = g;"
            + "  float t = clamp(1.0 + d / rim, 0.0, 1.0);"
            + "  float k = t * t * bend;"
            + "  float2 q = p - n * k;"
            + "  half4 c = content.eval(q);"
            + "  c.r = content.eval(p - n * (k * 1.08)).r;"  // a touch of colour at the rim, as a prism splits it
            + "  c.b = content.eval(p - n * (k * 0.92)).b;"
            + "  return c; }";

    /** Told how much room it takes at the foot of the screen (0: none), e.g. to lift a floating button. */
    void onShown(java.util.function.IntConsumer then) {
        onShown = then;
    }

    private MiniPlayer(Activity a, String here) {
        super(a);
        activity = a;
        this.here = here == null ? "" : here;
        setClipChildren(false);
        setClipToPadding(false);
        piece = new Piece(a);
        piece.setOrientation(LinearLayout.VERTICAL);
        piece.setVisibility(GONE);
        piece.setClipChildren(false);
        addView(piece, new FrameLayout.LayoutParams(widest(), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM));

        card = new LinearLayout(a);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(18), 0, dp(18), 0);
        GradientDrawable cardShape = new GradientDrawable();
        cardShape.setCornerRadius(dp(22));
        cardShape.setColor(Look.color(a, R.attr.oPanel));
        cardShape.setStroke(Math.max(1, dp(1) / 2), Look.color(a, R.attr.oCardStroke));
        card.setBackground(cardShape);
        card.setElevation(dp(6));
        card.setOnClickListener(v -> tapWaves());
        piece.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));

        bar = new Hang(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams barAt = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46));
        barAt.gravity = Gravity.CENTER_HORIZONTAL;
        piece.addView(bar, barAt);

        setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.systemBars()).bottom : insets.getSystemWindowInsetBottom();
            if (bottom != inset) {
                inset = bottom;
                place();
            }
            return insets;
        });
        place();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        SHOWN.add(this);
        Audio.watch(changed);
        UI.post(tick);
        requestApplyInsets();
    }

    @Override
    protected void onDetachedFromWindow() {
        SHOWN.remove(this);
        Audio.unwatch(changed);
        UI.removeCallbacks(tick);
        if (audio != null) {
            audio.release();
        }
        super.onDetachedFromWindow();
    }

    private void place() {
        LayoutParams lp = (LayoutParams) piece.getLayoutParams();
        int margin = inset + lift + dp(10);
        if (lp.bottomMargin != margin) {
            lp.bottomMargin = margin;
            piece.setLayoutParams(lp);
        }
        tellShown();
    }

    private void tellShown() {
        if (onShown != null) {
            onShown.accept(piece.getVisibility() == VISIBLE
                    ? dp(58 + (bar.getVisibility() == VISIBLE ? 46 : 0) + 10) + lift : 0);
        }
    }

    // what it shows ------------------------------------------------------------------------------------------------
    private String wanted() {
        String rec = Audio.recordingNow();
        if (discarding != null && !discarding.equals(rec)) {
            discarding = null; // sent or dropped elsewhere meanwhile
            UI.removeCallbacks(DROP);
        }
        if (rec != null) {
            if (rec.equals(here)) {
                return ""; // its chat shows it
            }
            return rec.equals(discarding) ? "undo" : "recording";
        }
        String now = Audio.now();
        if (now != null && !Audio.nowOrb().equals(here)) {
            return "playing";
        }
        return "";
    }

    private void refresh() {
        String want = wanted();
        String forWhat = "recording".equals(want) || "undo".equals(want) ? String.valueOf(Audio.recordingNow())
                : "playing".equals(want) ? Audio.now() : "";
        if (!want.equals(mode) || !forWhat.equals(shownFor)) {
            mode = want;
            shownFor = forWhat;
            build();
        }
        switch (mode) {
            case "recording":
                long s = Audio.recordedMs() / 1000;
                timer.setText(String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60));
                liven();
                break;
            case "playing":
                int[] t = Audio.times();
                time.setText(clock(t[0]));
                playButton.setText(Audio.nowPaused() ? "▶" : OrbActivity.PAUSE);
                String pace = Audio.speedLabel(getContext());
                if (speedButton != null && !pace.contentEquals(speedButton.getText())) {
                    speedButton.setText(pace);
                }
                liven();
                break;
            default:
                break;
        }
    }

    private void build() {
        card.removeAllViews();
        bar.removeAllViews();
        face = null;
        piece.animate().cancel();
        piece.setTranslationX(0);
        piece.setTranslationY(0);
        piece.setAlpha(1f);
        if ("".equals(mode)) {
            piece.setVisibility(GONE);
            tellShown();
            return;
        }
        piece.setVisibility(VISIBLE);
        Context c = getContext();
        int coral = c.getColor(R.color.coral_text);
        if ("undo".equals(mode)) { // swiped away: it says so, with Undo, for five seconds
            ImageView bin = new ImageView(c);
            bin.setImageResource(R.drawable.ic_delete);
            bin.setColorFilter(Look.color(c, R.attr.oFaint));
            card.addView(bin, new LinearLayout.LayoutParams(dp(22), dp(22)));
            TextView said = onGlass(text("Recording discarded", 15, Look.color(c, R.attr.oSoft), false));
            said.setPadding(dp(12), 0, 0, 0);
            card.addView(said, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView undo = text("Undo", 15, Look.accent(c), true);
            undo.setGravity(Gravity.CENTER);
            undo.setPadding(dp(16), 0, dp(16), 0);
            GradientDrawable pillShape = new GradientDrawable();
            pillShape.setCornerRadius(dp(17));
            pillShape.setColor(Look.color(c, R.attr.oBubbleMe));
            undo.setBackground(pillShape);
            undo.setOnClickListener(v -> undo());
            card.addView(undo, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
            bar.setVisibility(GONE);
            setWidth(recordingWidth > 0 ? recordingWidth : widest());
            tellShown();
            return;
        }
        bar.setVisibility(VISIBLE);
        boolean recording = "recording".equals(mode);
        String orbId = recording ? Audio.recordingNow() : Audio.nowOrb();
        Orb orb = orbFor(c, orbId);
        String name = recording ? orb.title : Audio.nowTitle().isEmpty() ? orb.title : Audio.nowTitle();
        if (recording) { // the card: the time, the last seconds of your voice
            View dot = new View(c);
            GradientDrawable red = new GradientDrawable();
            red.setShape(GradientDrawable.OVAL);
            red.setColor(coral);
            dot.setBackground(red);
            card.addView(dot, new LinearLayout.LayoutParams(dp(9), dp(9)));
            timer = onGlass(text("0:00", 16, coral, true));
            timer.setPadding(dp(8), 0, 0, 0);
            card.addView(timer);
            LiveWaveView wave = new LiveWaveView(c);
            wave.setColor(coral);
            LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(0, dp(30), 1);
            wl.setMarginStart(dp(14));
            card.addView(wave, wl);
            wave.listenRecording(true);
        } else { // where it is, and the last seconds of the voice
            time = onGlass(text("0:00", 14, Look.color(c, R.attr.oSoft), false));
            card.addView(time, new LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT));
            LiveWaveView wave = new LiveWaveView(c);
            wave.setColor(Look.accent(c));
            LinearLayout.LayoutParams wl = new LinearLayout.LayoutParams(0, dp(30), 1);
            wl.setMarginStart(dp(10));
            card.addView(wave, wl);
            wave.listenPlaying(true);
        }
        // the bar: the orb and the start of its name (a tap opens its chat), then what you can do
        LinearLayout chat = new LinearLayout(c);
        chat.setOrientation(LinearLayout.HORIZONTAL);
        chat.setGravity(Gravity.CENTER_VERTICAL);
        chat.setOnClickListener(v -> openChat());
        face = new OrbView(c); // the orb itself, alive: coral while it listens, livelier while it speaks
        Orb shown = orb;
        if (!recording && Audio.nowColors() != null && !java.util.Arrays.equals(Audio.nowColors(), orb.colors)) {
            shown = new Orb(); // what plays says its own colours (an orb no longer listed)
            shown.id = orb.id;
            shown.theme = orb.theme;
            System.arraycopy(Audio.nowColors(), 0, shown.colors, 0, Math.min(4, Audio.nowColors().length));
        }
        face.setOrb(shown);
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(dp(38), dp(38)); // the orb 60 %, room for its glow
        fl.setMarginEnd(-dp(4));
        chat.addView(face, fl);
        liven();
        TextView who = onGlass(text(shortName(name), 14, Look.color(c, R.attr.oText), true));
        who.setSingleLine();
        who.setPadding(dp(8), 0, dp(4), 0);
        chat.addView(who);
        bar.addView(chat, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        if (recording) {
            TextView queue = onGlass(text("Queue", 15, Look.accent(c), true));
            queue.setGravity(Gravity.CENTER);
            queue.setPadding(dp(20), 0, dp(14), 0);
            queue.setOnClickListener(v -> recorder().stopRecord(true, "queue", true));
            bar.addView(queue, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            ImageView send = new ImageView(c);
            send.setImageResource(R.drawable.ic_send);
            send.setColorFilter(0xFFFFFFFF);
            send.setPadding(dp(8), dp(8), dp(6), dp(8));
            GradientDrawable disc = new GradientDrawable();
            disc.setShape(GradientDrawable.OVAL);
            disc.setColor(Look.accent(c));
            send.setBackground(disc);
            send.setContentDescription("Send");
            send.setOnClickListener(v -> recorder().stopRecord(true, "mini player"));
            bar.addView(send, new LinearLayout.LayoutParams(dp(34), dp(34)));
        } else {
            speedButton = text(Audio.speedLabel(c), 12, 0xFFFFFFFF, true); // 1×, 1.5×, 2×: a tap, the next one
            speedButton.setGravity(Gravity.CENTER);
            speedButton.setPadding(dp(8), 0, dp(8), 0);
            GradientDrawable speedShape = new GradientDrawable();
            speedShape.setCornerRadius(dp(11));
            speedShape.setColor(Look.color(c, R.attr.oFaint));
            speedButton.setBackground(speedShape);
            speedButton.setOnClickListener(v -> {
                Audio.nextSpeed(getContext());
                speedButton.setText(Audio.speedLabel(getContext()));
            });
            LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(22));
            sl.gravity = Gravity.CENTER_VERTICAL;
            sl.setMarginStart(dp(10));
            bar.addView(speedButton, sl);
            playButton = onGlass(text(OrbActivity.PAUSE, 14, Look.accent(c), false));
            playButton.setGravity(Gravity.CENTER);
            playButton.setOnClickListener(v -> {
                if (Audio.nowPaused()) {
                    Audio.resume();
                } else {
                    Audio.pause();
                }
            });
            LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT);
            pl.setMarginStart(dp(6));
            bar.addView(playButton, pl);
            ImageView close = new ImageView(c);
            close.setImageResource(R.drawable.ic_close);
            close.setColorFilter(glass ? 0xFFFFFFFF : Look.color(c, R.attr.oSoft));
            if (glass) {
                close.setElevation(0);
            }
            close.setPadding(dp(11), dp(11), dp(11), dp(11));
            close.setContentDescription("Close");
            close.setOnClickListener(v -> Audio.stopAll());
            bar.addView(close, new LinearLayout.LayoutParams(dp(40), dp(40)));
        }
        // the card only as wide as the bar needs (its joins clear the card's corners) and the wave a few seconds
        bar.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(dp(46),
                MeasureSpec.EXACTLY));
        int width = Math.min(widest(), Math.max(bar.getMeasuredWidth() + dp(48), dp(recording ? 250 : 226)));
        if (recording) {
            recordingWidth = width;
        }
        setWidth(width);
        tellShown();
    }

    private int widest() {
        return Math.min(Math.round(getResources().getDisplayMetrics().widthPixels * 0.86f), dp(440));
    }

    private void setWidth(int width) {
        LayoutParams lp = (LayoutParams) piece.getLayoutParams();
        if (lp.width != width) {
            lp.width = width;
            piece.setLayoutParams(lp);
        }
    }

    /** The orb as on the list: coral and moving with your voice while it listens, livelier while it speaks. */
    private void liven() {
        if (face == null) {
            return;
        }
        boolean recording = "recording".equals(mode);
        face.setLive("playing".equals(mode) && !Audio.nowPaused(), recording, false, recording ? Audio.levelNow() : 0);
    }

    // what it does ---------------------------------------------------------------------------------------------------
    private Audio recorder() {
        if (audio == null) {
            audio = new Audio(getContext(), activity, new Audio.Listener() {
                @Override
                public void onPlay(String id, String what) {
                    // the mini player follows Audio by itself
                }

                @Override
                public void onRecord(String id, boolean on) {
                    refresh();
                }

                @Override
                public void onSent(String id, String message, String words) {
                    String r = Sent.result(message);
                    if (!"Cancelled".equals(message) && !"sent".equals(r) && !"note".equals(r) && !"waking".equals(r)) {
                        Toast.makeText(getContext(), message, Toast.LENGTH_LONG).show(); // what went wrong
                    }
                }
            });
        }
        return audio;
    }

    /** The waves: while it plays, a tap plays or pauses it; while you record, nothing. */
    private void tapWaves() {
        if (!"playing".equals(mode)) {
            return;
        }
        if (Audio.nowPaused()) {
            Audio.resume();
        } else {
            Audio.pause();
        }
    }

    private void openChat() {
        if ("undo".equals(mode)) {
            return; // only Undo, or swipe it away
        }
        String orbId = "playing".equals(mode) ? Audio.nowOrb() : Audio.recordingNow();
        if (orbId != null && !orbId.isEmpty()) {
            activity.startActivity(MainActivity.openChat(activity, orbId)); // Back from it comes to the list
        }
    }

    /** Swiped away: a recording is dropped in five seconds unless Undo; an answer stops; Undo's card goes. */
    private void swipedAway() {
        switch (mode) {
            case "recording":
                discarding = Audio.recordingNow();
                dropper = recorder();
                UI.removeCallbacks(DROP);
                UI.postDelayed(DROP, UNDO_MS);
                break;
            case "playing":
                Audio.stopAll();
                break;
            case "undo":
                dropNow();
                break;
            default:
                break;
        }
        redrawAll();
    }

    private void undo() {
        discarding = null;
        UI.removeCallbacks(DROP);
        redrawAll();
    }

    private static void dropNow() {
        UI.removeCallbacks(DROP);
        String id = discarding;
        discarding = null;
        if (id != null && id.equals(Audio.recordingNow()) && dropper != null) {
            dropper.stopRecord(false); // what was said is not kept
        }
        redrawAll();
    }

    private static void redrawAll() {
        for (MiniPlayer p : new ArrayList<>(SHOWN)) {
            p.shownFor = "\u0000"; // made again, from the start
            p.refresh();
        }
    }

    // helpers ---------------------------------------------------------------------------------------------------------
    /** An orb's name and colours, as the phone last listed them. */
    static Orb orbFor(Context c, String id) {
        Orb known = null;
        if (id != null) { // as last listed: a new name or colour shows at once
            try {
                JSONObject saved = Api.savedOrbs(c);
                if (saved != null) {
                    for (Orb o : Orb.parseAll(saved)) {
                        ORBS.put(o.id, o);
                    }
                }
            } catch (Exception ignored) {
                // no list kept yet
            }
            known = ORBS.get(id);
        }
        if (known == null) {
            known = new Orb();
            known.id = id == null ? "" : id;
            known.title = "An orb";
        }
        return known;
    }

    /** The start of a name: a few letters are enough beside the orb. */
    static String shortName(String name) {
        String n = name == null || name.isEmpty() ? "An orb" : name.trim();
        return n.length() <= 10 ? n : n.substring(0, 9).trim() + "…";
    }

    private TextView text(String words, int sp, int color, boolean bold) {
        TextView t = new TextView(getContext());
        t.setText(words);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private static String clock(int ms) {
        int s = Math.max(0, Math.round(ms / 1000f));
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * The card and its bar, swiped away sideways (or down) as a notification is; while an answer plays, the
     * waves held a moment, then dragged, move it back or forward instead (and it isn't swiped away then).
     */
    private final class Piece extends LinearLayout {
        private final float slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private final float pitch = 4.5f * getResources().getDisplayMetrics().density; // one bar of the wave
        private float downX, downY;
        private boolean dragging, down, scrubbing;
        private int scrubFrom; // ms: where it was when held
        private VelocityTracker speed;
        private final Runnable hold = () -> {
            if (!"playing".equals(mode) || dragging) {
                return;
            }
            scrubbing = true;
            Audio.startScrub();
            scrubFrom = Audio.scrubStart();
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            getParent().requestDisallowInterceptTouchEvent(true);
        };

        Piece(Context c) {
            super(c);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            if (glass) {
                drawGlass(canvas);
            }
            super.dispatchDraw(canvas);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            track(e);
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = e.getRawX();
                downY = e.getRawY();
                dragging = false;
                scrubbing = false;
                removeCallbacks(hold);
                if ("playing".equals(mode) && e.getY() < card.getBottom()) {
                    postDelayed(hold, HOLD_MS); // held still on the waves: it moves through the answer
                }
                return false;
            }
            if (scrubbing) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    finishScrub(); // let go: the waves' tap doesn't count
                } else {
                    scrubTo(e);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                removeCallbacks(hold);
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE && !dragging) {
                float dx = e.getRawX() - downX;
                float dy = e.getRawY() - downY;
                if (Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                    dragging = true;
                    down = false;
                } else if (dy > slop && dy > Math.abs(dx) * 1.2f) {
                    dragging = true;
                    down = true;
                }
                if (dragging) {
                    removeCallbacks(hold); // moved at once: a swipe
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            return dragging;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            track(e);
            if (scrubbing) {
                if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    finishScrub();
                } else {
                    scrubTo(e);
                }
                return true;
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX;
                    float dy = e.getRawY() - downY;
                    if (!dragging && (Math.abs(dx) > slop || dy > slop)) {
                        dragging = true;
                        down = dy > Math.abs(dx);
                        removeCallbacks(hold);
                    }
                    if (dragging) {
                        if (down) {
                            setTranslationY(Math.max(0, dy));
                            setAlpha(1f - Math.min(0.7f, Math.max(0, dy) / Math.max(1, getHeight())));
                        } else {
                            setTranslationX(dx);
                            setAlpha(1f - Math.min(0.7f, Math.abs(dx) / Math.max(1, getWidth())));
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    removeCallbacks(hold);
                    if (!dragging) {
                        return true;
                    }
                    dragging = false;
                    float vx = 0;
                    float vy = 0;
                    if (speed != null) {
                        speed.computeCurrentVelocity(1000);
                        vx = speed.getXVelocity();
                        vy = speed.getYVelocity();
                    }
                    float dx = getTranslationX();
                    float dy = getTranslationY();
                    float fast = 900 * getResources().getDisplayMetrics().density;
                    boolean away = e.getActionMasked() == MotionEvent.ACTION_UP && (down
                            ? dy > getHeight() * 0.45f || (vy > fast && dy > slop)
                            : Math.abs(dx) > getWidth() * 0.32f || (Math.abs(vx) > fast && Math.abs(dx) > slop));
                    if (away) {
                        animate().translationX(down ? 0 : Math.signum(dx) * getWidth() * 1.2f)
                                .translationY(down ? getHeight() * 1.5f : 0).alpha(0f).setDuration(160)
                                .withEndAction(MiniPlayer.this::swipedAway).start();
                    } else {
                        animate().translationX(0).translationY(0).alpha(1f).setDuration(160).start();
                    }
                    return true;
                }
                default:
                    return true;
            }
        }

        /** As tape: dragged right, the last seconds come back under the finger; left, it goes ahead. */
        private void scrubTo(MotionEvent e) {
            float dx = e.getRawX() - downX;
            Audio.scrubTo(scrubFrom - Math.round(dx / pitch * LiveWaveView.SLOT_MS));
        }

        private void finishScrub() {
            scrubbing = false;
            Audio.endScrub();
            MiniPlayer.this.refresh();
        }

        @Override
        protected void onDetachedFromWindow() {
            removeCallbacks(hold);
            if (scrubbing) {
                finishScrub();
            }
            super.onDetachedFromWindow();
        }

        private void track(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                if (speed != null) {
                    speed.recycle();
                }
                speed = VelocityTracker.obtain();
            }
            if (speed != null) {
                MotionEvent copy = MotionEvent.obtain(e);
                copy.setLocation(e.getRawX(), e.getRawY());
                speed.addMovement(copy);
                copy.recycle();
            }
        }
    }

    /** The light bar under the card, part of it: its joins curve into the card, its foot is rounded. */
    private final class Hang extends LinearLayout {
        private final int fillet = dp(10);

        Hang(Context c) {
            super(c);
            setPadding(fillet + dp(14), 0, fillet + dp(14), 0);
            setBackground(new Drawable() {
                private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
                private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);

                @Override
                public void draw(Canvas canvas) {
                    Path shape = edge();
                    line.setStyle(Paint.Style.STROKE);
                    if (glass) { // on a file: the piece draws the glass and the rim, round the card and the bar together
                        return;
                    }
                    Path closed = new Path(shape);
                    closed.close();
                    fill.setColor(Look.color(getContext(), R.attr.oBubbleMe));
                    line.setColor(Look.color(getContext(), R.attr.oCardStroke));
                    line.setStrokeWidth(Math.max(1, dp(1) / 2f));
                    canvas.drawPath(closed, fill);
                    canvas.drawPath(shape, line);
                }

                @Override
                public void setAlpha(int alpha) {
                    fill.setAlpha(alpha);
                }

                @Override
                public void setColorFilter(ColorFilter filter) {
                    fill.setColorFilter(filter);
                }

                @Override
                public int getOpacity() {
                    return PixelFormat.TRANSLUCENT;
                }
            });
        }

        /** Its sides and foot, open at the top where it joins the card (its joins curve into it). */
        private Path edge() {
            float w = getWidth();
            float h = getHeight();
            float r = dp(16);
            Path shape = new Path();
            shape.moveTo(0, 0);
            shape.quadTo(fillet, 0, fillet, fillet);
            shape.lineTo(fillet, h - r);
            shape.quadTo(fillet, h, fillet + r, h);
            shape.lineTo(w - fillet - r, h);
            shape.quadTo(w - fillet, h, w - fillet, h - r);
            shape.lineTo(w - fillet, fillet);
            shape.quadTo(w - fillet, 0, w, 0);
            return shape;
        }

        /** Its whole shape, closed. */
        Path outline() {
            Path closed = edge();
            closed.close();
            return closed;
        }
    }
}
