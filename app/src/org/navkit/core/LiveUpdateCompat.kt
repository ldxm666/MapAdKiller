package org.navkit.core

import android.app.Notification
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle

/**
 * Reflection-only Android 16+ Live Updates & OPPO ColorOS Fluid Cloud enhancer.
 *
 * <p>Compiles cleanly against {@code compileSdk = android-34} without statically referencing
 * API 35/36 symbols ({@code Notification.ProgressStyle}, {@code setRequestPromotedOngoing},
 * {@code setShortCriticalText}).
 *
 * <p>Preserves custom {@code RemoteViews} when present ({@code contentView != null ||
 * bigContentView != null}) by mutating {@code notification.extras} directly without wiping views.
 */
class LiveUpdateCompat private constructor() {

    data class CompatResult(
        @JvmField val applied: Boolean,
        @JvmField val rebuilt: Boolean,
        @JvmField val preservedRemoteViews: Boolean,
        @JvmField val progressStyleAttached: Boolean,
        @JvmField val notification: Notification?
    )

    companion object {
        const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
        const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

        private const val COLOR_PROGRESS = 0xFF1A73E8.toInt()

        @JvmStatic
        @JvmOverloads
        @Suppress("DEPRECATION")
        fun enhance(
            notification: Notification,
            state: NavigationNotificationParser.NavigationState,
            context: Context?,
            forceRebuildForPromoted: Boolean = false
        ): CompatResult {
            val hasCustomViews = notification.contentView != null || notification.bigContentView != null
            if (hasCustomViews && !forceRebuildForPromoted) {
                applyExtrasInPlace(notification, state)
                return CompatResult(
                    applied = true,
                    rebuilt = false,
                    preservedRemoteViews = true,
                    progressStyleAttached = false,
                    notification = notification
                )
            }

            if (context == null) {
                applyExtrasInPlace(notification, state)
                return CompatResult(
                    applied = true,
                    rebuilt = false,
                    preservedRemoteViews = false,
                    progressStyleAttached = false,
                    notification = notification
                )
            }

            return rebuildWithPromotedAndProgressStyle(notification, state, context, forceRebuildForPromoted)
        }

        @JvmStatic
        fun applyExtrasInPlace(
            notification: Notification,
            state: NavigationNotificationParser.NavigationState
        ) {
            var extras = notification.extras
            if (extras == null) {
                extras = Bundle()
                notification.extras = extras
            }
            extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
            extras.putString(EXTRA_SHORT_CRITICAL_TEXT, state.chipText)
            extras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
            if (state.subContent.isNotEmpty() && extras.getCharSequence(Notification.EXTRA_SUB_TEXT).isNullOrEmpty()) {
                extras.putString(Notification.EXTRA_SUB_TEXT, state.subContent)
            }
            if (state.progressPercent >= 0) {
                extras.putInt(Notification.EXTRA_PROGRESS, state.progressPercent)
                extras.putInt(Notification.EXTRA_PROGRESS_MAX, 100)
                extras.putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, state.indeterminate)
            } else if (state.indeterminate) {
                extras.putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true)
            }
        }

        private fun rebuildWithPromotedAndProgressStyle(
            source: Notification,
            state: NavigationNotificationParser.NavigationState,
            context: Context,
            stripMiuiFocusExtras: Boolean = false
        ): CompatResult {
            try {
                val channelId = if (Build.VERSION.SDK_INT >= 26) {
                    try {
                        source.channelId
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }

                val builder = if (Build.VERSION.SDK_INT >= 26 && !channelId.isNullOrEmpty()) {
                    Notification.Builder(context, channelId)
                } else {
                    @Suppress("DEPRECATION")
                    Notification.Builder(context)
                }

                val mergedExtras = if (source.extras != null) Bundle(source.extras) else Bundle()
                // Remove stale text keys copied from source so setExtras() never clobbers
                // builder.setContentTitle/Text/SubText below.
                mergedExtras.remove(Notification.EXTRA_TITLE)
                mergedExtras.remove(Notification.EXTRA_TEXT)
                mergedExtras.remove(Notification.EXTRA_SUB_TEXT)
                mergedExtras.remove(Notification.EXTRA_BIG_TEXT)
                if (stripMiuiFocusExtras) {
                    mergedExtras.remove(HyperIslandPayload.EXTRA_FOCUS_PARAM)
                    mergedExtras.remove("miui.focus.param.custom")
                    mergedExtras.remove(HyperIslandPayload.EXTRA_FOCUS_PICS)
                    mergedExtras.remove(HyperIslandPayload.EXTRA_FOCUS_ACTIONS)
                    mergedExtras.remove("miui.focus.rv")
                    mergedExtras.remove("miui.focus.rvNight")
                    mergedExtras.remove("miui.focus.rv.night")
                    mergedExtras.remove("miui.focus.rvAod")
                    mergedExtras.remove("miui.focus.rvBar")
                }
                mergedExtras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                mergedExtras.putString(EXTRA_SHORT_CRITICAL_TEXT, state.chipText)
                mergedExtras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
                if (state.subContent.isNotEmpty()) {
                    mergedExtras.putString(Notification.EXTRA_SUB_TEXT, state.subContent)
                }
                if (state.progressPercent >= 0) {
                    mergedExtras.putInt(Notification.EXTRA_PROGRESS, state.progressPercent)
                    mergedExtras.putInt(Notification.EXTRA_PROGRESS_MAX, 100)
                    mergedExtras.putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, state.indeterminate)
                } else if (state.indeterminate) {
                    mergedExtras.putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true)
                }

                var badgeIcon: Icon? = null
                if (stripMiuiFocusExtras && state.modeIconKey.isNotEmpty() && state.modeIconKey != "nav") {
                    try {
                        badgeIcon = Icon.createWithBitmap(
                            HyperIslandPayload.drawNavBadgeBitmap(state.modeIconKey, state.accentColorHex)
                        )
                    } catch (_: Throwable) {
                    }
                }
                val smallIcon: Icon? = badgeIcon ?: try {
                    source.smallIcon
                } catch (_: Throwable) {
                    null
                }
                if (smallIcon != null) {
                    builder.setSmallIcon(smallIcon)
                } else {
                    @Suppress("DEPRECATION")
                    val legacyIcon = if (source.icon != 0) source.icon else android.R.drawable.ic_menu_compass
                    builder.setSmallIcon(legacyIcon)
                }

                try {
                    val largeIcon = source.getLargeIcon()
                    if (largeIcon != null) builder.setLargeIcon(largeIcon)
                } catch (_: Throwable) {
                }

                builder.setExtras(mergedExtras)

                builder.setContentTitle(state.title)
                    .setContentText(state.detail)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setColor(resolveAccentColor(state))
                    .setColorized(false)
                    .setGroupSummary(false)
                    .setCategory(source.category ?: Notification.CATEGORY_NAVIGATION)

                if (state.subContent.isNotEmpty()) {
                    builder.setSubText(state.subContent)
                }

                if (source.contentIntent != null) builder.setContentIntent(source.contentIntent)
                if (source.deleteIntent != null) builder.setDeleteIntent(source.deleteIntent)
                if (source.`when` > 0L) {
                    builder.setWhen(source.`when`)
                    builder.setShowWhen(true)
                }

                val actions = source.actions
                if (actions != null) {
                    for (action in actions) {
                        if (action != null) builder.addAction(action)
                    }
                }

                // Android 16+ (API 36) promoted ongoing & short critical text via reflection
                requestPromotion(builder, state)

                // Android 16+ Notification.ProgressStyle + Segment via reflection
                val progressStyleAttached = attachProgressStyle(builder, state)
                if (!progressStyleAttached && (state.progressPercent >= 0 || state.indeterminate)) {
                    builder.setProgress(
                        100,
                        if (state.progressPercent >= 0) state.progressPercent else 0,
                        state.indeterminate
                    )
                }

                val rebuilt = builder.build()
                val keepFlags = Notification.FLAG_ONGOING_EVENT or
                    Notification.FLAG_FOREGROUND_SERVICE or
                    Notification.FLAG_NO_CLEAR or
                    Notification.FLAG_ONLY_ALERT_ONCE
                rebuilt.flags = rebuilt.flags or (source.flags and keepFlags)
                applyExtrasInPlace(rebuilt, state)

                return CompatResult(
                    applied = true,
                    rebuilt = true,
                    preservedRemoteViews = false,
                    progressStyleAttached = progressStyleAttached,
                    notification = rebuilt
                )
            } catch (_: Throwable) {
                applyExtrasInPlace(source, state)
                return CompatResult(
                    applied = true,
                    rebuilt = false,
                    preservedRemoteViews = false,
                    progressStyleAttached = false,
                    notification = source
                )
            }
        }

        private fun resolveAccentColor(state: NavigationNotificationParser.NavigationState): Int {
            return try {
                if (state.accentColorHex.isNotBlank()) {
                    val color = Color.parseColor(state.accentColorHex) or 0xff000000.toInt()
                    if (LiveActivityPlatform.nativeSurface() == "三星 Now Bar" && Color.luminance(color) > 0.7f)
                        COLOR_PROGRESS else color
                } else {
                    COLOR_PROGRESS
                }
            } catch (_: Throwable) {
                COLOR_PROGRESS
            }
        }

        internal fun requestPromotion(builder: Notification.Builder, state: NavigationNotificationParser.NavigationState) {
            invokeBuilderBoolean(builder, "setRequestPromotedOngoing", true)
            if (state.chipText.isNotBlank()) invokeBuilderCharSequence(builder, "setShortCriticalText", state.chipText)
        }

        internal fun attachProgressStyle(
            builder: Notification.Builder,
            state: NavigationNotificationParser.NavigationState,
            tracker: Icon? = null,
            points: IntArray? = null
        ): Boolean {
            return try {
                val psClass = Class.forName("android.app.Notification\$ProgressStyle")
                val ps = psClass.getConstructor().newInstance()
                val segColor = resolveAccentColor(state)

                invokeOptional(ps, "setStyledByProgress", arrayOf(Boolean::class.javaPrimitiveType!!), true)
                if (tracker != null) invokeOptional(ps, "setProgressTrackerIcon", arrayOf(Icon::class.java), tracker)
                if (points != null && points.isNotEmpty()) runCatching {
                    val pointClass = Class.forName("android.app.Notification\$ProgressStyle\$Point")
                    val point = pointClass.getConstructor(Int::class.javaPrimitiveType)
                    for (position in points) {
                        if (position !in state.progressPercent + 1..99) continue
                        val marker = point.newInstance(position)
                        invokeOptional(marker, "setColor", arrayOf(Int::class.javaPrimitiveType!!), segColor)
                        invokeOptional(ps, "addProgressPoint", arrayOf(pointClass), marker)
                    }
                }
                if (state.progressPercent >= 0) {
                    invokeOptional(ps, "setProgress", arrayOf(Int::class.javaPrimitiveType!!), state.progressPercent)
                } else {
                    invokeOptional(ps, "setProgressIndeterminate", arrayOf(Boolean::class.javaPrimitiveType!!), true)
                }

                try {
                    val segClass = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
                    val seg = segClass.getConstructor(Int::class.javaPrimitiveType!!).newInstance(100)
                    invokeOptional(seg, "setColor", arrayOf(Int::class.javaPrimitiveType!!), segColor)
                    val added = invokeOptional(ps, "addProgressSegment", arrayOf(segClass), seg)
                    if (!added) {
                        invokeOptional(ps, "setProgressSegments", arrayOf(List::class.java), listOf(seg))
                    }
                } catch (_: Throwable) {
                }

                val setStyle = builder.javaClass.getMethod("setStyle", Notification.Style::class.java)
                setStyle.invoke(builder, ps)
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun invokeBuilderBoolean(builder: Notification.Builder, methodName: String, value: Boolean) {
            try {
                val m = builder.javaClass.getMethod(methodName, Boolean::class.javaPrimitiveType)
                m.invoke(builder, value)
            } catch (_: Throwable) {
            }
        }

        private fun invokeBuilderCharSequence(builder: Notification.Builder, methodName: String, value: String) {
            try {
                val m = builder.javaClass.getMethod(methodName, CharSequence::class.java)
                m.invoke(builder, value)
                return
            } catch (_: Throwable) {
            }
            try {
                val m = builder.javaClass.getMethod(methodName, String::class.java)
                m.invoke(builder, value)
            } catch (_: Throwable) {
            }
        }

        private fun invokeOptional(
            target: Any,
            methodName: String,
            paramTypes: Array<Class<*>>,
            arg: Any
        ): Boolean {
            return try {
                val m = target.javaClass.getMethod(methodName, *paramTypes)
                m.invoke(target, arg)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}
