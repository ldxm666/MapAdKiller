package org.navkit.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * Dedicated Live Activity channel & diagnostic test notification publisher for M4 UI & ADB verification.
 */
class LiveActivityPublisher private constructor() {

    data class PublishResult(
        @JvmField val posted: Boolean,
        @JvmField val strategy: LiveActivityPlatform.Strategy,
        @JvmField val focusWhitelist: Boolean?,
        @JvmField val promotedAllowed: Boolean,
        @JvmField val hasFocusExtras: Boolean,
        @JvmField val hasPromotedExtras: Boolean,
        @JvmField val message: String
    )

    companion object {
        const val TAG = "NKLive"
        const val CHANNEL_ID = "nk_live_activity"
        const val CHANNEL_NAME = "实况活动通知"
        const val TEST_NOTIFICATION_ID = 24201

        @JvmStatic
        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "MapAdKiller 实况活动测试与状态诊断通知"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        @JvmStatic
        fun postTestNotification(context: Context): PublishResult {
            val isHost = EmbeddedSettingsPolicy.isHostPackage(context.packageName)
            val targetPkg = if (isHost) context.packageName else null
            val overrideMode = LiveActivityConfig.readPlatform(targetPkg)
            val caps = LiveActivityPlatform.probeCapabilities(context, context.packageName, overrideMode)
            val enabled = LiveActivityConfig.readEnabled(targetPkg)
            if (!enabled || overrideMode == LiveActivityConfig.PLATFORM_OFF) {
                return PublishResult(
                    posted = false,
                    strategy = LiveActivityPlatform.Strategy.NONE,
                    focusWhitelist = caps.focusWhitelist,
                    promotedAllowed = caps.nativePromotedSupported,
                    hasFocusExtras = false,
                    hasPromotedExtras = false,
                    message = "实况活动通知已关闭，请先开启后再发送测试通知"
                )
            }

            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
            ) {
                return PublishResult(
                    posted = false,
                    strategy = caps.resolvedStrategy,
                    focusWhitelist = caps.focusWhitelist,
                    promotedAllowed = caps.nativePromotedSupported,
                    hasFocusExtras = false,
                    hasPromotedExtras = false,
                    message = "缺少通知权限 (POST_NOTIFICATIONS)"
                )
            }

            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return PublishResult(
                    posted = false,
                    strategy = caps.resolvedStrategy,
                    focusWhitelist = caps.focusWhitelist,
                    promotedAllowed = caps.nativePromotedSupported,
                    hasFocusExtras = false,
                    hasPromotedExtras = false,
                    message = "系统 NotificationManager 不可用"
                )

            ensureChannel(context)

            val state = NavigationNotificationParser.NavigationState(
                title = "前方 350 米左转进入长安街",
                detail = "剩余 2.4 公里 · 约 6 分钟",
                chipText = "350米左转",
                progressPercent = 45,
                indeterminate = false,
                modeIconKey = "left",
                subContent = "绿灯 12秒 · 左转/直行车道",
                mode = NavMode.DRIVING,
                trafficLightState = TrafficLightState.GREEN,
                trafficLightSeconds = 12,
                laneGuidance = "左转/直行车道",
                accentColorHex = NavigationNotificationParser.COLOR_GREEN
            )

            val builder = if (Build.VERSION.SDK_INT >= 26) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }

            val iconRes = if (context.applicationInfo.icon != 0) {
                context.applicationInfo.icon
            } else {
                android.R.drawable.ic_menu_compass
            }

            var contentIntent: PendingIntent? = null
            try {
                val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
                if (launch != null) {
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    contentIntent = PendingIntent.getActivity(context, TEST_NOTIFICATION_ID, launch, flags)
                }
            } catch (_: Throwable) {
            }

            builder.setSmallIcon(iconRes)
                .setContentTitle(state.title)
                .setContentText(state.detail)
                .setCategory(Notification.CATEGORY_NAVIGATION)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setProgress(100, state.progressPercent, false)
            if (contentIntent != null) builder.setContentIntent(contentIntent)

            var notification = builder.build()

            val embeddedHyperOsPromoted = caps.isHyperOs &&
                caps.resolvedStrategy == LiveActivityPlatform.Strategy.ANDROID_NATIVE
            when (caps.resolvedStrategy) {
                LiveActivityPlatform.Strategy.HYPEROS -> {
                    val proto = if (caps.focusProtocol in 1..3) caps.focusProtocol else 3
                    HyperIslandPayload.apply(notification, state, proto, context)
                }
                LiveActivityPlatform.Strategy.COLOROS,
                LiveActivityPlatform.Strategy.ANDROID_NATIVE -> {
                    val compat = LiveUpdateCompat.enhance(
                        notification = notification,
                        state = state,
                        context = context,
                        forceRebuildForPromoted = embeddedHyperOsPromoted
                    )
                    if (compat.notification != null) notification = compat.notification
                }
                LiveActivityPlatform.Strategy.NONE -> {
                    LiveUpdateCompat.applyExtrasInPlace(notification, state)
                }
            }

            nm.notify(TEST_NOTIFICATION_ID, notification)

            val extras = notification.extras
            val hasFocus = !extras?.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM).isNullOrEmpty()
            val hasPromoted = extras?.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false) == true
            val wlLabel = when {
                embeddedHyperOsPromoted && hasPromoted -> "已启用 Android 16 免 Root 原生超级岛通道"
                caps.focusWhitelist == true -> "已授权"
                caps.focusWhitelist == false -> if (isHost) {
                    "未授权（Android 15 及以下重签包受系统白名单限制；Android 16+ 请升级内置版自动走原生实况上岛）"
                } else {
                    "未在模块自身白名单（真实导航由宿主地图进程触发）"
                }
                else -> "未知"
            }
            val msg = buildString {
                append("已发送测试实况通知 · 策略=").append(caps.resolvedStrategy.name)
                if (caps.isHyperOs) {
                    append(" · 焦点协议=v").append(caps.focusProtocol)
                    append(" · 模块白名单=").append(wlLabel)
                }
                if (caps.nativePromotedSupported || caps.sdkInt >= 36) {
                    append(" · 原生Promoted=").append(caps.nativePromotedSupported)
                }
            }

            Log.i(
                TAG,
                "event=live_test_posted strategy=${caps.resolvedStrategy.name} whitelist=${caps.focusWhitelist}" +
                    " promoted=${caps.nativePromotedSupported} hasFocus=$hasFocus hasPromoted=$hasPromoted"
            )

            return PublishResult(
                posted = true,
                strategy = caps.resolvedStrategy,
                focusWhitelist = caps.focusWhitelist,
                promotedAllowed = caps.nativePromotedSupported,
                hasFocusExtras = hasFocus,
                hasPromotedExtras = hasPromoted,
                message = msg
            )
        }

        @JvmStatic
        fun cancelTestNotification(context: Context): Boolean {
            return try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return false
                nm.cancel(TEST_NOTIFICATION_ID)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}
