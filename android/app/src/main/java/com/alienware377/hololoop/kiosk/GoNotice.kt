package com.alienware377.hololoop.kiosk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.alienware377.hololoop.R

/**
 * A notice about the Go's picture that can be read on the phone's lock screen (the phone sits locked
 * next to the Go, and a locked phone cannot bring the picture back). Needs the notification permission
 * on Android 13 and newer; without it nothing is shown and the line inside the app is all there is.
 */
class GoNotice(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var shown: String? = null

    fun show(text: String) {
        if (text == shown) return
        if (!nm.areNotificationsEnabled()) return
        shown = text
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "The Go's picture", NotificationManager.IMPORTANCE_HIGH).apply {
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(context, 11, Intent(context, LoopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(ID, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_hololoop_fg)
            .setContentTitle("HoloLoop")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }

    fun cancel() {
        if (shown == null) return
        shown = null
        nm.cancel(ID)
    }

    private companion object {
        const val CHANNEL = "go_picture"
        const val ID = 41
    }
}
