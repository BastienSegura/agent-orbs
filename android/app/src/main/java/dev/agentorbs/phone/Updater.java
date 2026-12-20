package dev.agentorbs.phone;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import java.io.File;
import java.io.FileOutputStream;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.OutputStream;

/**
 * Updating the app from the computer: the orb app says which version it
 * serves (GET /api/orbs, "app"); "Update" downloads it from /orbs.apk and
 * hands it to Android's installer, which asks once to confirm.
 */
final class Updater {
    // One install at a time: a tap within GRACE_MS of the last one waits for it (a second install used
    // to make Android ask to confirm). After that, a tap means it got stuck: it is dropped and started
    // again, rather than ignoring taps for two minutes (19/12/2026, a screen recording of exactly that).
    private static volatile long committedAt;
    static volatile int currentSession = -1; // the install the last tap started: only its failure is worth a word
    private static final long GRACE_MS = 15_000;
    static volatile Intent pendingConfirm; // Android's "Update?" screen, if it couldn't show by itself

    /** The install failed or was refused: Update works again. */
    static void installEnded() {
        committedAt = 0;
        pendingConfirm = null;
    }

    /**
     * Drops every install of Orbs left waiting in Android. A waiting install holds the version that was
     * current when it was tapped, and Android may still finish it much later: that is how 0.41 became
     * 0.38 and 0.42 became 0.40 (19/12/2026), and 0.26 became 0.20 the day before. How many it dropped.
     */
    static int dropWaiting(android.content.Context c) {
        int dropped = 0;
        try {
            PackageInstaller installer = c.getPackageManager().getPackageInstaller();
            for (PackageInstaller.SessionInfo s : installer.getMySessions()) {
                try {
                    installer.abandonSession(s.getSessionId());
                    dropped++;
                } catch (Exception ignored) {
                    // already finishing: nothing to do
                }
            }
        } catch (Exception ignored) {
            // no installer: nothing waits
        }
        return dropped;
    }

    private Updater() {
    }

    static long installed(Activity a) {
        try {
            PackageInfo info = a.getPackageManager().getPackageInfo(a.getPackageName(), 0);
            return info.getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    /** The newer version's name ("0.3"), or null when this one is the latest. */
    static String newer(Activity a, JSONObject reply) {
        JSONObject app = reply.optJSONObject("app");
        if (app == null || app.optLong("version") <= installed(a)) {
            return null;
        }
        String name = app.optString("name");
        return name.isEmpty() ? "a new version" : name;
    }

    /** The version inside a downloaded app, or 0 if it can't be read. */
    private static long versionOf(Activity a, byte[] apk) {
        File file = new File(a.getCacheDir(), "update.apk");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(apk);
        } catch (Exception e) {
            return 0;
        }
        PackageInfo info = a.getPackageManager().getPackageArchiveInfo(file.getPath(), 0);
        file.delete();
        return info == null ? 0 : info.getLongVersionCode();
    }

    static void update(Activity a) {
        if (!a.getPackageManager().canRequestPackageInstalls()) { // once: allow Orbs to install its updates
            Toast.makeText(a, "Allow Orbs to install updates, then tap Update again", Toast.LENGTH_LONG).show();
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + a.getPackageName())));
            return;
        }
        Intent confirm = pendingConfirm;
        if (confirm != null) { // Android's "Update?" couldn't show while Orbs was behind: it shows now
            pendingConfirm = null;
            a.startActivity(confirm);
            return;
        }
        if (System.currentTimeMillis() - committedAt < GRACE_MS) {
            Toast.makeText(a, "Updating…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Audio.recordingNow() != null || Audio.sendingNow()) { // installing closes the app: the message would be lost
            Toast.makeText(a, Audio.sendingNow() ? "Wait for your voice message to go" : "Send or cancel your voice message first",
                    Toast.LENGTH_LONG).show();
            return;
        }
        committedAt = System.currentTimeMillis();
        Toast.makeText(a, "Updating…", Toast.LENGTH_SHORT).show();
        Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String problem = null;
            try {
                Api.Reply reply = Api.call(a, "GET", "/orbs.apk", null, null, 120_000);
                if (reply.status != 200) {
                    throw new IllegalStateException("HTTP " + reply.status);
                }
                long offered = versionOf(a, reply.body); // never an older or the same version
                if (offered <= installed(a)) {
                    installEnded();
                    long mine = installed(a);
                    ui.post(() -> Toast.makeText(a, offered <= 0 ? "The download was damaged: try again"
                            : "Already up to date (version " + mine + ")", Toast.LENGTH_LONG).show());
                    return;
                }
                PackageInstaller installer = a.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params =
                        new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(a.getPackageName());
                if (android.os.Build.VERSION.SDK_INT >= 31) { // the app updating itself: one tap, no "Update?" from Android
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                }
                int dropped = dropWaiting(a); // only this one goes through: no older version later
                OrbsApp.report(a, "update: tapped on version " + installed(a) + ", installing version " + offered
                        + (dropped > 0 ? " (" + dropped + " earlier install(s) left waiting dropped)" : ""));
                int id = installer.createSession(params);
                currentSession = id;
                try (PackageInstaller.Session session = installer.openSession(id)) {
                    try (OutputStream out = session.openWrite("orbs.apk", 0, reply.body.length)) {
                        out.write(reply.body);
                        session.fsync(out);
                    }
                    if (Audio.recordingNow() != null || Audio.sendingNow()) {
                        session.abandon(); // you started talking during the download: tap Update again after
                        throw new Exception("a voice message is under way");
                    }
                    Intent done = new Intent(a, UpdateReceiver.class);
                    PendingIntent result = PendingIntent.getBroadcast(a, id, done,
                            PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                    session.commit(result.getIntentSender());
                }
                committedAt = System.currentTimeMillis();
            } catch (Exception e) {
                problem = e.getMessage();
                installEnded();
            }
            if (problem != null) {
                ui.post(() -> { // the installer can't: the browser downloads it instead
                    Toast.makeText(a, "Opening the download in the browser", Toast.LENGTH_LONG).show();
                    a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Api.base(a) + "/orbs.apk")));
                });
            }
        }, "orb-update").start();
    }
}
