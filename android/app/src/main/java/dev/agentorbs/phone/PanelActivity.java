package dev.agentorbs.phone;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;

import java.lang.ref.WeakReference;

/**
 * An orb's chat opened from a floating orb, over whatever app was in front,
 * like a chat head opening its conversation: the lower three quarters of the
 * screen, the floating orbs lined up above it. Tap outside, or the orb again,
 * to fold it back.
 */
public class PanelActivity extends OrbActivity {
    private static WeakReference<PanelActivity> open = new WeakReference<>(null);

    private boolean shown; // started, not behind another app

    /** The orb whose chat is open as a panel, in front, or null. */
    static String openId() {
        PanelActivity panel = open.get();
        return panel != null && panel.shown && !panel.isFinishing() ? panel.id : null;
    }

    @Override
    protected void onStart() {
        super.onStart();
        shown = true;
        WatchService.panel(this, id);
    }

    @Override
    protected void onStop() {
        shown = false;
        if (open.get() == this) {
            WatchService.panel(this, null); // Home or another app: the orbs stack again
        }
        super.onStop();
    }

    static void close() {
        PanelActivity panel = open.get();
        if (panel != null) {
            panel.finish();
        }
    }

    static void show(Context c, String orbId) {
        close();
        c.startActivity(new Intent(c, PanelActivity.class)
                .putExtra(EXTRA_ID, orbId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        open = new WeakReference<>(this);
        getWindow().setBackgroundDrawableResource(R.drawable.bg_panel); // its rounded top, in the appearance's colour
        Window window = getWindow();
        DisplayMetrics m = getResources().getDisplayMetrics();
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, (int) (m.heightPixels * 0.76));
        window.setGravity(Gravity.BOTTOM);
        window.setDimAmount(0.4f);
        setFinishOnTouchOutside(true);
        WatchService.panel(this, id);
        android.view.View expand = findViewById(R.id.expand); // from the bubble to the full app
        expand.setVisibility(android.view.View.VISIBLE);
        expand.setOnClickListener(v -> {
            startActivity(new Intent(this, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_OPEN, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
        });
    }

    @Override
    protected void onDestroy() {
        if (open.get() == this) {
            open.clear();
            WatchService.panel(this, null);
        }
        super.onDestroy();
    }
}
