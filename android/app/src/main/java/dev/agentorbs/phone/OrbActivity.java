package dev.agentorbs.phone;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One orb: its answer to read or hear, and three ways to answer it. */
public class OrbActivity extends Activity {
    static final String EXTRA_ID = "orb";
    private static final int RATE = 16_000; // what the computer's speech model reads
    private static final int PICK_PHOTO = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private String id;
    private Orb orb;
    private boolean resumed;
    private int chain;

    private OrbView orbView;
    private TextView title, state, summary, listen, rec, cancel, hint;
    private ImageButton mic;
    private ProgressBar level;
    private EditText text;

    private MediaPlayer player;
    private boolean fetching;

    private AudioRecord recorder;
    private Thread recThread;
    private volatile boolean recording;
    private volatile int recLevel;
    private ByteArrayOutputStream pcm;
    private long recStarted;
    private boolean sending;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_orb);
        id = getIntent().getStringExtra(EXTRA_ID);
        orbView = findViewById(R.id.orb);
        title = findViewById(R.id.title);
        state = findViewById(R.id.state);
        summary = findViewById(R.id.summary);
        listen = findViewById(R.id.listen);
        mic = findViewById(R.id.mic);
        rec = findViewById(R.id.rec);
        cancel = findViewById(R.id.cancel);
        level = findViewById(R.id.level);
        hint = findViewById(R.id.hint);
        text = findViewById(R.id.text);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        listen.setOnClickListener(v -> listen());
        mic.setOnClickListener(v -> {
            if (sending) {
                return;
            }
            if (recording) {
                stopRec(true);
            } else {
                startRec();
            }
        });
        cancel.setOnClickListener(v -> stopRec(false));
        findViewById(R.id.send).setOnClickListener(v -> sendText());
        findViewById(R.id.photo).setOnClickListener(v -> startActivityForResult(
                new Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), PICK_PHOTO));

        text.setText(Api.prefs(this).getString("draft-" + id, ""));
        text.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                Api.prefs(OrbActivity.this).edit().putString("draft-" + id, s.toString()).apply();
            }
        });
        NotificationManager notes = getSystemService(NotificationManager.class);
        if (notes != null) {
            notes.cancel(WatchService.notificationId(id)); // seen: its notification goes
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        poll(++chain);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (recording) {
            stopRec(false);
        }
        stopPlayer();
        io.shutdownNow();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    // the orb's state, every two seconds while the screen shows it -------------
    private void poll(int mine) {
        if (!resumed || mine != chain) {
            return;
        }
        io.execute(() -> {
            try {
                List<Orb> orbs = Orb.parse(Api.orbs(this, null).getJSONArray("orbs"));
                Orb found = Orb.find(orbs, id);
                ui.post(() -> show(found));
            } catch (Exception e) {
                ui.post(() -> state.setText("The laptop can't be reached"));
            }
            ui.postDelayed(() -> poll(mine), 2000);
        });
    }

    private void show(Orb found) {
        if (found == null) {
            state.setText("This orb is gone");
            return;
        }
        orb = found;
        orbView.setOrb(found);
        title.setText(found.title);
        String line = found.stateLine();
        state.setText(line.isEmpty() ? "Ready" : line);
        if (!summary.getText().toString().equals(found.summary)) {
            summary.setText(found.summary.isEmpty() ? "No answer yet." : found.summary);
        }
        listen.setEnabled(!found.summary.isEmpty());
        listen.setAlpha(found.summary.isEmpty() ? 0.45f : 1f);
        hint.setText(found.notes ? "It is working: what you send waits as a note for your next prompt." : "");
    }

    // listening: the computer makes the voice if it hasn't yet ------------------
    private void listen() {
        if (player != null) {
            stopPlayer();
            return;
        }
        if (fetching) {
            return;
        }
        fetching = true;
        listen.setText("Preparing the voice…");
        io.execute(() -> {
            String problem = null;
            File wav = new File(getCacheDir(), "answer.wav");
            try {
                for (int i = 0; ; i++) {
                    Api.Reply reply = Api.call(this, "GET", "/api/orbs/" + Api.enc(id) + "/audio", null, null, 30_000);
                    if (reply.status == 200) {
                        try (FileOutputStream out = new FileOutputStream(wav)) {
                            out.write(reply.body);
                        }
                        break;
                    }
                    if (reply.status != 202 || i >= 90) {
                        problem = "Nothing to play yet";
                        break;
                    }
                    Thread.sleep(1000);
                }
            } catch (Exception e) {
                problem = "The laptop can't be reached";
            }
            String failed = problem;
            ui.post(() -> {
                fetching = false;
                if (failed != null) {
                    listen.setText("▶  Listen");
                    toast(failed);
                } else {
                    play(wav);
                }
            });
        });
    }

    private void play(File wav) {
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setDataSource(wav.getPath());
            player.setOnCompletionListener(p -> stopPlayer());
            player.prepare();
            player.start();
            listen.setText("■  Stop");
        } catch (Exception e) {
            stopPlayer();
            toast("Could not play it");
        }
    }

    private void stopPlayer() {
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
                // already gone
            }
            player = null;
        }
        listen.setText("▶  Listen");
    }

    // talking: tap to start, tap again to send ----------------------------------
    private void startRec() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            return;
        }
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
            recorder.startRecording();
        } catch (Exception e) {
            toast("The microphone can't be used");
            return;
        }
        stopPlayer();
        pcm = new ByteArrayOutputStream();
        recording = true;
        recStarted = SystemClock.elapsedRealtime();
        AudioRecord source = recorder;
        ByteArrayOutputStream sink = pcm;
        recThread = new Thread(() -> {
            byte[] buffer = new byte[3200];
            while (recording) {
                int n = source.read(buffer, 0, buffer.length);
                if (n > 0) {
                    synchronized (sink) {
                        sink.write(buffer, 0, n);
                    }
                    long sum = 0;
                    for (int i = 0; i + 1 < n; i += 8) {
                        int sample = (short) ((buffer[i] & 0xFF) | (buffer[i + 1] << 8));
                        sum += (long) sample * sample;
                    }
                    double rms = Math.sqrt(sum / Math.max(1.0, n / 8.0)) / 32768.0;
                    recLevel = (int) Math.min(100, rms * 400);
                }
            }
        }, "orb-mic");
        recThread.start();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mic.setBackgroundResource(R.drawable.bg_mic_on);
        level.setVisibility(View.VISIBLE);
        cancel.setVisibility(View.VISIBLE);
        tick();
    }

    private void tick() {
        if (!recording) {
            return;
        }
        long s = (SystemClock.elapsedRealtime() - recStarted) / 1000;
        rec.setText(String.format(Locale.ROOT, "%d:%02d · tap to send", s / 60, s % 60));
        level.setProgress(recLevel);
        ui.postDelayed(this::tick, 200);
    }

    private void stopRec(boolean send) {
        if (!recording) {
            return;
        }
        recording = false;
        try {
            recThread.join(500);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        try {
            recorder.stop();
        } catch (Exception ignored) {
            // stopped already
        }
        recorder.release();
        recorder = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mic.setBackgroundResource(R.drawable.bg_mic);
        level.setVisibility(View.GONE);
        cancel.setVisibility(View.GONE);
        rec.setText("Tap to talk");
        if (!send) {
            toast("Cancelled");
            return;
        }
        byte[] audio;
        synchronized (pcm) {
            audio = pcm.toByteArray();
        }
        if (audio.length < RATE * 2 * 0.4) {
            toast("Too short: nothing sent");
            return;
        }
        sending = true;
        mic.setAlpha(0.5f);
        rec.setText("Reading it on the laptop…");
        io.execute(() -> {
            String message;
            try {
                JSONObject reply = Api.post(this, "/api/orbs/" + Api.enc(id) + "/say", audio,
                        "application/octet-stream", 180_000);
                String said = reply.optString("text");
                message = Api.describe(reply) + (said.isEmpty() ? "" : ": “" + said + "”");
            } catch (Exception e) {
                message = "Not sent: the laptop can't be reached";
            }
            String shown = message;
            ui.post(() -> {
                sending = false;
                mic.setAlpha(1f);
                rec.setText("Tap to talk");
                toast(shown);
            });
        });
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == 2 && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            startRec();
        }
    }

    // typing ---------------------------------------------------------------------
    private void sendText() {
        String message = text.getText().toString().trim();
        if (message.isEmpty()) {
            return;
        }
        io.execute(() -> {
            String shown;
            boolean done = false;
            try {
                byte[] body = new JSONObject().put("text", message).toString().getBytes(StandardCharsets.UTF_8);
                JSONObject reply = Api.post(this, "/api/orbs/" + Api.enc(id) + "/text", body, "application/json", 30_000);
                shown = Api.describe(reply);
                done = "sent".equals(reply.optString("result")) || "note".equals(reply.optString("result"));
            } catch (Exception e) {
                shown = "Not sent: the laptop can't be reached";
            }
            String toastText = shown;
            boolean clear = done;
            ui.post(() -> {
                toast(toastText);
                if (clear) {
                    text.setText("");
                }
            });
        });
    }

    // a photo: it waits for the next prompt, like a file dropped on the orb -------
    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PICK_PHOTO || result != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        String type = getContentResolver().getType(uri);
        io.execute(() -> {
            String shown;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                byte[] image = Api.readAll(in);
                JSONObject reply = Api.post(this, "/api/orbs/" + Api.enc(id) + "/photo", image,
                        type == null ? "image/jpeg" : type, 60_000);
                shown = "attached".equals(reply.optString("result"))
                        ? "Photo attached: it goes with your next prompt" : "This session can't take photos";
            } catch (Exception e) {
                shown = "Not sent: the laptop can't be reached";
            }
            String toastText = shown;
            ui.post(() -> toast(toastText));
        });
    }
}
