package dev.local.forcetorch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Android won't let a camera service start by itself after a reboot or app
 * update, so if the chop gesture was on, post a notification that turns it
 * back on with one tap.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String CHANNEL = "restart";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!ctx.getSharedPreferences(TorchService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(TorchService.PREF_GESTURE, false)) return;

        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    "Re-enable chop gesture after restart", NotificationManager.IMPORTANCE_DEFAULT));
        }
        PendingIntent start = PendingIntent.getActivity(ctx, 3,
                new Intent(ctx, ToggleActivity.class)
                        .setAction(ToggleActivity.ACTION_START_GESTURE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(2, new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_torch)
                .setContentTitle("Tap to turn the chop gesture back on")
                .setContentText("Android needs one tap after a restart before Force Torch can use the camera")
                .setContentIntent(start)
                .setAutoCancel(true)
                .build());
    }
}
