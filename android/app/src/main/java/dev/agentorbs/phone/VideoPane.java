package dev.agentorbs.phone;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.MediaController;

import java.util.Map;

/**
 * A video in a TextureView rather than a SurfaceView: its frames are part of the screen's own drawing,
 * so the glass mini player over it shows them. Fits the space it is given, keeping its shape; a tap shows
 * or hides its controls. The player lives as long as the pane: the picture comes back after the screen
 * was left (its surface is handed again).
 */
final class VideoPane extends FrameLayout implements MediaController.MediaPlayerControl, TextureView.SurfaceTextureListener {
    interface Listener {
        void onPrepared(MediaPlayer player);

        void onError();
    }

    private final TextureView texture;
    private final MediaPlayer player = new MediaPlayer();
    private final MediaController controls;
    private Surface surface;
    private boolean prepared;
    private int videoW, videoH;

    VideoPane(Context c, String path, Uri uri, Map<String, String> headers, Listener listener) {
        super(c);
        texture = new TextureView(c);
        texture.setSurfaceTextureListener(this);
        addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER));
        controls = new MediaController(c);
        controls.setMediaPlayer(this);
        controls.setAnchorView(this);
        try {
            if (path != null) {
                player.setDataSource(path);
            } else {
                player.setDataSource(c, uri, headers);
            }
            player.setOnPreparedListener(p -> {
                prepared = true;
                videoW = p.getVideoWidth();
                videoH = p.getVideoHeight();
                requestLayout();
                listener.onPrepared(p);
            });
            player.setOnVideoSizeChangedListener((p, w, h) -> {
                videoW = w;
                videoH = h;
                requestLayout();
            });
            player.setOnErrorListener((p, what, extra) -> {
                listener.onError();
                return true;
            });
            player.prepareAsync();
        } catch (Exception e) {
            post(listener::onError);
        }
    }

    void showControls() {
        if (prepared) {
            controls.show(3000);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP && prepared) {
            if (controls.isShowing()) {
                controls.hide();
            } else {
                controls.show(3000);
            }
        }
        return true;
    }

    /** Its frame fits the space, centred, in the video's own shape. */
    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = MeasureSpec.getSize(heightSpec);
        int tw = w;
        int th = h;
        if (videoW > 0 && videoH > 0 && w > 0 && h > 0) {
            if ((long) videoW * h > (long) w * videoH) {
                th = (int) ((long) w * videoH / videoW);
            } else {
                tw = (int) ((long) h * videoW / videoH);
            }
        }
        texture.measure(MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(th, MeasureSpec.EXACTLY));
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l;
        int h = b - t;
        int tw = texture.getMeasuredWidth();
        int th = texture.getMeasuredHeight();
        texture.layout((w - tw) / 2, (h - th) / 2, (w - tw) / 2 + tw, (h - th) / 2 + th);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        surface = new Surface(st);
        try {
            player.setSurface(surface);
        } catch (Exception ignored) {
            // released meanwhile
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        try {
            player.setSurface(null);
        } catch (Exception ignored) {
            // released meanwhile
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
    }

    void release() {
        controls.hide();
        try {
            player.release();
        } catch (Exception ignored) {
            // released already
        }
        prepared = false;
    }

    // the controls' questions ------------------------------------------------------------------------------
    @Override
    public void start() {
        if (prepared) {
            player.start();
        }
    }

    @Override
    public void pause() {
        if (prepared && player.isPlaying()) {
            player.pause();
        }
    }

    @Override
    public int getDuration() {
        return prepared ? player.getDuration() : 0;
    }

    @Override
    public int getCurrentPosition() {
        try {
            return prepared ? player.getCurrentPosition() : 0;
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    /**
     * To the exact moment, not the keyframe before it: the laptop's clips (Sentinel's above all) often hold a
     * single keyframe, at the start, so a tap ten seconds in went back to the start (Bastien, 27/12/2026).
     */
    @Override
    public void seekTo(int pos) {
        if (prepared) {
            player.seekTo(pos, MediaPlayer.SEEK_CLOSEST);
        }
    }

    @Override
    public boolean isPlaying() {
        try {
            return prepared && player.isPlaying();
        } catch (IllegalStateException e) {
            return false;
        }
    }

    @Override
    public int getBufferPercentage() {
        return 100;
    }

    @Override
    public boolean canPause() {
        return true;
    }

    @Override
    public boolean canSeekBackward() {
        return true;
    }

    @Override
    public boolean canSeekForward() {
        return true;
    }

    @Override
    public int getAudioSessionId() {
        return player.getAudioSessionId();
    }

}
