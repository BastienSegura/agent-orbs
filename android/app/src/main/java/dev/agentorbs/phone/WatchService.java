package dev.agentorbs.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps one quiet link to the computer, over Tailscale only, and turns a new
 * answer (or a question) into a notification. The computer holds each request
 * until something changes, so the phone asks about twice a minute at most.
 * Android asks such a link to show a small notification of its own.
 */
public class WatchService extends Service {
    private static final String WATCH = "watch";
    private static final String ANSWERS = "answers";
    private static final int WATCH_ID = 1;

    private volatile boolean running;
    private Thread thread;

    static void start(Context c) {
        if (Api.base(c).isEmpty()) {
            return;
        }
        try {
            c.startForegroundService(new Intent(c, WatchService.class));
        } catch (Exception ignored) {
            // not allowed right now (the app in the background): the next launch starts it
        }
    }

    static int notificationId(String orbId) {
        return 1000 + (orbId.hashCode() & 0x7FFFFFF);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel watch = new NotificationChannel(WATCH, "Link to the computer", NotificationManager.IMPORTANCE_MIN);
        watch.setDescription("Shown while the app listens for new answers");
        watch.setShowBadge(false);
        NotificationChannel answers = new NotificationChannel(ANSWERS, "New answers", NotificationManager.IMPORTANCE_HIGH);
        answers.setDescription("An orb has a new answer or waits for you");
        nm.createNotificationChannel(watch);
        nm.createNotificationChannel(answers);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = watchNotification("Listening for your orbs");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(WATCH_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
        } else {
            startForeground(WATCH_ID, n);
        }
        if (thread == null) {
            running = true;
            thread = new Thread(this::loop, "orb-watch");
            thread.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void loop() {
        String sig = "";
        Map<String, String> last = null;
        long backoff = 2000;
        while (running) {
            try {
                JSONObject reply = Api.orbs(this, sig);
                sig = reply.optString("sig");
                List<Orb> orbs = Orb.parse(reply.getJSONArray("orbs"));
                Map<String, String> now = new HashMap<>();
                for (Orb orb : orbs) {
                    now.put(orb.id, orb.state);
                    String before = last == null ? null : last.get(orb.id);
                    if (last != null && orb.hasNews() && !orb.state.equals(before)) {
                        notifyOrb(orb);
                    } else if (!orb.hasNews() && ("new".equals(before) || "waiting".equals(before))) {
                        cancel(orb.id); // heard elsewhere: the notification goes
                    }
                }
                last = now;
                update(orbs.isEmpty() ? "No orbs right now" : "Listening for " + orbs.size()
                        + (orbs.size() == 1 ? " orb" : " orbs"));
                backoff = 2000;
                if (sig.isEmpty()) {
                    Thread.sleep(5000); // an orb app that can't hold the request: ask calmly
                }
            } catch (Exception e) {
                update("The laptop can't be reached; trying again");
                sig = "";
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException stop) {
                    return;
                }
                backoff = Math.min(backoff * 2, 60_000);
            }
        }
    }

    private Notification watchNotification(String text) {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, WATCH)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Orbs")
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    private void update(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(WATCH_ID, watchNotification(text));
        }
    }

    private void notifyOrb(Orb orb) {
        Intent open = new Intent(this, OrbActivity.class).putExtra(OrbActivity.EXTRA_ID, orb.id);
        PendingIntent tap = PendingIntent.getActivity(this, notificationId(orb.id), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String what = "waiting".equals(orb.state) ? "Waiting for you" : "New answer";
        String body = orb.summary.isEmpty() ? what : orb.summary;
        Notification n = new Notification.Builder(this, ANSWERS)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(orb.colors[1])
                .setContentTitle(orb.title + " · " + what)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(tap)
                .build();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(notificationId(orb.id), n);
        }
    }

    private void cancel(String orbId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.cancel(notificationId(orbId));
        }
    }
}
