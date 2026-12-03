package ru.drivecopilot.mobile;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.Build;

/** Delivers a pending simulator offer when Android schedules the background alarm. */
public final class DriverOfferReceiver extends BroadcastReceiver {
    private static final int NOTICE = 450;
    private static PendingIntent alarm(Context c) {
        return PendingIntent.getBroadcast(c, NOTICE, new Intent(c, DriverOfferReceiver.class), PendingIntent.FLAG_IMMUTABLE);
    }
    static void schedule(Context c, DriverOrders orders) {
        if (orders.receivingOffers() && orders.stage().equals("IDLE"))
            c.getSystemService(AlarmManager.class).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, orders.nextOfferAt(), alarm(c));
    }
    static void foreground(Context c) {
        c.getSystemService(AlarmManager.class).cancel(alarm(c));
        c.getSystemService(NotificationManager.class).cancel(NOTICE);
    }
    static void askPermission(Activity a) {
        SharedPreferences prefs = a.getSharedPreferences("driver-work", Context.MODE_PRIVATE);
        if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !prefs.getBoolean("askedNotifications",false)) {
            prefs.edit().putBoolean("askedNotifications",true).apply();
            a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 18);
        }
    }
    @Override public void onReceive(Context c, Intent intent) {
        SharedPreferences prefs = DriverLocale.settings(c);
        DriverLocale language = new DriverLocale(c);
        if (!prefs.getBoolean("simulator",false)) return;
        org.json.JSONObject offer;
        try (DriverOrders orders = new DriverOrders(c,true)) {
            if (!orders.tick()) {
                schedule(c,orders);
                return;
            }
            offer=orders.order();
        }
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
        boolean sound = prefs.getBoolean("sound",true);
        String id = sound ? "driver_offers" : "driver_offers_silent";
        NotificationManager notices = c.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(id,
                language.get(sound ? R.string.driver_new_offers : R.string.driver_silent_offers),
                sound ? NotificationManager.IMPORTANCE_HIGH : NotificationManager.IMPORTANCE_LOW);
        if (!sound) channel.setSound(null,null);
        notices.createNotificationChannel(channel);
        Intent open = new Intent(c,DriverShiftActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(c,NOTICE,open,PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notice = new Notification.Builder(c,id).setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle(language.get(R.string.driver_new_order_fare, offer.optLong("fare"))
                    + " · " + language.payment(offer.optString("payment")))
                .setContentText(offer.optString("pickup")+" → "+offer.optString("dropoff"))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(tap).setAutoCancel(true).build();
        notices.notify(NOTICE,notice);
    }
}
