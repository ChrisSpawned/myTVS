package com.mytvs.ntorq

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/** Posts a notification (at most once a day each) for reminders that are due soon or overdue. */
object ReminderNotifier {
    private const val CHANNEL = "reminders"

    fun check(ctx: Context) {
        Garage.init(ctx)
        val today = Garage.today()
        val p = ctx.getSharedPreferences("remnotify", Context.MODE_PRIVATE)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Service & document reminders", NotificationManager.IMPORTANCE_DEFAULT))
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        for (r in Garage.reminders) {
            val st = GarageMath.status(r, today, Garage.lastOdoKm)
            if (st == GarageMath.Due.OK) continue
            val key = "r${r.id}"
            if (p.getLong(key, -1) == today) continue
            val open = PendingIntent.getActivity(ctx, r.id.toInt(),
                Intent(ctx, EngineActivity::class.java).putExtra("tab", 2), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val due = listOfNotNull(r.dueEpochDay?.let { java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault()).format(java.util.Date(it * 86_400_000L)) },
                r.dueKm?.let { "%,d km".format(it) }).joinToString(" or ")
            val n = (if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, CHANNEL)
                else @Suppress("DEPRECATION") android.app.Notification.Builder(ctx))
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(if (st == GarageMath.Due.OVERDUE) "${r.name} is overdue" else "${r.name} is due soon")
                .setContentText("Due $due")
                .setContentIntent(open).setAutoCancel(true).build()
            nm.notify(1000 + (r.id % 1000).toInt(), n)
            p.edit().putLong(key, today).apply()
        }
    }
}
