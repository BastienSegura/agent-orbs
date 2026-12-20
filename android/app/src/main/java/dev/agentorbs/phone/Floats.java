package dev.agentorbs.phone;

import android.animation.ValueAnimator;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Floating orbs over every app, for the orbs whose Float switch is on, like
 * chat heads. They show as one bubble on the screen's edge: the orb with the
 * latest news (the others hidden behind it), and a badge counting the orbs
 * that have a new answer or a question. Tap the stack to open the top
 * orb's chat over the app you're in (the orbs line up at the top: tap one to
 * switch chat, the same one to fold it); hold it to talk to the top orb at
 * once (coral; let go and keep talking, tap to send); drag it to move it (it
 * settles on the nearest edge), or onto the cross at the bottom to put them
 * all away. Run by the background service, on the main thread.
 */
final class Floats implements Audio.Listener {
    private final Context context;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Bubble> bubbles = new HashMap<>();
    private final Audio audio;
    private final int size;
    private List<Orb> orbs;
    private View trash;
    private TextView badge;
    private WindowManager.LayoutParams badgeParams;
    private String expanded; // the orb whose chat is open: the orbs line up at the top
    private boolean hidden; // the app's own screens are in front
    private String topId; // the orb drawn in front, for the window order
    private long outSince; // when the app's screens left the front (0: one is in front)
    private String noticeFor; // the orb the recording notification is about
    private int stackX, stackY;

    Floats(Context context) {
        this.context = context;
        this.wm = context.getSystemService(WindowManager.class);
        this.audio = new Audio(context, null, this);
        this.size = dp(76);
        DisplayMetrics m = context.getResources().getDisplayMetrics();
        stackX = Api.prefs(context).getInt("stack-x", m.widthPixels - size);
        stackY = Api.prefs(context).getInt("stack-y", m.heightPixels / 4);
        tick();
    }

    static boolean allowed(Context c) {
        return Settings.canDrawOverlays(c);
    }

