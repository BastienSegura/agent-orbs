package dev.agentorbs.phone;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The app as a whole. If it ever crashes, what went wrong is kept on the
 * phone and sent to the computer's orb app at the next start (its logs,
 * phone-crashes.log), so a crash can be understood and fixed. Each start
 * also tells the computer (logs, phone.log) its version and why Android
 * stopped the app before (an update, the system, a crash), and says so on
 * screen when the version changed.
 */
public class OrbsApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        File report = new File(getFilesDir(), "crash.txt");
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try (FileOutputStream out = new FileOutputStream(report)) {
                StringWriter trace = new StringWriter();
                error.printStackTrace(new PrintWriter(trace));
                String text = "Orbs " + version() + " on " + Build.MANUFACTURER + " " + Build.MODEL
                        + ", Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")\n"
                        + "thread " + thread.getName() + "\n" + trace;
                out.write(text.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
                // nothing more can be done
            }
            if (previous != null) {
                previous.uncaughtException(thread, error);
            }
        });
        // an install left waiting from before would put an older version over this one later: dropped
        int dropped = Updater.dropWaiting(this);
        if (dropped > 0) {
            report(this, "update: " + dropped + " install(s) left waiting from before dropped at start");
        }
        if (report.exists()) {
            new Thread(() -> {
                try {
                    byte[] text = Files.readAllBytes(report.toPath());
                    Api.Reply reply = Api.call(this, "POST", "/api/crash", text, "text/plain; charset=utf-8", 20_000);
                    if (reply.status == 200) {
                        report.delete();
                    }
                } catch (Exception ignored) {
                    // sent at a later start
                }
            }, "orb-crash-report").start();
        }
        reportStart();
    }

    /** When the app was first installed, when this version was, and by which app. */
    private String installedBy() {
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            SimpleDateFormat at = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
            String by = "";
            if (Build.VERSION.SDK_INT >= 30) {
                android.content.pm.InstallSourceInfo source = getPackageManager().getInstallSourceInfo(getPackageName());
                by = " by " + source.getInstallingPackageName() + " (asked by " + source.getInitiatingPackageName() + ")";
            }
            return "\ninstalled first " + at.format(new Date(info.firstInstallTime)) + ", this version "
                    + at.format(new Date(info.lastUpdateTime)) + by;
        } catch (Exception e) {
            return "";
        }
    }

    private void reportStart() {
        SharedPreferences prefs = Api.prefs(this);
        long code = versionCode();
        long before = prefs.getLong("last-version", 0);
        if (before != 0 && before != code) {
            String name = version().split(" ")[0];
            if (before > code) { // an update says so in its notification; going back is worth a word
                Toast.makeText(this, "Orbs went back to " + name, Toast.LENGTH_LONG).show();
            }
        }
        prefs.edit().putLong("last-version", code).apply();
        if (Api.base(this).isEmpty()) {
            return;
        }
        StringBuilder text = new StringBuilder("started " + version() + " on " + Build.MANUFACTURER + " " + Build.MODEL
                + ", Android " + Build.VERSION.RELEASE);
        if (before != 0 && before != code) {
            text.append(", was version ").append(before);
        }
        if (before != code) { // who installed this version, and when: to learn how a phone can go back
            text.append(installedBy());
        }
        long seen = prefs.getLong("exits-seen", 0);
        long newest = seen;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                List<ApplicationExitInfo> exits = getSystemService(ActivityManager.class)
                        .getHistoricalProcessExitReasons(null, 0, 10);
                SimpleDateFormat at = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
                for (int i = exits.size() - 1; i >= 0; i--) { // oldest first
                    ApplicationExitInfo e = exits.get(i);
                    if (e.getTimestamp() <= seen) {
                        continue;
                    }
                    newest = Math.max(newest, e.getTimestamp());
                    text.append("\nstopped ").append(at.format(new Date(e.getTimestamp())))
                            .append(": ").append(reason(e.getReason()))
                            .append(e.getDescription() == null ? "" : " (" + e.getDescription() + ")")
                            .append(", ").append(e.getImportance() <= 125 ? "in use" : "in the background");
                }
            } catch (Exception ignored) {
                // not told: the start alone is reported
            }
        }
        byte[] body = text.toString().getBytes(StandardCharsets.UTF_8);
        long mark = newest;
        new Thread(() -> {
            try {
                if (Api.call(this, "POST", "/api/phone-log", body, "text/plain; charset=utf-8", 20_000).status == 200) {
                    prefs.edit().putLong("exits-seen", mark).apply();
                }
            } catch (Exception ignored) {
                // told at a later start
            }
        }, "orb-phone-log").start();
    }

    /** A line for the computer's phone.log (how an update went, …), sent in the background. */
    static void report(android.content.Context c, String line) {
        if (Api.base(c).isEmpty()) {
            return;
        }
        byte[] body = line.getBytes(StandardCharsets.UTF_8);
        new Thread(() -> {
            try {
                Api.call(c, "POST", "/api/phone-log", body, "text/plain; charset=utf-8", 20_000);
            } catch (Exception ignored) {
                // a note for later, not needed to work
            }
        }, "orb-report").start();
    }

    private static String reason(int code) {
        String[] names = {"unknown", "exited by itself", "signalled", "low memory", "crash", "native crash",
                "not responding", "failed to start", "permission changed", "too many resources",
                "user requested", "user stopped", "dependency died", "other", "frozen",
                "package state changed", "package updated"};
        return code >= 0 && code < names.length ? names[code] : "reason " + code;
    }

    long versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    /** "0.8 (version 8)". */
    String version() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName + " (version " + info.getLongVersionCode() + ")";
        } catch (Exception e) {
            return "?";
        }
    }
}
