package app.studyclock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.os.Build;

import androidx.core.app.NotificationCompat;

/** Hears from Android about an update the app is installing (see Updater). */
public class UpdateReceiver extends BroadcastReceiver {

    static final String STATUS = "app.studyclock.UPDATE_STATUS";
    static final int NOTE_ID = 4100;
    private static final String CHANNEL = "updates";

    @Override
    public void onReceive(Context c, Intent in) {
        String action = in.getAction();
        if (STATUS.equals(action)) onStatus(c, in);
        else if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) onUpdated(c);
    }

    @SuppressWarnings("deprecation")   // the typed getParcelableExtra is API 33+, and buggy there
    private void onStatus(Context c, Intent in) {
        int status = in.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // Android wants to ask first: show its question.
            Intent ask = (Intent) in.getParcelableExtra(Intent.EXTRA_INTENT);
            if (ask == null) { Updater.report(false); return; }
            ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { c.startActivity(ask); } catch (Exception e) { Updater.report(false); }
        } else if (status != PackageInstaller.STATUS_SUCCESS) {
            Updater.report(status == PackageInstaller.STATUS_FAILURE_ABORTED);
        }
    }

    /** Updating closes the app, and Android doesn't let it open itself again:
     *  a notification brings it back with one tap. Only after an update it
     *  installed itself just now. */
    private void onUpdated(Context c) {
        SharedPreferences p = c.getSharedPreferences(Updater.PREFS, Context.MODE_PRIVATE);
        long ago = System.currentTimeMillis() - p.getLong(Updater.WANTED, 0L);
        p.edit().remove(Updater.WANTED).apply();
        if (ago < 0L || ago > 10 * 60 * 1000L) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(null, null);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
        String name = "";
        try { name = " " + c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
        catch (Exception e) { /* without the number, then */ }
        PendingIntent open = PendingIntent.getActivity(c, 0,
                new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setContentTitle("Updated to" + (name.isEmpty() ? " the new version" : name))
                .setContentText("Tap to open")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setTimeoutAfter(10 * 60 * 1000L)
                .build();
        try { nm.notify(NOTE_ID, n); } catch (SecurityException e) { /* notifications are off */ }
    }
}
