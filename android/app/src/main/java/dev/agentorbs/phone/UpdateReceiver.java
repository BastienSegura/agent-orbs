package dev.agentorbs.phone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;

/** Android's installer reporting back: it wants a confirmation, or it is done. */
public class UpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        int session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        OrbsApp.report(context, "update: installer status " + status + (message == null ? "" : " (" + message + ")")
                + (status == PackageInstaller.STATUS_PENDING_USER_ACTION ? ": Android asks to confirm" : "")
                + ", session " + session);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : legacyIntent(intent);
            if (confirm != null) {
                // which screen asks (Android's installer, or another check), to learn why it still asks
                OrbsApp.report(context, "update: confirmation by " + (confirm.getComponent() != null
                        ? confirm.getComponent().flattenToShortString() : confirm.getAction()));
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                Updater.pendingConfirm = confirm; // if Android won't show it from here, the next tap does
                try {
                    context.startActivity(confirm);
                } catch (Exception e) {
                    OrbsApp.report(context, "update: the confirmation couldn't show (" + e.getClass().getSimpleName() + ")");
                }
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            Updater.pendingConfirm = null;
        } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED || session != Updater.currentSession) {
            // an install left waiting from before, dropped by the app itself before a new one (or at its
            // start): nothing went wrong, nothing to say (it used to pop up over other apps, 20/12/2026)
            if (session == Updater.currentSession) {
                Updater.installEnded();
            }
        } else {
            Updater.installEnded();
            String why = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Toast.makeText(context, "The update didn't install" + (why == null ? "" : ": " + why),
                    Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    private static Intent legacyIntent(Intent intent) {
        return intent.getParcelableExtra(Intent.EXTRA_INTENT);
    }
}
