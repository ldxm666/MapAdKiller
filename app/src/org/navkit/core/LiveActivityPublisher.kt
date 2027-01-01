package org.navkit.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * Dedicated Live Activity channel & diagnostic test notification publisher for M4 UI & ADB verification.
 */
class LiveActivityPublisher private constructor() {

    data class PublishResult @JvmOverloads constructor(
        @JvmField val posted: Boolean,
        @JvmField val strategy: LiveActivityPlatform.Strategy,
        @JvmField val focusWhitelist: Boolean?,
        @JvmField val promotedAllowed: Boolean,
        @JvmField val hasFocusExtras: Boolean,
        @JvmField val hasPromotedExtras: Boolean,
        @JvmField val message: String,
        @JvmField val promotionCheckId: Long = 0L
    ) {
        /** Describes the request handed to Android, never a receipt from Xiaomi. */
        fun requestLabel(): String = when {
            !posted -> "未发送"
            hasFocusExtras && hasPromotedExtras -> "请检查通知参数"
            hasFocusExtras -> "已提交小米模板"
            hasPromotedExtras -> "已请求 Android 实况"
            else -> "已发送普通通知"
        }
    }

    companion object {
        const val TAG = "NKLive"
        const val CHANNEL_ID = "nk_live_activity"
        const val CHANNEL_NAME = "实况活动通知"
        const val TEST_NOTIFICATION_ID = 24201
        private const val EXTRA_PROMOTION_CHECK = "nk.live.test.promotion_check"

        /** Only the returned system flag confirms Android promotion. A previous test can share the same ID. */
        @JvmStatic
        fun testPromotionFlag(notification: Notification?, checkId: Long): Boolean? {
            if (Build.VERSION.SDK_INT < 36 || checkId == 0L || notification == null ||
                notification.extras?.getLong(EXTRA_PROMOTION_CHECK) != checkId
            ) return null
            val flag = runCatching { Notification::class.java.getField("FLAG_PROMOTED_ONGOING").getInt(null) }
                .getOrNull() ?: return null
            return notification.flags and flag != 0
        }

        @JvmStatic
        fun readTestPromotion(context: Context, checkId: Long): Boolean? {
            if (Build.VERSION.SDK_INT < 36 || checkId == 0L) return null
            return runCatching {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return null
                val current = manager.activeNotifications.firstOrNull {
                    it.id == TEST_NOTIFICATION_ID && it.tag == null && it.packageName == context.packageName &&
                        it.notification.channelId == CHANNEL_ID
                }
                testPromotionFlag(current?.notification, checkId)
            }.getOrNull()
        }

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
            val islandStyle = LiveActivityConfig.readIslandStyle(targetPkg)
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
            if (!nm.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= 26 &&
                nm.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE)
            ) {
                return PublishResult(false, caps.resolvedStrategy, caps.focusWhitelist,
                    caps.nativePromotedSupported, false, false, "通知已被关闭，请检查地图和实况活动通知权限")
            }

