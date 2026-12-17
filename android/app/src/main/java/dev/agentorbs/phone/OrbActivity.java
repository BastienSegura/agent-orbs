package dev.agentorbs.phone;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One orb, opened with a double tap or a notification: its whole answer, and typing or a photo. */
public class OrbActivity extends Activity implements Audio.Listener {
    static final String EXTRA_ID = "orb";
    private static final int PICK_PHOTO = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Audio audio;
    private String id;
    private boolean resumed;
    private int chain;

    private OrbView orbView;
    private TextView title, state, summary, listen, rec, cancel, hint;
    private ImageButton mic;
    private ProgressBar level;
    private EditText text;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_orb);
        audio = new Audio(this, this);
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
        listen.setOnClickListener(v -> audio.play(id));
        mic.setOnClickListener(v -> {
            if (audio.recording() != null) {
                audio.stopRecord(true);
            } else if (audio.sending() == null) {
                audio.startRecord(id);
            }
        });
        cancel.setOnClickListener(v -> audio.stopRecord(false));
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
        tick();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        if (audio.recording() != null) {
            audio.stopRecord(true);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        audio.release();
        io.shutdownNow();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        audio.onPermission(code, results);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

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
        orbView.setOrb(found);
        title.setText(found.title);
        String line = found.stateLine();
        state.setText(line.isEmpty() ? "Ready" : line);
        String words = found.summary.isEmpty() ? "No answer yet." : found.summary;
        if (!summary.getText().toString().equals(words)) {
            summary.setText(words);
        }
        listen.setEnabled(!found.summary.isEmpty());
        listen.setAlpha(found.summary.isEmpty() ? 0.45f : 1f);
        hint.setText(found.notes ? "It is working: what you send waits as a note for your next prompt." : "");
    }

    private void tick() {
        if (!resumed) {
            return;
        }
        boolean talking = id.equals(audio.recording());
        orbView.setLive(id.equals(audio.playing()), talking,
                id.equals(audio.sending()) || id.equals(audio.fetching()), talking ? audio.level() : 0);
        if (talking) {
            long s = audio.elapsedMs() / 1000;
            rec.setText(String.format(Locale.ROOT, "%d:%02d · tap to send", s / 60, s % 60));
            level.setProgress(audio.level());
        }
        ui.postDelayed(this::tick, 120);
    }

    @Override
    public void onPlay(String orbId, String what) {
        switch (what) {
            case "preparing":
                listen.setText("Preparing the voice…");
                break;
            case "playing":
                listen.setText("■  Stop");
                break;
            case "stopped":
                listen.setText("▶  Listen");
                break;
            default:
                listen.setText("▶  Listen");
                toast(what);
        }
    }

    @Override
    public void onRecord(String orbId, boolean on) {
        mic.setBackgroundResource(on ? R.drawable.bg_mic_on : R.drawable.bg_mic);
        level.setVisibility(on ? View.VISIBLE : View.GONE);
        cancel.setVisibility(on ? View.VISIBLE : View.GONE);
        rec.setText(on ? "0:00 · tap to send" : "Reading it on the laptop…");
        mic.setAlpha(on ? 1f : 0.5f);
    }

    @Override
    public void onSent(String orbId, String message, String words) {
        mic.setAlpha(1f);
        rec.setText("Tap to talk");
        toast(message + (words == null || words.isEmpty() ? "" : ": “" + words + "”"));
    }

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
