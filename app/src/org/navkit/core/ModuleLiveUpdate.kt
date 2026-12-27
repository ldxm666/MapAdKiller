package org.navkit.core

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.navkit.core.NavigationNotificationParser.NavigationState

/** Optional Android 16+ sender. No notification listener, host APK changes or framework hooks. */
internal object ModuleLiveUpdate {
    const val METHOD = "nativeNavigation"
    private const val ID = 24202
    private const val MAX_AGE = 15000L
    private val distance = Regex("""(\d+(?:\.\d+)?)\s*(公里|千米|km|米|m)""", RegexOption.IGNORE_CASE)

    // Host process: coalesce updates on one worker. Never call another process in notify/startForeground.
    private val worker by lazy {
        Handler(HandlerThread("NKLiveSender").apply { start() }.looper)
    }
    private var host: Context? = null
    // Maps emit the icon, distance and road as separate callbacks in the same frame.
    // Keep the newest snapshot at a fixed deadline instead of throttling the second field.
    private const val BATCH_MS = 20L
    private const val MIN_INTERVAL_MS = 250L
    private var pending: Bundle? = null
    private var nextSend = 0L
    private var last: NavigationState? = null
    private var lastOpen: PendingIntent? = null
    private var lastAt = 0L

    // Use the upstream chip priority, including signals, before shortening step distances.
    fun guidance(t: NavigationTelemetry): NavigationState? {
        if (!t.hasActionableContent()) return null
        val step = if ("nsdk_ic_" in t.laneGuidance) t.copy(laneGuidance = "") else t
        // Tencent simulation can deliver steps with no foreground notification at all.
        val base = Notification().apply {
            category = Notification.CATEGORY_NAVIGATION
            extras = Bundle().apply { putString(Notification.EXTRA_TITLE, "正在为您导航") }
        }
        val s = NavigationNotificationParser.parse(base, true, step) ?: return null
        if (s.trafficLightState != TrafficLightState.NONE && s.trafficLightSeconds >= 0) return s
        if (s.stage != TransitStage.NONE || s.mode == NavMode.CRUISE) return s
        val turn = step.maneuver
        val key = when {
            "掉头" in turn || "调头" in turn -> "uturn"
            "左转" in turn || "左前方" in turn -> "left"
            "右转" in turn || "右前方" in turn -> "right"
            "直行" in turn -> "straight"
            "环岛" in turn -> "roundabout"
            else -> s.modeIconKey
        }
        val d = distance.find(step.nextStepDistance)
        val chip = if (d == null) s.chipText else d.groupValues[1].removeSuffix(".0") +
            if (d.groupValues[2].lowercase() in listOf("m", "米")) "m" else "km"
        return s.copy(modeIconKey = key, chipText = chip)
    }

    @Synchronized
    fun send(context: Context?, pkg: String, state: NavigationState?, t: NavigationTelemetry?, open: PendingIntent?) {
        if (context == null || context.packageName != pkg) return
        val app = context.applicationContext ?: context
        val s = if (t != null && (state == null || t.mode == NavMode.DRIVING))
            guidance(t) ?: state ?: return else state ?: return
        val now = SystemClock.uptimeMillis()
        if (s == last && open == lastOpen && now - lastAt < 20000L) return
        last = s
        lastAt = now
        lastOpen = open
        val data = Bundle().apply {
            putLong("at", SystemClock.elapsedRealtime())
            putString("title", s.title.take(96))
            putString("text", s.detail.take(160))
            putString("sub", s.subContent.take(80))
            putString("chip", s.chipText.take(NavigationNotificationParser.MAX_CHIP_LENGTH))
            putString("icon", s.modeIconKey.take(24))
            putInt("progress", s.progressPercent)
            putBoolean("transit", s.stage != TransitStage.NONE)
            if (open != null) putParcelable("open", open)
        }
        host = app
        val scheduled = pending != null
        pending = data
        if (!scheduled) worker.postAtTime(flush, maxOf(now + BATCH_MS, nextSend))
    }

