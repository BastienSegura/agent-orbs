package dev.agentorbs.phone;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Floating orbs, over every app, for the orbs whose Float switch is on, like
 * chat heads: tap one to open its chat over the app you're in (the floating
 * orbs line up at the top meanwhile; tap it again to fold the chat), hold it
 * to talk at once (coral; let go and keep talking, tap to send), drag to
 * move (it settles on the nearest edge), drag onto the cross at the bottom
 * to put it away. Run by the background service, on the main thread.
 */
final class Floats implements Audio.Listener {
    private final Context context;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Bubble> bubbles = new HashMap<>();
    private final Audio audio;
    private List<Orb> orbs;
    private View trash;
    private WindowManager.LayoutParams trashParams;
    private String expanded; // the orb whose chat is open: the orbs line up at the top
    private boolean hidden; // the app's own screens are in front

    Floats(Context context) {
        this.context = context;
        this.wm = context.getSystemService(WindowManager.class);
        this.audio = new Audio(context, null, this);
        tick();
    }

    static boolean allowed(Context c) {
        return Settings.canDrawOverlays(c);
    }

    static boolean floating(Context c, String id) {
        return Api.prefs(c).getBoolean("float-" + id, false);
    }

    private int dp(float value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics());
    }

    // which orbs float -----------------------------------------------------------------
    void update(List<Orb> latest) {
        orbs = latest;
        refresh();
    }

    void refresh() {
        if (orbs == null) {
            return;
        }
        Set<String> wanted = new HashSet<>();
        if (allowed(context)) {
            for (Orb orb : orbs) {
                if (floating(context, orb.id)) {
                    wanted.add(orb.id);
                    Bubble bubble = bubbles.get(orb.id);
                    if (bubble == null) {
                        bubble = new Bubble(orb, bubbles.size());
                        bubbles.put(orb.id, bubble);
                        if (expanded != null) {
                            panel(expanded);
                        }
                    }
                    bubble.set(orb);
                    bubble.view.setVisibility(hidden ? View.GONE : View.VISIBLE);
                }
            }
        }
        for (String id : new HashSet<>(bubbles.keySet())) {
            if (!wanted.contains(id)) {
                bubbles.remove(id).remove();
            }
        }
    }

    /** A chat panel opened for this orb (or closed: null): line the orbs up at the top, or send them home. */
    void panel(String orbId) {
        expanded = orbId;
        DisplayMetrics m = context.getResources().getDisplayMetrics();
        int i = 0;
        for (Orb orb : orbs == null ? java.util.Collections.<Orb>emptyList() : orbs) {
            Bubble bubble = bubbles.get(orb.id);
            if (bubble == null) {
                continue;
            }
            if (orbId == null) {
                bubble.glide(bubble.homeX(), bubble.homeY());
                bubble.view.setAlpha(1f);
            } else {
                bubble.glide(m.widthPixels - bubble.size - i * (bubble.size + dp(2)), dp(28));
                bubble.view.setAlpha(orb.id.equals(orbId) ? 1f : 0.75f);
                i++;
            }
        }
    }

    /** The app's own screens are in front: step aside (but stay for a chat panel). */
    void hide(boolean hide) {
        hidden = hide;
        for (Bubble bubble : bubbles.values()) {
            bubble.view.setVisibility(hide ? View.GONE : View.VISIBLE);
            if (hide) {
                bubble.say(null, false, 0);
            }
        }
    }

    void destroy() {
        audio.release();
        for (Bubble bubble : bubbles.values()) {
            bubble.remove();
        }
        bubbles.clear();
        hideTrash();
    }

    private Orb orb(String id) {
        if (orbs != null) {
            Orb found = Orb.find(orbs, id);
            if (found != null) {
                return found;
            }
        }
        Orb blank = new Orb();
        blank.id = id;
        return blank;
    }

    /** The live part: who speaks, who listens, the voice level and the timer. */
    private void tick() {
        String talking = audio.recording();
        for (Bubble bubble : bubbles.values()) {
            String id = bubble.orb.id;
            boolean listening = id.equals(talking);
            bubble.view.setLive(id.equals(audio.playing()), listening,
                    id.equals(audio.sending()) || id.equals(audio.fetching()), listening ? audio.level() : 0);
            if (listening) {
                long s = audio.elapsedMs() / 1000;
                bubble.say(String.format(Locale.ROOT, "Listening %d:%02d · tap to send", s / 60, s % 60), true, 0);
            }
        }
        ui.postDelayed(this::tick, bubbles.isEmpty() ? 1000 : 150);
    }

    // what the orb says next to it ---------------------------------------------------
    @Override
    public void onPlay(String id, String what) {
        Bubble bubble = bubbles.get(id);
        if (bubble == null) {
            return;
        }
        switch (what) {
            case "preparing":
                bubble.say("Preparing the voice…", false, 0);
                break;
            case "playing":
                bubble.say("Speaking · tap to stop", false, 0);
                break;
            case "stopped":
                bubble.say(null, false, 0);
                break;
            default:
                bubble.say(what, false, 3000);
        }
    }

    @Override
    public void onRecord(String id, boolean on) {
        Bubble bubble = bubbles.get(id);
        if (bubble != null && !on) {
            bubble.say("Reading it on the laptop…", false, 0);
        }
    }

    @Override
    public void onSent(String id, String message, String words) {
        Bubble bubble = bubbles.get(id);
        if (bubble != null) {
            bubble.say(message, false, 3500);
        } else {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        }
    }

    // the cross to put an orb away -------------------------------------------------------
    private void showTrash() {
        if (trash != null) {
            return;
        }
        TextView cross = new TextView(context);
        cross.setText("✕");
        cross.setTextSize(24);
        cross.setTextColor(0xFFFFFFFF);
        cross.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xCC20242D);
        circle.setStroke(dp(2), 0x88FFFFFF);
        cross.setBackground(circle);
        trashParams = overlayParams(dp(64), dp(64));
        trashParams.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        trashParams.y = dp(48);
        trash = cross;
        wm.addView(trash, trashParams);
    }

    private void hideTrash() {
        if (trash != null) {
            wm.removeView(trash);
            trash = null;
        }
    }

    private boolean overTrash(float rawX, float rawY) {
        DisplayMetrics m = context.getResources().getDisplayMetrics();
        float cx = m.widthPixels / 2f;
        float cy = m.heightPixels - dp(48) - dp(32);
        return Math.hypot(rawX - cx, rawY - cy) < dp(80);
    }

    private WindowManager.LayoutParams overlayParams(int w, int h) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        return lp;
    }

    // one floating orb ---------------------------------------------------------------------
    private final class Bubble {
        Orb orb;
        final OrbView view;
        final TextView label; // a short line beside the orb, in a window of its own
        final WindowManager.LayoutParams lp;
        final WindowManager.LayoutParams labelParams;
        final int size = dp(76);
        boolean dragging;
        boolean labelShown;
        float downX, downY;
        int startX, startY;
        private final Runnable hideLabel;

        Bubble(Orb orb, int index) {
            this.orb = orb;
            view = new OrbView(context);
            view.setRestFps(6); // quiet orbs barely redraw: easy on the battery
            label = new TextView(context);
            label.setTextSize(13);
            label.setPadding(dp(10), dp(6), dp(10), dp(6));
            label.setMaxWidth(dp(240));
            hideLabel = () -> say(null, false, 0);

            lp = overlayParams(size, size);
            DisplayMetrics m = context.getResources().getDisplayMetrics();
            lp.x = Api.prefs(context).getInt("float-x-" + orb.id, m.widthPixels - size);
            lp.y = Api.prefs(context).getInt("float-y-" + orb.id, m.heightPixels / 4 + index * (size + dp(16)));
            labelParams = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT);
            labelParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            wm.addView(view, lp);
            listen();
        }

        void set(Orb fresh) {
            orb = fresh;
            view.setOrb(fresh);
        }

        void remove() {
            say(null, false, 0);
            try {
                wm.removeView(view);
            } catch (Exception ignored) {
                // gone already
            }
        }

        /** A short line beside the orb (dark on white, coral while it listens); null hides it. */
        void say(String text, boolean coral, long hideAfterMs) {
            ui.removeCallbacks(hideLabel);
            if (text == null) {
                if (labelShown) {
                    labelShown = false;
                    try {
                        wm.removeView(label);
                    } catch (Exception ignored) {
                        // gone already
                    }
                }
                return;
            }
            GradientDrawable pill = new GradientDrawable();
            pill.setCornerRadius(dp(14));
            pill.setColor(0xF2FCFCFC);
            label.setBackground(pill);
            label.setTextColor(coral ? 0xFFE03861 : 0xFF3A3A3C);
            label.setText(text);
            placeLabel();
            if (!labelShown) {
                labelShown = true;
                wm.addView(label, labelParams);
            } else {
                wm.updateViewLayout(label, labelParams);
            }
            if (hideAfterMs > 0) {
                ui.postDelayed(hideLabel, hideAfterMs);
            }
        }

        /** Beside the orb, toward the middle of the screen. */
        private void placeLabel() {
            DisplayMetrics m = context.getResources().getDisplayMetrics();
            label.measure(View.MeasureSpec.makeMeasureSpec(dp(240), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            boolean onRight = lp.x + size / 2 > m.widthPixels / 2;
            labelParams.x = onRight ? lp.x - label.getMeasuredWidth() - dp(4) : lp.x + size + dp(4);
            labelParams.y = lp.y + (size - label.getMeasuredHeight()) / 2;
        }

        private void moved() {
            wm.updateViewLayout(view, lp);
            if (labelShown) {
                placeLabel();
                wm.updateViewLayout(label, labelParams);
            }
        }

        private void listen() {
            GestureDetector gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onSingleTapUp(MotionEvent e) {
                    if (orb.id.equals(audio.recording())) {
                        audio.stopRecord(true); // while listening, a tap sends at once
                    } else if (audio.recording() == null && audio.sending() == null) {
                        audio.stopPlay();
                        if (orb.id.equals(PanelActivity.openId())) {
                            PanelActivity.close(); // its chat was open: fold it
                        } else {
                            say(null, false, 0);
                            PanelActivity.show(context, orb.id); // like a chat head: its chat opens
                        }
                    }
                    return true;
                }

                @Override
                public void onLongPress(MotionEvent e) {
                    if (dragging || audio.recording() != null || audio.sending() != null) {
                        return;
                    }
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    if (audio.startRecord(orb.id)) {
                        say("Listening · tap to send", true, 0);
                    }
                }
            });
            gestures.setOnDoubleTapListener(null); // a tap opens the chat at once
            int slop = dp(8);
            view.setOnTouchListener((v, event) -> {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dragging = false;
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startX = lp.x;
                        startY = lp.y;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        if (!dragging && expanded == null && Math.hypot(dx, dy) > slop
                                && !orb.id.equals(audio.recording())) {
                            dragging = true;
                            MotionEvent cancel = MotionEvent.obtain(event); // no tap, no hold: a drag
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            gestures.onTouchEvent(cancel);
                            cancel.recycle();
                            showTrash();
                        }
                        if (dragging) {
                            lp.x = startX + (int) dx;
                            lp.y = startY + (int) dy;
                            moved();
                            float grow = overTrash(event.getRawX(), event.getRawY()) ? 1.25f : 1f;
                            trash.setScaleX(grow);
                            trash.setScaleY(grow);
                            return true;
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dragging) {
                            dragging = false;
                            boolean away = overTrash(event.getRawX(), event.getRawY());
                            hideTrash();
                            if (away) { // put away: its Float switch goes off
                                Api.prefs(context).edit().putBoolean("float-" + orb.id, false).apply();
                                if (orb.id.equals(audio.playing())) {
                                    audio.stopPlay();
                                }
                                refresh();
                            } else {
                                settle();
                            }
                            return true;
                        }
                        break;
                    default:
                        break;
                }
                return gestures.onTouchEvent(event);
            });
        }

        int homeX() {
            DisplayMetrics m = context.getResources().getDisplayMetrics();
            return Api.prefs(context).getInt("float-x-" + orb.id, m.widthPixels - size);
        }

        int homeY() {
            DisplayMetrics m = context.getResources().getDisplayMetrics();
            return Api.prefs(context).getInt("float-y-" + orb.id, m.heightPixels / 4);
        }

        /** Somewhere else, gently (not remembered: lining up for a chat). */
        void glide(int x, int y) {
            ValueAnimator move = ValueAnimator.ofFloat(0f, 1f);
            int fromX = lp.x;
            int fromY = lp.y;
            move.setDuration(240);
            move.addUpdateListener(a -> {
                float k = (float) a.getAnimatedValue();
                lp.x = (int) (fromX + (x - fromX) * k);
                lp.y = (int) (fromY + (y - fromY) * k);
                try {
                    moved();
                } catch (Exception ignored) {
                    // removed meanwhile
                }
            });
            move.start();
        }

        /** To the nearest edge, gently, and remembered there. */
        private void settle() {
            DisplayMetrics m = context.getResources().getDisplayMetrics();
            int target = lp.x + size / 2 < m.widthPixels / 2 ? 0 : m.widthPixels - size;
            lp.y = Math.max(dp(24), Math.min(lp.y, m.heightPixels - size - dp(24)));
            ValueAnimator slide = ValueAnimator.ofInt(lp.x, target);
            slide.setDuration(220);
            slide.addUpdateListener(a -> {
                lp.x = (int) a.getAnimatedValue();
                try {
                    moved();
                } catch (Exception ignored) {
                    // removed meanwhile
                }
            });
            slide.start();
            Api.prefs(context).edit()
                    .putInt("float-x-" + orb.id, target)
                    .putInt("float-y-" + orb.id, lp.y)
                    .apply();
        }
    }
}
