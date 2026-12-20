package dev.agentorbs.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Right after an update installed: installing closed the app, so the link to
 * the computer starts again at once (notifications, floating orbs), and a
 * notification says the update is in, to open the app again with a tap.
 */
public class UpdatedReceiver extends BroadcastReceiver {
    static final String CHANNEL = "updated"; // no badge on the app's icon: only an unread chat counts
    static final int ID = 3;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            return;
        }
        WatchService.start(context);
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        nm.deleteNotificationChannel("updates"); // before 0.55: its notification counted on the badge
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_DEFAULT);
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
        String name = ((OrbsApp) context.getApplicationContext()).version().split(" ")[0];
        PendingIntent open = PendingIntent.getActivity(context, 11, new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(ID, new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Orbs updated to " + name)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build());
    }
}
