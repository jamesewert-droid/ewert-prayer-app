package com.ewert.prayer;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Calendar;

/** Daily "time to pray" notification. Also re-arms itself after the phone restarts. */
public class Reminders extends BroadcastReceiver {
    static final String ACTION = "com.ewert.prayer.REMIND";
    static final String CHANNEL = "prayer";

    private static final String[] WORDS = {
        "“Come unto me, all ye that labour and are heavy laden, and I will give you rest.” — Matthew 11:28",
        "“Ask, and it shall be given you; seek, and ye shall find; knock, and it shall be opened unto you.” — Matthew 7:7",
        "“If ye shall ask any thing in my name, I will do it.” — John 14:14",
        "“Ask, and ye shall receive, that your joy may be full.” — John 16:24",
        "“Men ought always to pray, and not to faint.” — Luke 18:1",
        "“Lo, I am with you alway, even unto the end of the world.” — Matthew 28:20",
        "“Peace I leave with you, my peace I give unto you.” — John 14:27",
        "“I am the light of the world.” — John 8:12"
    };

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = intent.getAction();
        if (ACTION.equals(a)) {
            show(ctx);
        } else {
            schedule(ctx); // boot completed or app updated
        }
    }

    private static PendingIntent alarmIntent(Context ctx) {
        Intent i = new Intent(ctx, Reminders.class).setAction(ACTION);
        return PendingIntent.getBroadcast(ctx, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void schedule(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("pj", Context.MODE_PRIVATE);
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = alarmIntent(ctx);
        am.cancel(pi);
        if (!p.getBoolean("remOn", false)) return;
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, p.getInt("remH", 7));
        c.set(Calendar.MINUTE, p.getInt("remM", 0));
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= System.currentTimeMillis() + 1000) c.add(Calendar.DAY_OF_YEAR, 1);
        am.setInexactRepeating(AlarmManager.RTC_WAKEUP, c.getTimeInMillis(), AlarmManager.INTERVAL_DAY, pi);
    }

    private static void show(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Prayer reminders", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("A daily reminder to pray");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(ctx, MainActivity.class)
                .putExtra("prayerTime", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String word = WORDS[(int) ((System.currentTimeMillis() / 86400000L) % WORDS.length)];
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, CHANNEL) : new Notification.Builder(ctx);
        b.setSmallIcon(R.drawable.ic_notify)
         .setContentTitle("Time to pray")
         .setContentText(word)
         .setStyle(new Notification.BigTextStyle().bigText(word + "\n\nTap to begin Prayer time."))
         .setContentIntent(content)
         .setAutoCancel(true);
        try { nm.notify(1, b.build()); } catch (SecurityException ignored) { }
    }
}