    private val flush = Runnable {
        val (app, data) = synchronized(this) {
            val app = host ?: return@Runnable
            val data = pending ?: return@Runnable
            pending = null
            nextSend = SystemClock.uptimeMillis() + MIN_INTERVAL_MS
            app to data
        }
        deliver(app, data)
    }

    @Synchronized
    fun isActive(pkg: String): Boolean = host?.packageName == pkg

    @Synchronized
    fun end(pkg: String) {
        val app = host ?: return
        if (app.packageName != pkg) return
        host = null
        last = null
        lastOpen = null
        worker.removeCallbacks(flush)
        nextSend = 0L
        pending = null
        worker.post { deliver(app, null) }
    }

    private fun deliver(app: Context, data: Bundle?) {
        try {
            app.contentResolver.call(Uri.parse("content://org.navkit.geoassist.store"), METHOD, null, data)
        } catch (e: Exception) {
            Log.w("NKLive", "Module sender unavailable: " + e.javaClass.simpleName)
        }
    }

    // Module process. The provider has already verified the Binder caller, not a package in extras.
    fun receive(ctx: Context, pkg: String, uid: Int, data: Bundle?) {
        if (Build.VERSION.SDK_INT < 36 || !EmbeddedSettingsPolicy.isHostPackage(pkg)) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (data == null) {
            nm.cancel(pkg, ID)
            return
        }
        if (SystemClock.elapsedRealtime() - data.getLong("at") !in 0L..MAX_AGE ||
            !LiveActivityConfig.moduleSender(pkg) || !LiveActivityConfig.readEnabled(pkg) ||
            LiveActivityPlatform.resolveStrategy(ctx, LiveActivityConfig.readPlatform(pkg), false) !=
                LiveActivityPlatform.Strategy.ANDROID_NATIVE || !nm.areNotificationsEnabled() ||
            !LiveActivityPlatform.supportsNativePromoted(ctx)) return
        fun field(key: String, limit: Int) = data.getString(key).orEmpty().take(limit)
        val s = NavigationState(field("title", 96), field("text", 160), field("chip", NavigationNotificationParser.MAX_CHIP_LENGTH),
            data.getInt("progress", -1).coerceIn(-1, 100), false, field("icon", 24), field("sub", 80))
        if (s.title.isBlank()) return
        val open = data.getParcelable("open", PendingIntent::class.java)?.takeIf {
            it.creatorUid == uid && it.creatorPackage == pkg && it.isActivity
        } ?: ctx.packageManager.getLaunchIntentForPackage(pkg)?.let {
            PendingIntent.getActivity(ctx, ID, it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } ?: return
        LiveActivityPublisher.ensureChannel(ctx)
        val mask = HyperIslandPayload.drawNavBadgeBitmap(s.modeIconKey, s.accentColorHex, mask = true)
        val n = Notification.Builder(ctx, LiveActivityPublisher.CHANNEL_ID)
            .setSmallIcon(Icon.createWithBitmap(mask))
            .setLargeIcon(HyperIslandPayload.drawNavBadgeBitmap(s.modeIconKey, s.accentColorHex))
            .setContentTitle(s.title).setContentText(s.detail).setSubText(s.subContent.ifBlank { null })
            .setContentIntent(open).setCategory(Notification.CATEGORY_NAVIGATION)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setTimeoutAfter(if (data.getBoolean("transit")) 300000L else 60000L).build()
        LiveUpdateCompat.applyExtrasInPlace(n, s)
        nm.notify(pkg, ID, n)
    }

    fun cancelAll(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        for (pkg in listOf(EmbeddedSettingsPolicy.AMAP, EmbeddedSettingsPolicy.BAIDU, EmbeddedSettingsPolicy.TENCENT))
            nm.cancel(pkg, ID)
    }
}
