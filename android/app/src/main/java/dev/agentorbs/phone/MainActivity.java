package dev.agentorbs.phone;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Every orb on the computer, the most recently active first. */
public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Adapter adapter = new Adapter();
    private TextView status;
    private boolean resumed;
    private String shownSig = "";
    private int chain; // one polling loop at a time

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.activity_main);
        status = findViewById(R.id.status);
        ListView list = findViewById(R.id.list);
        list.setAdapter(adapter);
        list.setEmptyView(findViewById(R.id.empty));
        list.setOnItemClickListener((parent, view, position, id) -> {
            Orb orb = adapter.orbs.get(position);
            startActivity(new Intent(this, OrbActivity.class).putExtra(OrbActivity.EXTRA_ID, orb.id));
        });
        findViewById(R.id.settings).setOnClickListener(v -> settings());
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        if (Api.base(this).isEmpty()) {
            settings();
        } else {
            WatchService.start(this);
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
        io.shutdownNow();
    }

    private void poll(int mine) {
        if (!resumed || mine != chain || Api.base(this).isEmpty()) {
            return;
        }
        io.execute(() -> {
            try {
                JSONObject reply = Api.orbs(this, null);
                List<Orb> orbs = Orb.parse(reply.getJSONArray("orbs"));
                String sig = reply.optString("sig", "");
                if (sig.isEmpty()) {
                    sig = reply.getJSONArray("orbs").toString(); // an older orb app: compare the list itself
                }
                String seen = sig;
                ui.post(() -> {
                    status.setText("connected");
                    if (!seen.equals(shownSig)) { // redrawn only when something changed
                        shownSig = seen;
                        adapter.set(orbs);
                    }
                });
            } catch (Exception e) {
                ui.post(() -> status.setText("laptop unreachable"));
            }
            ui.postDelayed(() -> poll(mine), 2000);
        });
    }

    /** The computer's address, and the battery setting the notifications need. */
    private void settings() {
        EditText address = new EditText(this);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String base = Api.base(this);
        address.setText(base.isEmpty() ? "https://" : base);
        address.setSelection(address.getText().length());
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle("The computer's address")
                .setMessage("Its Tailscale address, like https://laptop.tail1234.ts.net")
                .setView(address)
                .setPositiveButton("Save", (d, w) -> {
                    Api.setBase(this, address.getText().toString());
                    shownSig = "";
                    WatchService.start(this);
                    poll(++chain);
                });
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null && !power.isIgnoringBatteryOptimizations(getPackageName())) {
            dialog.setNeutralButton("Notifications in the background", (d, w) -> startActivity(
                    new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()))));
        }
        dialog.show();
    }

    private final class Adapter extends BaseAdapter {
        List<Orb> orbs = new ArrayList<>();

        void set(List<Orb> orbs) {
            this.orbs = orbs;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return orbs.size();
        }

        @Override
        public Object getItem(int position) {
            return orbs.get(position);
        }

        @Override
        public long getItemId(int position) {
            return orbs.get(position).id.hashCode();
        }

        @Override
        public View getView(int position, View row, ViewGroup parent) {
            if (row == null) {
                row = getLayoutInflater().inflate(R.layout.row_orb, parent, false);
            }
            Orb orb = orbs.get(position);
            ((OrbView) row.findViewById(R.id.orb)).setOrb(orb);
            ((TextView) row.findViewById(R.id.title)).setText(orb.title);
            TextView state = row.findViewById(R.id.state);
            state.setText(orb.stateLine());
            state.setVisibility(orb.stateLine().isEmpty() ? View.GONE : View.VISIBLE);
            state.setTextColor("new".equals(orb.state) ? orb.colors[2] : getColor(R.color.soft));
            TextView summary = row.findViewById(R.id.summary);
            String text = "working".equals(orb.state) ? orb.lastPrompt : orb.summary;
            summary.setText(text);
            summary.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
            return row;
        }
    }
}
