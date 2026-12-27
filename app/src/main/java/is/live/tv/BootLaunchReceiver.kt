package `is`.live.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import `is`.live.tv.data.prefs.SettingsStore

class BootLaunchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != ACTION_QUICKBOOT_POWERON &&
            action != ACTION_HTC_QUICKBOOT_POWERON
        ) {
            return
        }
        val appCtx = context.applicationContext
        val settings = SettingsStore(appCtx)
        if (!settings.startOnBoot) return

        val pendingResult = goAsync()
        val handler = Handler(Looper.getMainLooper())

        fun tryLaunch() {
            if (MainActivity.isInForeground) return
            val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            try {
                appCtx.startActivity(launchIntent)
            } catch (_: Exception) {
                // Ignored if OS still blocks background activity launch.
            }
        }

        // Launch after a short delay and retry once so Android TV Home doesn't cover LiveTV during boot.
        handler.postDelayed({ tryLaunch() }, 1_500L)
        handler.postDelayed({
            tryLaunch()
            pendingResult.finish()
        }, 4_500L)
    }

    companion object {
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