            val previewLegs = listOf(
                NavigationLeg(NavMode.WALKING, "350米"),
                NavigationLeg(NavMode.METRO, "2号线"),
                NavigationLeg(NavMode.WALKING, "180米"),
                NavigationLeg(NavMode.BUS, "101路"),
                NavigationLeg(NavMode.WALKING, "220米")
            )
            val testCard = NavigationCardData(
                source = "导航预览",
                mode = "地铁 2 号线",
                metric = "3",
                unit = "站",
                instruction = "后下车",
                road = "人民公园站下车",
                detail = "约 8 分钟 · 出站后换乘 101 路",
                symbol = "metro",
                legs = previewLegs,
                currentLeg = 1,
                chip = "剩3站下车",
                stage = TransitStage.RIDING_TRANSIT,
                progressPercent = 45,
                navMode = NavMode.METRO,
                accentColorHex = NavigationNotificationParser.COLOR_GREEN
            )
            val state = NavigationNotificationParser.NavigationState(
                title = "地铁 2 号线 · 剩余 3 站",
                detail = "人民公园站下车 · 约 8 分钟 · 出站后换乘 101 路",
                chipText = "剩3站下车",
                progressPercent = 45,
                indeterminate = false,
                modeIconKey = "metro",
                subContent = "导航预览 · 地铁 2 号线 · 第 2 / 5 段",
                mode = NavMode.METRO,
                stage = TransitStage.RIDING_TRANSIT,
                remainingStops = 3,
                accentColorHex = NavigationNotificationParser.COLOR_GREEN,
                sourceName = "导航预览"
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

            val resolvedRoute = caps.islandRoute ?: when (caps.resolvedStrategy) {
                LiveActivityPlatform.Strategy.HYPEROS -> IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2
                LiveActivityPlatform.Strategy.COLOROS -> if (Build.VERSION.SDK_INT >= 36) {
                    IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                } else {
                    IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION
                }
                LiveActivityPlatform.Strategy.ANDROID_NATIVE -> IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                LiveActivityPlatform.Strategy.NONE -> IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION
            }
            val relayPreview = NavigationCardData.toRelayPresentation(testCard, state)
            val smallMask = runCatching {
                if (islandStyle == LiveActivityConfig.STYLE_RELAY) {
                    Icon.createWithBitmap(
                        NavigationArtwork.relaySmallIcon(relayPreview.iconKey.ifBlank { testCard.symbol }, 64, android.graphics.Color.WHITE)
                    )
                } else {
                    Icon.createWithBitmap(HyperIslandPayload.drawNavBadgeBitmap(testCard.symbol, testCard.accentColorHex, mask = true))
                }
            }.getOrNull()
            if (smallMask != null) {
                builder.setSmallIcon(smallMask)
            } else {
                builder.setSmallIcon(iconRes)
            }
            val largePx = if (resolvedRoute == IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV &&
                islandStyle == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE
            ) 96 else 224
            val largeBmp = runCatching {
                if (islandStyle == LiveActivityConfig.STYLE_RELAY) {
                    NavigationArtwork.relayMark(testCard, relayPreview, 192)
                } else {
                    NavigationArtwork.iconForCard(testCard, largePx, withDarkTileBackdrop = true)
                }
            }.getOrNull()
            if (largeBmp != null) {
                builder.setLargeIcon(largeBmp)
            }

            if (islandStyle == LiveActivityConfig.STYLE_RELAY) {
                builder.setContentTitle(relayPreview.title)
                    .setContentText(relayPreview.subtitle)
                    .setSubText(relayPreview.header)
                    .setColor(NavigationArtwork.COLOR_RELAY_ACCENT)
            } else {
                builder.setContentTitle(state.title)
                    .setContentText(state.detail)
                    .setSubText(testCard.headerText(compact = false))
            }
            builder.setCategory(Notification.CATEGORY_NAVIGATION)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(false)
            if (contentIntent != null) builder.setContentIntent(contentIntent)
            if (Build.VERSION.SDK_INT >= 26) builder.setTimeoutAfter(60_000L)

            val customExtras = Bundle()
            var effectiveRoute = resolvedRoute
            var notification: Notification? = null

            if (effectiveRoute == IslandCapability.RenderRoute.HYPEROS_CUSTOM_RV) {
                when (islandStyle) {
                    LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE -> {
                        val applied = HyperIslandPayload.applyCustomFocus(
                            context = context,
                            builder = builder,
                            extras = customExtras,
                            state = state,
                            card = testCard,
                            firstFrame = true,
                            activeIcon = runCatching { NavigationArtwork.pillIcon(testCard.symbol, 48) }.getOrNull()
                        )
                        if (applied) {
                            builder.addExtras(customExtras)
                            notification = builder.build()
                        } else {
                            effectiveRoute = if (caps.sdkInt >= 36 && caps.nativePromotedSupported) {
                                IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                            } else {
                                IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2
                            }
                        }
                    }
                    LiveActivityConfig.STYLE_RELAY -> {
                        val applied = HyperIslandPayload.applyRelayTemplate(
                            context = context,
                            builder = builder,
                            extras = customExtras,
                            state = state,
                            card = testCard,
                            firstFrame = true,
                            relay = relayPreview
                        )
                        if (applied) {
                            builder.addExtras(customExtras)
                            notification = builder.build()
                        } else {
                            effectiveRoute = IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                        }
                    }
                    LiveActivityConfig.STYLE_PROGRESS -> {
                        effectiveRoute = if (caps.sdkInt >= 36 &&
                            (caps.nativePromotedSupported || LiveActivityPlatform.isHyperOsLiveUpdateSupported(context))
                        ) {
                            IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE
                        } else {
                            IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2
                        }
                    }
                }
            }

            if (notification == null && effectiveRoute == IslandCapability.RenderRoute.HYPEROS_TEMPLATE_V2) {
                if (islandStyle == LiveActivityConfig.STYLE_RELAY) {
                    val applied = HyperIslandPayload.applyRelayTemplate(
                        context = context,
                        builder = builder,
                        extras = customExtras,
                        state = state,
                        card = testCard,
                        firstFrame = true,
                        relay = relayPreview
                    )
                    if (applied) {
                        builder.addExtras(customExtras)
                        notification = builder.build()
                    }
                }
                if (notification == null) {
                    LiveUpdateCompat.applyStandardRichNotification(context, builder, state, testCard, largeBmp)
                    val built = builder.build()
                    val proto = if (caps.focusProtocol in 1..3) caps.focusProtocol else 3
                    HyperIslandPayload.apply(
                        notification = built,
                        state = state,
                        protocol = proto,
                        context = context,
                        overwriteBareFocus = true,
                        card = testCard,
                        firstFrame = true,
                        islandStyle = islandStyle
                    )
                    notification = built
                }
            }

            if (notification == null && effectiveRoute == IslandCapability.RenderRoute.COLOROS_ROOT_FLUID_CLOUD) {
                if (Build.VERSION.SDK_INT >= 36) {
                    LiveUpdateCompat.applyPromotedLiveUpdate(
                        context = context,
                        builder = builder,
                        state = state,
                        card = testCard,
                        largeIcon = if (islandStyle == LiveActivityConfig.STYLE_MIDNIGHT_TIMELINE) largeBmp else null,
                        smallIcon = if (islandStyle == LiveActivityConfig.STYLE_RELAY) null else smallMask,
                        points = null,
                        islandStyle = islandStyle
                    )
                } else {
                    LiveUpdateCompat.applyStandardRichNotification(context, builder, state, testCard, largeBmp)
                }
                ColorOsFluidCloudAdapter.applyColorOsExtras(
                    builder = builder,
                    extras = customExtras,
                    card = testCard,
                    iconBitmap = runCatching { NavigationArtwork.pillIcon(testCard.symbol, 48) }.getOrNull(),
                    rootHookActive = true,
                    apiLevel = Build.VERSION.SDK_INT,
                    isEmbedded = isHost,
                    firstFrame = true
                )
                customExtras.putInt(NavigationCardData.K_STYLE, islandStyle)
                builder.addExtras(customExtras)
                notification = builder.build()
            }

            if (notification == null && effectiveRoute == IslandCapability.RenderRoute.ANDROID_LIVE_UPDATE) {
                LiveUpdateCompat.applyPromotedLiveUpdate(
                    context = context,
                    builder = builder,
                    state = state,
                    card = testCard,
                    largeIcon = if (islandStyle == LiveActivityConfig.STYLE_PROGRESS) null else largeBmp,
                    smallIcon = if (islandStyle == LiveActivityConfig.STYLE_RELAY) null else smallMask,
                    points = null,
                    islandStyle = islandStyle
                )
                notification = builder.build()
            }

            if (notification == null && effectiveRoute == IslandCapability.RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS) {
                if (LiveUpdateCompat.applyNativeCustomRemoteViews(context, builder, testCard)) {
                    notification = builder.build()
                } else {
                    effectiveRoute = IslandCapability.RenderRoute.STANDARD_RICH_NOTIFICATION
                }
            }

            if (notification == null) {
                LiveUpdateCompat.applyStandardRichNotification(context, builder, state, testCard, largeBmp)
                notification = builder.build()
            }

            val extras = notification.extras
            val hasFocus = !extras?.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM).isNullOrEmpty() ||
                !extras?.getString(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM).isNullOrEmpty()
            val hasPromoted = extras?.getBoolean(LiveUpdateCompat.EXTRA_REQUEST_PROMOTED_ONGOING, false) == true
            if (isHost && overrideMode == LiveActivityConfig.PLATFORM_HYPEROS && (!hasFocus || hasPromoted)) {
                return PublishResult(false, caps.resolvedStrategy, caps.focusWhitelist,
                    caps.nativePromotedSupported, hasFocus, hasPromoted, "小米模板构建失败，未发送测试通知")
            }
            val checkId = if (hasPromoted && !hasFocus && Build.VERSION.SDK_INT >= 36) {
                android.os.SystemClock.elapsedRealtimeNanos().also { extras?.putLong(EXTRA_PROMOTION_CHECK, it) }
            } else 0L
            nm.notify(TEST_NOTIFICATION_ID, notification)
            val msg = when {
                hasFocus -> "已提交小米原生模板，是否上岛取决于系统认证"
                hasPromoted -> "已请求 Android 实况，显示由系统决定"
                else -> "已发送测试通知"
            }

            Log.i(
                TAG,
                "event=live_test_posted style=$islandStyle strategy=${caps.resolvedStrategy.name} route=${effectiveRoute.name}" +
                    " focusAllowed=${caps.focusWhitelist} appIdDeclared=${caps.xiaomiAppIdDeclared}" +
                    " canPromote=${caps.nativePromotedSupported}" +
                    " hasFocus=$hasFocus hasPromoted=$hasPromoted"
            )

            return PublishResult(
                posted = true,
                strategy = caps.resolvedStrategy,
                focusWhitelist = caps.focusWhitelist,
                promotedAllowed = caps.nativePromotedSupported,
                hasFocusExtras = hasFocus,
                hasPromotedExtras = hasPromoted,
                message = msg,
                promotionCheckId = checkId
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
