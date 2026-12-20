package dev.agentorbs.phone;

import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;

/**
 * Swipe down to close, as in a photo viewer: the view follows the finger down and fades; let go
 * far enough, or quickly, and it slides away and closes, else it comes back into place. Fed from
 * the screen's dispatchTouchEvent, so it works over whatever the view holds.
 */
final class PullDown {
    interface Below {
        void cancel(MotionEvent cancel); // the views below let go of the finger: the swipe is ours
    }

    private final View target;
    private final Runnable close;
    private final float density;
    private float x, y;
    private boolean pulling, pullable;
    private VelocityTracker speed;

    PullDown(View target, Runnable close) {
        this.target = target;
        this.close = close;
        this.density = target.getResources().getDisplayMetrics().density;
    }

    /**
     * canStart: asked when a finger goes down, whether a swipe down may close it now (not while a
     * picture is zoomed in, nor while something in it can scroll up). True: the event is ours.
     */
    boolean onTouch(MotionEvent ev, java.util.function.BooleanSupplier canStart, Below below) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                x = ev.getRawX();
                y = ev.getRawY();
                pulling = false;
                int[] at = new int[2];
                target.getLocationOnScreen(at);
                pullable = target.getVisibility() == View.VISIBLE && y >= at[1] && y <= at[1] + target.getHeight()
                        && canStart.getAsBoolean();
                if (speed != null) {
                    speed.recycle();
                }
                speed = VelocityTracker.obtain();
                speed.addMovement(ev);
                return false;
            }
            case MotionEvent.ACTION_MOVE: {
                if (speed != null) {
                    speed.addMovement(ev);
                }
                float dx = ev.getRawX() - x;
                float dy = ev.getRawY() - y;
                if (!pulling) {
                    if (!pullable || ev.getPointerCount() > 1 || dy < 16 * density || dy < Math.abs(dx) * 1.5f) {
                        if (ev.getPointerCount() > 1 || Math.abs(dx) > 16 * density || dy < -16 * density) {
                            pullable = false; // a pinch, a swipe aside or up: not this
                        }
                        return false;
                    }
                    pulling = true;
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    below.cancel(cancel);
                    cancel.recycle();
                }
                float down = Math.max(0, dy);
                target.setTranslationY(down);
                target.setAlpha(1f - Math.min(0.6f, down / Math.max(1, target.getHeight())));
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!pulling) {
                    return false;
                }
                pulling = false;
                float dy = ev.getRawY() - y;
                float fast = 0;
                if (speed != null) {
                    speed.addMovement(ev);
                    speed.computeCurrentVelocity(1000);
                    fast = speed.getYVelocity();
                }
                boolean away = ev.getActionMasked() == MotionEvent.ACTION_UP
                        && (dy > target.getHeight() * 0.22f || (fast > 900 * density && dy > 48 * density));
                if (away) {
                    target.animate().translationY(target.getHeight()).alpha(0f).setDuration(160)
                            .withEndAction(close).start();
                } else {
                    target.animate().translationY(0).alpha(1f).setDuration(160).start();
                }
                return true;
            }
            default:
                return pulling;
        }
    }
}
