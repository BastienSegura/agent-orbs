package dev.agentorbs.phone;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A new orb, started from the phone: a new session in the Claude app on the laptop, in one of the
 * folders the orbs worked in, with an optional name and first message. The laptop starts it through
 * an awake orb (waking one if none is); it gives itself an orb and shows in the list once it has
 * answered.
 */
public class NewOrbActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<String> folders = new ArrayList<>();
    private final List<TextView> checks = new ArrayList<>();
    private LinearLayout folderCard;
    private EditText name, message;
    private TextView start, status;
    private int chosen;
    private boolean starting;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Look.apply(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(themed(R.attr.oBg));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), 0, dp(16), dp(32));
        scroll.addView(page);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, dp(10), 0, dp(4));
        TextView back = text("‹", 30, R.attr.oSoft);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(40), dp(48));
        backLp.setMarginStart(-dp(8));
        bar.addView(back, backLp);
        TextView title = text("New orb", 28, R.attr.oText);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(title);
        page.addView(bar);
        TextView intro = text("A new session in the Claude app on your laptop, with its own orb. "
                + "Its chat shows here once it has answered.", 14, R.attr.oSoft);
        intro.setPadding(dp(4), dp(4), dp(4), 0);
        page.addView(intro);

        page.addView(section("Folder"));
        folderCard = card();
        TextView loading = text("Asking the laptop…", 15, R.attr.oFaint);
        loading.setPadding(dp(16), dp(18), dp(16), dp(18));
        folderCard.addView(loading);
        page.addView(folderCard);

        page.addView(section("Name"));
        name = field("Optional: how its orb is called", false);
        page.addView(name);

        page.addView(section("First message"));
        message = field("Optional: what it should do", true);
        page.addView(message);

        start = text("Start", 17, R.attr.oText);
        start.setTypeface(Typeface.DEFAULT_BOLD);
        start.setTextColor(0xFFFFFFFF);
        start.setGravity(Gravity.CENTER);
        GradientDrawable button = new GradientDrawable();
        button.setColor(Look.accent(this));
        button.setCornerRadius(dp(14));
        start.setBackground(button);
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        startLp.topMargin = dp(24);
        page.addView(start, startLp);
        start.setOnClickListener(v -> start());
        status = text("", 14, R.attr.oSoft);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(8), dp(12), dp(8), 0);
        page.addView(status);

        setContentView(scroll);
        loadFolders();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    private void loadFolders() {
        Tasks.run(io, () -> {
            List<String> found = new ArrayList<>();
            String problem = null;
            try {
                Api.Reply reply = Api.call(this, "GET", "/api/folders", null, null, 20_000);
                if (reply.status == 404) {
                    problem = "The orb app on the laptop is too old for this: update it there first.";
                } else {
                    JSONArray list = reply.json().optJSONArray("folders");
                    for (int i = 0; list != null && i < list.length(); i++) {
                        JSONObject f = list.optJSONObject(i);
                        if (f != null && !f.optString("path").isEmpty()) {
                            found.add(f.optString("path"));
                        }
                    }
                }
            } catch (Exception e) {
                problem = "The laptop can't be reached.";
            }
            String said = problem;
            ui.post(() -> showFolders(found, said));
        });
    }

    private void showFolders(List<String> found, String problem) {
        if (isDestroyed()) {
            return;
        }
        folders.clear();
        folders.addAll(found);
        checks.clear();
        folderCard.removeAllViews();
        if (problem != null || found.isEmpty()) {
            TextView t = text(problem != null ? problem : "No folder known yet: start a session on the laptop first.",
                    15, R.attr.oFaint);
            t.setPadding(dp(16), dp(18), dp(16), dp(18));
            folderCard.addView(t);
            return;
        }
        for (int i = 0; i < found.size(); i++) {
            String path = found.get(i);
            int index = i;
            TextView check = text(i == chosen ? "✓" : "", 18, R.attr.oAccent);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            checks.add(check);
            String shortName = path.replaceAll("[\\\\/]+$", "");
            shortName = shortName.substring(Math.max(shortName.lastIndexOf('\\'), shortName.lastIndexOf('/')) + 1);
            View row = row(shortName.isEmpty() ? path : shortName, path, check);
            row.setOnClickListener(v -> {
                chosen = index;
                for (int k = 0; k < checks.size(); k++) {
                    checks.get(k).setText(k == chosen ? "✓" : "");
                }
            });
            if (folderCard.getChildCount() > 0) {
                View line = new View(this);
                line.setBackgroundColor(themed(R.attr.oPanel2));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        Math.max(1, dp(1) / 2));
                lp.setMarginStart(dp(16));
                folderCard.addView(line, lp);
            }
            folderCard.addView(row);
        }
    }

    private void start() {
        if (starting) {
            return;
        }
        if (folders.isEmpty()) {
            Toast.makeText(this, "Pick a folder first", Toast.LENGTH_SHORT).show();
            return;
        }
        starting = true;
        start.setAlpha(0.5f);
        status.setText("Starting it on the laptop…");
        String folder = folders.get(Math.min(chosen, folders.size() - 1));
        String orbName = name.getText().toString().trim();
        String first = message.getText().toString().trim();
        Tasks.run(io, () -> {
            String result;
            String error = "";
            try {
                byte[] body = new JSONObject().put("folder", folder).put("name", orbName).put("text", first)
                        .toString().getBytes(StandardCharsets.UTF_8);
                JSONObject reply = Api.post(this, "/api/orbs/new", body, "application/json", 120_000);
                result = reply.optString("result");
                error = reply.optString("error");
            } catch (Exception e) {
                result = "unreachable";
            }
            String outcome = result;
            String why = error;
            ui.post(() -> done(outcome, why));
        });
    }

    private void done(String result, String error) {
        if (isDestroyed()) {
            return;
        }
        starting = false;
        start.setAlpha(1f);
        switch (result) {
            case "started":
            case "pending":
                Toast.makeText(this, "Started on the laptop: its chat shows here once it has answered",
                        Toast.LENGTH_LONG).show();
                finish();
                return;
            case "no host":
                status.setText("No session on the laptop can start it: open one with an orb in the Claude app, then try again.");
                return;
            case "cannot wake":
                status.setText("A sleeping orb had to be woken to start it, and it couldn't be.");
                return;
            case "no folder":
                status.setText("That folder isn't on the laptop any more.");
                return;
            case "failed":
                status.setText("The Claude app didn't start it" + (error.isEmpty() ? "." : ": " + error));
                return;
            case "unreachable":
                status.setText("The laptop can't be reached.");
                return;
            default:
                status.setText("It didn't start (" + result + ").");
        }
    }

    private EditText field(String hint, boolean multi) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(16);
        e.setTextColor(themed(R.attr.oText));
        e.setHintTextColor(themed(R.attr.oFaint));
        e.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(themed(R.attr.oPanel));
        bg.setCornerRadius(dp(14));
        e.setBackground(bg);
        if (multi) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setMinLines(4);
            e.setGravity(Gravity.TOP | Gravity.START);
        } else {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setSingleLine(true);
        }
        return e;
    }

    private View row(String title, String hint, View end) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(62));
        row.setPadding(dp(16), dp(10), dp(16), dp(10));
        row.setBackgroundResource(R.drawable.bg_row_flat);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(text(title, 16, R.attr.oText));
        TextView sub = text(hint, 12, R.attr.oFaint);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.START);
        words.addView(sub);
        row.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(12));
        row.addView(end, lp);
        return row;
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private int themed(int attr) {
        return Look.color(this, attr);
    }

    private TextView text(String s, float sp, int colorAttr) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(themed(colorAttr));
        return t;
    }

    private TextView section(String label) {
        TextView t = text(label.toUpperCase(java.util.Locale.ROOT), 13, R.attr.oFaint);
        t.setLetterSpacing(0.06f);
        t.setPadding(dp(4), dp(22), 0, dp(6));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackgroundResource(R.drawable.bg_card);
        c.setClipToOutline(true);
        return c;
    }
}
