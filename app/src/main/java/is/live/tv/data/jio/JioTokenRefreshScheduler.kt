package `is`.live.tv.data.jio

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import `is`.live.tv.data.prefs.SettingsStore
import java.util.concurrent.Executors

object JioTokenRefreshScheduler {
    private const val INTERVAL_MS = 3L * 60L * 60L * 1000L

    fun schedule(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        am.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + INTERVAL_MS,
            INTERVAL_MS,
            pendingIntent(context)
        )
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            1001,
            Intent(context, JioTokenRefreshReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
}

class JioTokenRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        val exec = Executors.newSingleThreadExecutor()
        exec.execute {
            try {
                val settings = SettingsStore(app)
                if (settings.isJioLoggedIn) {
                    JioApiClient.ensureFreshAccessToken(settings)
                }
            } catch (_: Exception) {
            } finally {
                exec.shutdown()
                pending.finish()
            }
        }
    }
}
