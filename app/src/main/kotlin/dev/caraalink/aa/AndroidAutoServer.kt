package dev.caraalink.aa

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
import dev.caraalink.R
import dev.caraalink.link.CarSession
import dev.caraalink.settings.AppSettings
import dev.caraalink.video.CarScreen

/** Android Auto's developer head unit server: detection, opening its settings, and the "needs a tap" notification. */
object AndroidAutoServer {
    const val PORT = 5277
    private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"
    private const val GMS_PACKAGE = "com.google.android.gms"
    private const val CHANNEL_ID = "aa_needs_tap"
    private const val NOTIFICATION_ID = 3

    fun isRunning(): Boolean = CarSession.isListening(PORT)

    private fun packageEnabled(context: Context, pkg: String): Boolean = runCatching {
        context.packageManager.getApplicationInfo(pkg, 0).enabled
    }.getOrDefault(false)

    /**
     * True only when Android Auto can actually run: the gearhead package is
     * present and enabled AND Google Play services is present and enabled.
     * Mainland-China ROMs often ship a gearhead stub with no GMS behind it --
     * package presence alone misdetected those as AA-capable and setup got
     * stuck on the developer-mode step.
     */
    fun isUsable(context: Context): Boolean =
        packageEnabled(context, ANDROID_AUTO_PACKAGE) && packageEnabled(context, GMS_PACKAGE)

    /**
     * Single source of truth for mirror vs Android Auto, used by setup UI,
     * home screen and CarSession alike. A manual choice in setup wins over
     * auto-detection.
     */
    fun useMirrorMode(context: Context): Boolean =
        when (AppSettings.mirrorModeChoice(context)) {
            AppSettings.MirrorModeChoice.MIRROR -> true
            AppSettings.MirrorModeChoice.ANDROID_AUTO -> false
            AppSettings.MirrorModeChoice.AUTO -> !isUsable(context)
        }

    /** Only a waiting car reopens Android Auto by itself; Closed waits for the driver. */
    fun shouldAutoOpen(screen: CarScreen, serverRunning: Boolean): Boolean =
        serverRunning && (screen == CarScreen.WAITING || screen == CarScreen.NOT_RESPONDING)

    /** Android Auto's settings deep link first, then its settings activity, launcher, and app info. */
    fun settingsIntent(context: Context): Intent? = listOfNotNull(
        Intent("com.google.android.projection.gearhead.SETTINGS").setPackage(ANDROID_AUTO_PACKAGE),
        Intent().setClassName(
            ANDROID_AUTO_PACKAGE,
            "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity",
        ),
        context.packageManager.getLaunchIntentForPackage(ANDROID_AUTO_PACKAGE),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$ANDROID_AUTO_PACKAGE")),
    ).firstOrNull { it.resolveActivity(context.packageManager) != null }
        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun openSettings(context: Context): Boolean {
        val intent = settingsIntent(context) ?: return false
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun notifyNeedsTap(context: Context, notResponding: Boolean = false) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val open = settingsIntent(context)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val title = if (notResponding) R.string.notif_not_responding_title else R.string.notif_needs_tap_title
        val text = if (notResponding) R.string.notif_not_responding_text else R.string.notif_needs_tap_text
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bridge)
            .setContentTitle(context.getString(title))
            .setSubText(context.getString(R.string.made_by))
            .setContentText(context.getString(text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(text)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .apply {
                if (open != null) {
                    setContentIntent(open)
                    addAction(0, context.getString(R.string.notif_open_aa), open)
                }
            }
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun cancelNeedsTap(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }
}