    /** Adds a window over other apps; false if Android refuses it (the permission was taken back). */
    private boolean show(View v, WindowManager.LayoutParams lp) {
        try {
            wm.addView(v, lp);
            return true;
        } catch (RuntimeException refused) {
            return false;
        }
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
                        bubble = new Bubble(orb);
                        bubbles.put(orb.id, bubble);
                    }
                    bubble.set(orb);
                }
            }
        }
        for (String id : new HashSet<>(bubbles.keySet())) {
            if (!wanted.contains(id)) {
                bubbles.remove(id).remove();
            }
        }
        layout(true);
    }

    /** The news first (a new answer or a question), then the most recently active. */
    private List<Bubble> order() {
        List<Bubble> all = new ArrayList<>(bubbles.values());
        all.sort((a, b) -> {
            if (a.orb.hasNews() != b.orb.hasNews()) {
                return a.orb.hasNews() ? -1 : 1;
            }
            if (a.orb.active != b.orb.active) {
                return Long.compare(b.orb.active, a.orb.active);
            }
            return a.orb.id.compareTo(b.orb.id);
        });
        return all;
    }

    /** Where each orb goes: the stack, or lined up for a chat panel; and the badge. */
    private void layout(boolean animate) {
        List<Bubble> all = order();
        DisplayMetrics m = context.getResources().getDisplayMetrics();
        for (int i = 0; i < all.size(); i++) {
            Bubble b = all.get(i);
            int x;
            int y;
            if (expanded != null) { // lined up at the top, every one tappable
                x = m.widthPixels - size - i * (size + dp(2));
                y = dp(28);
                b.fade(b.orb.id.equals(expanded) ? 1f : 0.75f, animate);
                b.touchable(true);
            } else { // one bubble: the top orb alone, the others hidden right behind it
                x = stackX;
                y = stackY;
                b.fade(i == 0 ? 1f : 0f, animate);
                b.touchable(i == 0);
            }
            b.view.setVisibility(hidden ? View.GONE : View.VISIBLE);
            if (animate) {
                b.glide(x, y);
            } else {
                b.place(x, y);
            }
        }
        String top = all.isEmpty() ? null : all.get(0).orb.id;
        boolean raised = false;
        if (top != null && !top.equals(topId)) { // the front orb's window goes on top of the others
            topId = top;
            for (int i = all.size() - 1; i >= 0; i--) {
                all.get(i).raise();
            }
            raised = true;
        }
        showBadge(all, raised);
    }

    /** How many floating orbs have something for you, on the top orb's shoulder. */
    private void showBadge(List<Bubble> all, boolean raised) {
        int count = 0;
        for (Bubble b : all) {
            if (b.orb.hasNews()) {
                count++;
            }
        }
        boolean show = count > 0 && expanded == null && !hidden && !all.isEmpty();
        if (!show) {
            if (badge != null) {
                wm.removeView(badge);
                badge = null;
            }
            return;
        }
        if (badge == null) {
            badge = new TextView(context);
            badge.setTextColor(0xFFFFFFFF);
            badge.setTextSize(12);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setGravity(Gravity.CENTER);
            badge.setMinWidth(dp(22));
            badge.setPadding(dp(6), 0, dp(6), 0);
            GradientDrawable dot = new GradientDrawable();
            dot.setCornerRadius(dp(11));
            dot.setColor(0xFFE5484D);
            dot.setStroke(dp(2), 0xFF0F1115);
            badge.setBackground(dot);
            badgeParams = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, dp(22));
            badgeParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (!show(badge, badgeParams)) {
                badge = null;
                return;
            }
        } else if (raised) {
            wm.removeView(badge); // stays above the orbs
            if (!show(badge, badgeParams)) {
                badge = null;
                return;
            }
        }
        badge.setText(String.valueOf(count));
        placeBadge();
    }

    private void placeBadge() {
        if (badge == null) {
            return;
        }
        badgeParams.x = stackX + size - dp(26);
        badgeParams.y = stackY + dp(4);
        wm.updateViewLayout(badge, badgeParams);
    }

    /** A chat panel opened for this orb (or closed: null): line the orbs up at the top, or stack them again. */
    void panel(String orbId) {
        expanded = orbId;
        if (orbs != null) {
            refresh(); // the overlay permission may have gone meanwhile
        } else {
            layout(true);
        }
    }

    /** The app's own screens are in front: step aside (but stay for a chat panel). */
    void hide(boolean hide) {
        hidden = hide;
        outSince = hide ? 0 : SystemClock.elapsedRealtime();
        for (Bubble bubble : bubbles.values()) {
            if (hide) {
                bubble.say(null, false, 0);
            }
        }
        if (!allowed(context)) {
            refresh(); // the permission was taken back: no window may be added
            return;
        }
        layout(false);
    }

    void destroy() {
        audio.release();
        for (Bubble bubble : bubbles.values()) {
            bubble.remove();
        }
        bubbles.clear();
        if (badge != null) {
            wm.removeView(badge);
            badge = null;
        }
        hideTrash();
    }

    /** The live part: who speaks, who listens, the voice level and the timer. */
    private void tick() {
        String talking = audio.recording();
        for (Bubble bubble : bubbles.values()) {
            String id = bubble.orb.id;
            boolean listening = id.equals(talking);
            bubble.view.setLive(id.equals(audio.playing()), listening,
                    id.equals(audio.sending()) || id.equals(audio.fetching()), listening ? audio.level() : 0);
            // "Listening" beside the orb only while it can be seen (the app's screens show the
            // recording themselves), and gone as soon as the recording ends, wherever it ended
            boolean showable = !hidden && bubble.view.getVisibility() == View.VISIBLE && bubble.view.getAlpha() > 0.5f;
            if (listening && showable) {
                long s = audio.elapsedMs() / 1000;
                bubble.say(String.format(Locale.ROOT, "Listening · %d:%02d", s / 60, s % 60), true, 0);
                bubble.listeningLabel = true;
            } else if (bubble.listeningLabel) {
                bubble.listeningLabel = false;
                bubble.say(null, false, 0);
            }
        }
        // a recording goes on outside the app: a notification says so, to send or drop it
        boolean away = !hidden && outSince > 0 && SystemClock.elapsedRealtime() - outSince > 1500;
        recordingNotice(talking != null && away ? talking : null);
        ui.postDelayed(this::tick, bubbles.isEmpty() && talking == null ? 1000 : 150);
    }

    /** The recording notification's Send or Cancel. */
    void endRecording(boolean send) {
        if (audio.recording() != null) {
            audio.stopRecord(send, "notification");
        }
        recordingNotice(null);
    }

    private void recordingNotice(String orbId) {
        if (orbId == null ? noticeFor == null : orbId.equals(noticeFor)) {
            return;
        }
        noticeFor = orbId;
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        if (orbId == null) {
            nm.cancel(WatchService.RECORDING_ID);
            return;
        }
        Orb orb = orbs == null ? null : Orb.find(orbs, orbId);
        String title = orb == null || orb.title.isEmpty() ? "an orb" : orb.title;
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(context, 7, new Intent(context, OrbActivity.class)
                .putExtra(OrbActivity.EXTRA_ID, orbId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags);
        PendingIntent send = PendingIntent.getService(context, 8,
                new Intent(context, WatchService.class).setAction(WatchService.REC_SEND), flags);
        PendingIntent drop = PendingIntent.getService(context, 9,
                new Intent(context, WatchService.class).setAction(WatchService.REC_CANCEL), flags);
        Notification n = new Notification.Builder(context, WatchService.RECORDING)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Recording for " + title)
                .setWhen(System.currentTimeMillis() - audio.elapsedMs())
                .setUsesChronometer(true)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Send", send).build())
                .addAction(new Notification.Action.Builder(null, "Cancel", drop).build())
                .build();
        nm.notify(WatchService.RECORDING_ID, n);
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
                bubble.say("Preparing…", false, 0);
                break;
            case "playing":
                bubble.say("Speaking", false, 0);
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
            bubble.listeningLabel = false;
            bubble.say("Sending…", false, 0);
        }
    }

    @Override
    public void onSent(String id, String message, String words) {
        if ("Cancelled".equals(message)) {
            return; // your own tap: nothing to tell
        }
        Bubble bubble = bubbles.get(id);
        if (bubble != null) {
            bubble.say(message, false, 3500);
        } else {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        }
    }

    // the cross to put the orbs away -------------------------------------------------------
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
        WindowManager.LayoutParams lp = overlayParams(dp(64), dp(64));
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(48);
        trash = cross;
        if (!show(trash, lp)) {
            trash = null;
        }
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

    /** The stack, moved by a finger: every orb and the badge follow. */
    private void moveStack(int x, int y) {
        stackX = x;
        stackY = y;
        layout(false);
    }

    /** To the nearest edge, gently, and remembered there. */
    private void settleStack() {
        DisplayMetrics m = context.getResources().getDisplayMetrics();
        int targetX = stackX + size / 2 < m.widthPixels / 2 ? 0 : m.widthPixels - size;
        int targetY = Math.max(dp(40), Math.min(stackY, m.heightPixels - size - dp(24)));
        int fromX = stackX;
        int fromY = stackY;
        ValueAnimator slide = ValueAnimator.ofFloat(0f, 1f);
        slide.setDuration(220);
        slide.addUpdateListener(a -> {
            float k = (float) a.getAnimatedValue();
            moveStack((int) (fromX + (targetX - fromX) * k), (int) (fromY + (targetY - fromY) * k));
        });
        slide.start();
        Api.prefs(context).edit().putInt("stack-x", targetX).putInt("stack-y", targetY).apply();
    }

    /** Onto the cross: every floating orb's Float switch goes off. */
    private void putAway() {
        android.content.SharedPreferences.Editor edit = Api.prefs(context).edit();
        for (String id : bubbles.keySet()) {
            edit.putBoolean("float-" + id, false);
        }
        edit.apply();
        audio.stopPlay();
        refresh();
    }

    // one floating orb ---------------------------------------------------------------------
    private final class Bubble {
        Orb orb;
        final OrbView view;
        final TextView label; // a short line beside the orb, in a window of its own
        final WindowManager.LayoutParams lp;
        final WindowManager.LayoutParams labelParams;
        boolean dragging;
        boolean labelShown;
        boolean listeningLabel; // the label says "Listening …": it goes when the recording ends
        float downX, downY;
        int startX, startY;
        private ValueAnimator moving;
        private final Runnable hideLabel;

        Bubble(Orb orb) {
            this.orb = orb;
            view = new OrbView(context);
            view.setRestFps(6); // quiet orbs barely redraw: easy on the battery
            label = new TextView(context);
            label.setTextSize(13);
            label.setPadding(dp(10), dp(6), dp(10), dp(6));
            label.setMaxWidth(dp(240));
            hideLabel = () -> say(null, false, 0);
            lp = overlayParams(size, size);
            lp.x = stackX;
            lp.y = stackY;
            labelParams = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT);
            labelParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            show(view, lp);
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

        /** In front of the windows added before it. */
        void raise() {
            try {
                wm.removeView(view);
                wm.addView(view, lp);
            } catch (Exception ignored) {
                // gone meanwhile
            }
        }

        void fade(float alpha, boolean animate) {
            view.animate().cancel();
            if (animate) {
                view.animate().alpha(alpha).setDuration(200).start();
            } else {
                view.setAlpha(alpha);
            }
        }

        void touchable(boolean yes) {
            int flags = yes ? lp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    : lp.flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (flags != lp.flags) {
                lp.flags = flags;
                update();
            }
        }

        void place(int x, int y) {
            if (moving != null) {
                moving.cancel();
            }
            lp.x = x;
            lp.y = y;
            update();
        }

        void glide(int x, int y) {
            if (lp.x == x && lp.y == y) {
                return;
            }
            if (moving != null) {
                moving.cancel();
            }
            int fromX = lp.x;
            int fromY = lp.y;
            moving = ValueAnimator.ofFloat(0f, 1f);
            moving.setDuration(240);
            moving.addUpdateListener(a -> {
                float k = (float) a.getAnimatedValue();
                lp.x = (int) (fromX + (x - fromX) * k);
                lp.y = (int) (fromY + (y - fromY) * k);
                update();
            });
            moving.start();
        }

        private void update() {
            try {
                wm.updateViewLayout(view, lp);
                if (labelShown) {
                    placeLabel();
                    wm.updateViewLayout(label, labelParams);
                }
            } catch (Exception ignored) {
                // removed meanwhile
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
                labelShown = show(label, labelParams);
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

        private void listen() {
            GestureDetector gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onSingleTapUp(MotionEvent e) {
                    if (orb.id.equals(audio.recording())) {
                        audio.stopRecord(true, "bubble"); // while listening, a tap sends at once
                    } else if (audio.recording() == null) { // opening its chat doesn't stop what plays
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
                    if (dragging || audio.recording() != null) {
                        return;
                    }
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    if (audio.startRecord(orb.id)) {
                        say("Listening", true, 0);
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
                        startX = stackX;
                        startY = stackY;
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
                            say(null, false, 0);
                            showTrash();
                        }
                        if (dragging) {
                            moveStack(startX + (int) dx, startY + (int) dy);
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
                            if (away) {
                                putAway();
                            } else {
                                settleStack();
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
    }
}
