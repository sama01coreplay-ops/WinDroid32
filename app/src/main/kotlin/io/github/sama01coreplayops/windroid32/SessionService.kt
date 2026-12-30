package io.github.sama01coreplayops.windroid32

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/** Keeps the app and its processes running while the user is elsewhere. */
class SessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == OFF) {
            Session.get(this).turnOff()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW))
        val n = notification(this)
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(1, n)
        if (wanted) up = true else stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL = "session"
        private const val OFF = "io.github.sama01coreplayops.windroid32.OFF"

        /**
         * Android ends an app that stops such a service before it has shown its notification. A file that is no pack is
         * refused as quickly as that; so a service that is not up yet stops itself. For the main thread.
         */
        private var up = false
        private var wanted = false
        private var lastProgressNotifyMs = 0L

        private fun notification(context: Context): Notification {
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val off = PendingIntent.getService(context, 1, Intent(context, SessionService::class.java).setAction(OFF), PendingIntent.FLAG_IMMUTABLE)
            val b = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_tiles).setContentIntent(open).setOngoing(true)
            val session = Session.get(context)
            val state = session.state
            if (state is Session.State.Unpacking) {
                b.setContentTitle(context.getString(state.work.title))
                val pct = state.done?.let { String.format(java.util.Locale.ROOT, "%.0f%%", it * 100f) }
                val sub = listOfNotNull(state.counter, pct, state.amount).joinToString(" · ")
                if (sub.isNotEmpty()) b.setContentText(sub)
                if (state.done != null) {
                    b.setProgress(1000, (state.done * 1000f).toInt().coerceIn(0, 1000), false)
                } else {
                    b.setProgress(0, 0, true)
                }
                return b.build()
            }
            if (state == Session.State.Closing) return b.setContentTitle(context.getString(R.string.closing)).setContentText(context.getString(R.string.closing_hint)).build()
            // No button to turn it off then: that would spoil the drive.
            if (session.settingUp) return b.setContentTitle(context.getString(R.string.setting_up)).setContentText(context.getString(R.string.setting_up_hint)).build()
            return b.setContentTitle(context.getString(R.string.running)).addAction(Notification.Action.Builder(null, context.getString(R.string.turn_off), off).build()).build()
        }

        /** What the notification says has changed. The service cannot be started again for that: the app may not be in front. */
        fun update(context: Context) {
            lastProgressNotifyMs = android.os.SystemClock.uptimeMillis()
            context.getSystemService(NotificationManager::class.java).notify(1, notification(context))
        }

        /** Updates progress notifications at most once per second so background compilation stays visible without rate limits. */
        fun updateThrottled(context: Context) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastProgressNotifyMs >= 1_000L) update(context)
        }

        fun start(context: Context) {
            wanted = true
            try {
                context.startForegroundService(Intent(context, SessionService::class.java))
            } catch (e: ForegroundServiceStartNotAllowedException) { // the user has just left
                Log.i(Session.TAG, "service", e)
            }
        }

        fun stop(context: Context) {
            wanted = false
            if (up) context.stopService(Intent(context, SessionService::class.java))
            up = false
        }
    }
}
