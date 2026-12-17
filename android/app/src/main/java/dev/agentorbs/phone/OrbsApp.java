package dev.agentorbs.phone;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The app as a whole. If it ever crashes, what went wrong is kept on the
 * phone and sent to the computer's orb app at the next start (its logs,
 * phone-crashes.log), so a crash can be understood and fixed.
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
