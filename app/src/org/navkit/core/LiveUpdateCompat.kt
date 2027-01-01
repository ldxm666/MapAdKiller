package org.navkit.core

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan

/**
 * Cross-vendor Android 16+ Live Updates &amp; native notification fallback renderer.
 *
 * <p>Compiles cleanly against {@code compileSdk = android-34} without statically referencing
 * API 35/36 symbols ({@code Notification.ProgressStyle}, {@code Segment}, {@code Point},
 * {@code setRequestPromotedOngoing}, {@code setShortCriticalText}).
 *
 * <p>Supports all three cross-vendor non-OEM-custom routes cleanly:
 * <ul>
 *   <li>{@link #applyPromotedLiveUpdate}: Pure Android 16 {@code ProgressStyle} Live Updates with
 *       per-leg colored {@code Segment}s, transfer {@code Point}s, {@code setStyledByProgress(false)},
 *       maneuver/vehicle tracker icon, and strict promotion hygiene (NEVER attaches custom
 *       {@code RemoteViews} or {@code setColorized(true)}).</li>
 *   <li>{@link #applyNativeCustomRemoteViews}: Android 8–15 standalone dark-gradient
 *       {@code DecoratedCustomViewStyle} using {@link NativeIslandRemoteViews} (zero overlays).</li>
 *   <li>{@link #applyStandardRichNotification}: Universal rich {@code BigTextStyle} +
 *       {@code largeIcon} + progress bar fallback for embedded / legacy environments.</li>
 * </ul>
 */
class LiveUpdateCompat private constructor() {

    data class CompatResult(
        @JvmField val applied: Boolean,
        @JvmField val rebuilt: Boolean,
        @JvmField val preservedRemoteViews: Boolean,
        @JvmField val progressStyleAttached: Boolean,
        @JvmField val notification: Notification?
    )

    data class ProgressSegmentSpec(
        @JvmField val length: Int,
        @JvmField val color: Int
    )

    data class ProgressPointSpec(
        @JvmField val position: Int,
        @JvmField val color: Int
    )

    data class ProgressPlan(
        @JvmField val segments: List<ProgressSegmentSpec>,
        @JvmField val points: List<ProgressPointSpec>,
        @JvmField val progress: Int,
        @JvmField val indeterminate: Boolean
    )

    companion object {
        const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
        const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"
        private const val ORIGINAL = "nk.live.original."
        private const val WRITTEN = "nk.live.written."

        private const val COLOR_PROGRESS = 0xFF1A73E8.toInt()
        private const val COLOR_PROMOTED_ACCENT = 0xFF51F5D2.toInt()
        private const val COLOR_UNIT_SUFFIX = 0xFF8EEAD9.toInt()
        private const val COLOR_TITLE_WHITE = 0xFFF5FBFF.toInt()
        private const val COLOR_RELAY_TITLE_WHITE = 0xFFFAFAFC.toInt()
        private const val COLOR_DETAIL_MUTED = 0xFFAAC2CE.toInt()
        private const val COLOR_ETA_MUTED = 0xFF9BB5C2.toInt()
        private const val COLOR_CHIP_BG = 0xFF14383F.toInt()
        private const val COLOR_TRACK_REMAINING = 0xFF263846.toInt()
        private const val COLOR_TRACK_TRANSIT_PENDING = 0xFF2A3E4C.toInt()
        private const val MAX_PROGRESS_SEGMENTS = 8
        private val firstMetric = Regex("""^(?:前方\s*)?(\d+(?:\.\d+)?\s*(?:公里|千米|米|km|m|站|秒))""")
        private val durationMinutesRx = Regex("""(?:(\d{1,2})\s*小时)?\s*(\d{1,3})\s*(?:分钟|分|min)""")
        private val hoursOnlyRx = Regex("""(\d{1,2})\s*小时""")
        private val remainingDistTokenRx = Regex("""(?:剩余|剩)\s*\d+(?:\.\d+)?\s*(?:公里|千米|米|km|m)""")
        private val remainingTimeTokenRx = Regex("""(?:约|剩余|还需)?\s*(?:\d{1,2}\s*小时\s*)?\d{1,3}\s*(?:分钟|分|min)""")
        private val arrivalClockTokenRx = Regex("""(?:预计\s*)?(?:[01]?\d|2[0-3]):[0-5]\d(?:\s*到达)?""")
        private val boilerplateText = Regex(
            """^(?:高德地图|百度地图|腾讯地图)?(?:正在为您|持续为您|正在)?(?:驾车|步行|骑行|电动车|公交|地铁|打车|巡航)?导航(?:中)?(?:[>»。!！\s]*)$"""
        )

        /**
         * Android 16 **「03 接力（Relay）」** pure promoted Live Update builder
         * ({@code FLAG_PROMOTED_ONGOING}, ZERO {@code RemoteViews}, ZERO {@code setColorized(true)},
         * ZERO progress bar, ZERO bulky action row).
         *
         * <p>Matches the approved 03 Relay specification:
         * <ul>
         *   <li>Lavender purple accent {@code #C4ABFF} with crisp monochrome white {@code smallIcon}
         *       and rounded 48x48dp {@code NavigationArtwork.relayMark} {@code largeIcon}.</li>
         *   <li>When {@code relay.hasNext}: attaches {@link Notification.BigTextStyle} whose Line 1
         *       is soft {@code #B6B9C2} {@code relay.subtitle} and Line 2 is bold lavender
         *       {@code #C4ABFF} {@code 下一步 · <nextText>}.</li>
         *   <li>When {@code !relay.hasNext}: uses clean Standard promoted notification (no extra
         *       lines, no progress bar).</li>
         *   <li>Strictly hides {@code • 现在} ({@code setShowWhen(false)} +
         *       {@code EXTRA_SHOW_WHEN = false}) and attaches a {@code <= 6}-char plain-String
         *       {@code setShortCriticalText(relay.androidChip)}.</li>
         * </ul>
         *
         * @return {@code true} when {@link Notification.BigTextStyle} was attached (next-step line
         *         present), {@code false} for clean Standard promoted layout.
         */
        @JvmStatic
        @JvmOverloads
        fun applyPromotedRelay(
            context: Context,
            builder: Notification.Builder,
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData,
            relay: NavigationCardData.RelayPresentation? = null
        ): Boolean {
            clearCustomRemoteViews(builder)
            val resolvedRelay = relay ?: NavigationCardData.toRelayPresentation(card, state)
            val isHost = EmbeddedSettingsPolicy.isHostPackage(context.packageName)

            val extras = runCatching { builder.extras }.getOrNull()
            if (extras != null) {
                stripMiuiFocusKeys(extras)
                extras.remove(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS)
                extras.remove(Notification.EXTRA_PROGRESS)
                extras.remove(Notification.EXTRA_PROGRESS_MAX)
                extras.remove(Notification.EXTRA_PROGRESS_INDETERMINATE)
                extras.remove(Notification.EXTRA_SHOW_WHEN)
                extras.remove(Notification.EXTRA_SHOW_CHRONOMETER)
                extras.remove(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
                extras.remove(Notification.EXTRA_BIG_TEXT)
                extras.remove(Notification.EXTRA_TITLE_BIG)
                extras.remove(Notification.EXTRA_SUMMARY_TEXT)
                extras.remove(Notification.EXTRA_TEMPLATE)
                extras.remove(Notification.EXTRA_LARGE_ICON)
                extras.remove(Notification.EXTRA_LARGE_ICON_BIG)
            }

            val chip = ColorOsFluidCloudAdapter.sanitizeChipText(
                resolvedRelay.androidChip.ifBlank { card.pillChip(includeSource = false) }.ifBlank { state.chipText },
                maxCodePoints = 6
            )
            val sub = formatRelaySubText(context, state, card, resolvedRelay)
            val useStructured = isHost || card.source.isNotBlank() || relay != null
            val headline: CharSequence = if (useStructured) {
                formatRelayTitle(resolvedRelay, state, card)
            } else {
                state.title.ifBlank { resolvedRelay.title }
            }
            val bodyLine: CharSequence = if (useStructured) {
                formatRelaySubtitle(resolvedRelay, state)
            } else {
                state.detail.ifBlank { resolvedRelay.subtitle }
            }

            val smallIcon = runCatching {
                Icon.createWithBitmap(
                    NavigationArtwork.relaySmallIcon(resolvedRelay.iconKey.ifBlank { card.symbol }, 64, Color.WHITE)
                )
            }.getOrNull()
            if (smallIcon != null) {
                builder.setSmallIcon(smallIcon)
            }

            val markBmp = runCatching {
                NavigationArtwork.relayMark(card, resolvedRelay, 192)
            }.getOrNull()
            if (markBmp != null) {
                builder.setLargeIcon(markBmp)
            }

            builder.setContentTitle(headline)
                .setContentText(bodyLine)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setColor(NavigationArtwork.COLOR_RELAY_ACCENT)
                .setColorized(false)
                .setGroupSummary(false)
                .setCategory(Notification.CATEGORY_NAVIGATION)
                .setProgress(0, 0, false)

            if (sub.isNotBlank()) {
                builder.setSubText(sub)
            }

            val attachBigText = resolvedRelay.hasNext && resolvedRelay.nextText.isNotBlank()
            if (attachBigText) {
                val bigText = formatRelayBigText(bodyLine, resolvedRelay.nextText.trim())
                builder.setStyle(Notification.BigTextStyle().bigText(bigText))
            } else {
                builder.setStyle(null)
            }

            if (extras != null) {
                extras.putBoolean(Notification.EXTRA_SHOW_WHEN, false)
                extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                if (chip.isNotEmpty()) {
                    extras.putString(EXTRA_SHORT_CRITICAL_TEXT, chip)
                }
                extras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
                if (sub.isNotBlank()) {
                    extras.putCharSequence(Notification.EXTRA_SUB_TEXT, sub)
                }
            }
            builder.setShowWhen(false)
            runCatching { builder.setUsesChronometer(false) }
            runCatching { builder.setChronometerCountDown(false) }

            invokeBuilderBoolean(builder, "setRequestPromotedOngoing", true)
            if (chip.isNotEmpty()) {
                invokeBuilderCharSequence(builder, "setShortCriticalText", chip)
            }
            return attachBigText
        }

        private fun formatRelaySubText(
            context: Context?,
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData,
            relay: NavigationCardData.RelayPresentation
        ): String {
            val hostPkg = context?.packageName
            val cleanHeader = relay.header.trim()
            if (!EmbeddedSettingsPolicy.isHostPackage(hostPkg)) {
                val src = card.source.trim()
                if (src.isNotEmpty() && cleanHeader.isNotEmpty()) {
                    return "$src · $cleanHeader"
                }
                if (state.subContent.isNotBlank()) return state.subContent
            }
            return cleanHeader.ifBlank { state.mode.label.trim() }.ifBlank { "实时导航" }
        }

        private fun formatRelayTitle(
            relay: NavigationCardData.RelayPresentation,
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): CharSequence {
            val raw = relay.title.trim().ifBlank { buildPlainHeadline(card) }.ifBlank { state.title }
            if (raw.isEmpty()) return raw
            return SpannableString(raw).apply {
                setSpan(RelativeSizeSpan(1.12f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(COLOR_RELAY_TITLE_WHITE), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        private fun formatRelaySubtitle(
            relay: NavigationCardData.RelayPresentation,
            state: NavigationNotificationParser.NavigationState
        ): CharSequence {
            val raw = relay.subtitle.trim()
                .takeUnless { isBoilerplateLine(it) }
                ?: state.detail.trim().takeUnless { isBoilerplateLine(it) }
                ?: ""
            if (raw.isEmpty()) return ""
            return SpannableString(raw).apply {
                setSpan(ForegroundColorSpan(NavigationArtwork.COLOR_RELAY_SOFT), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        private fun formatRelayBigText(subtitleLine: CharSequence, nextText: String): CharSequence {
            val sb = SpannableStringBuilder()
            if (subtitleLine.isNotEmpty()) {
                sb.append(subtitleLine)
                sb.append('\n')
            }
            val nextStart = sb.length
            sb.append("下一步 · ").append(nextText)
            val nextEnd = sb.length
            sb.setSpan(RelativeSizeSpan(1.06f), nextStart, nextEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), nextStart, nextEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(NavigationArtwork.COLOR_RELAY_ACCENT), nextStart, nextEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return sb
        }

        /**
         * Pure Android 16 promoted Live Update builder ({@code RenderRoute.ANDROID_LIVE_UPDATE}).
         *
         * <p>Dispatches by {@code islandStyle}:
         * <ul>
         *   <li>{@link LiveActivityConfig#STYLE_RELAY} (default): delegates to
         *       {@link #applyPromotedRelay} (03 接力 lavender {@code BigTextStyle} / {@code Standard}).</li>
         *   <li>{@link LiveActivityConfig#STYLE_PROGRESS} (and non-Relay styles): builds Android 16
         *       {@code ProgressStyle} with colored {@code Segment}s, {@code setStyledByProgress(false)},
         *       and 2:1 landscape vehicle capsule {@code trackerIcon}.</li>
         * </ul>
         *
         * <p>Strict promotion hygiene: NEVER attaches custom {@code RemoteViews} or
         * {@code setColorized(true)}.
         *
         * @return {@code true} when a promoted style ({@code BigTextStyle} in Relay or
         *         {@code ProgressStyle} in Progress mode) was attached cleanly.
         */
        @JvmStatic
        @JvmOverloads
        fun applyPromotedLiveUpdate(
            context: Context,
            builder: Notification.Builder,
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData,
            largeIcon: Bitmap? = null,
            smallIcon: Icon? = null,
            points: IntArray? = null,
            islandStyle: Int = LiveActivityConfig.islandStyle()
        ): Boolean {
            if (LiveActivityConfig.normalizeStyle(islandStyle) == LiveActivityConfig.STYLE_RELAY) {
                return applyPromotedRelay(context, builder, state, card)
            }
            // Ensure no stale custom RemoteViews or MIUI custom focus keys disqualify promotion.
            clearCustomRemoteViews(builder)
            runCatching { stripMiuiFocusKeys(builder.extras) }

            val chip = ColorOsFluidCloudAdapter.sanitizeChipText(
                card.pillChip(includeSource = false).ifBlank { state.chipText },
                maxCodePoints = 7
            )
            val sub = formatPromotedSubText(context, state, card)
            val headline = formatPromotedTitle(state, card)
            val body = formatPromotedBody(state, card, sub)
            val remainingMins = extractRemainingMinutes(state, card)

            val resolvedSmallIcon = smallIcon ?: runCatching {
                Icon.createWithBitmap(NavigationArtwork.pillIcon(card.symbol, 64, Color.WHITE))
            }.getOrNull()
            if (resolvedSmallIcon != null) {
                builder.setSmallIcon(resolvedSmallIcon)
            }
            val heroBmp = largeIcon ?: runCatching {
                NavigationArtwork.promotedLargeIcon(card, 192)
            }.getOrNull()
            if (heroBmp != null) {
                builder.setLargeIcon(heroBmp)
            }

            builder.setContentTitle(headline)
                .setContentText(body)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setColor(COLOR_PROMOTED_ACCENT)
                .setColorized(false)
                .setGroupSummary(false)
                .setCategory(Notification.CATEGORY_NAVIGATION)

            if (sub.isNotBlank()) {
                builder.setSubText(sub)
            }

            val extras = runCatching { builder.extras }.getOrNull()
            if (extras != null) {
                extras.remove(Notification.EXTRA_SHOW_WHEN)
                extras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                if (chip.isNotEmpty()) {
                    extras.putString(EXTRA_SHORT_CRITICAL_TEXT, chip)
                }
                extras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
            }
            applyHeaderCountdown(builder, extras, remainingMins, fallbackWhen = 0L)

            invokeBuilderBoolean(builder, "setRequestPromotedOngoing", true)
            if (chip.isNotEmpty()) {
                invokeBuilderCharSequence(builder, "setShortCriticalText", chip)
            }

            val rawPlan = buildProgressPlan(state, card, points)
            val visualPlan = upgradeVisualProgressPlan(rawPlan)
            val startIcon = runCatching {
                Icon.createWithBitmap(NavigationArtwork.startDotIcon(44))
            }.getOrNull()
            val trackerIcon = runCatching {
                Icon.createWithBitmap(NavigationArtwork.landscapeTrackerIcon(card.navMode, card.symbol, 120, 60))
            }.getOrNull()
            val endIcon = runCatching {
                Icon.createWithBitmap(NavigationArtwork.endPinIcon(52))
            }.getOrNull()

            val attached = attachProgressPlan(builder, visualPlan, trackerIcon, endIcon, startIcon)
            if (!attached) {
                builder.setStyle(Notification.BigTextStyle().bigText(formatExpandedCardText(state, card)))
                if (!visualPlan.indeterminate && visualPlan.progress in 0..100) {
                    builder.setProgress(100, visualPlan.progress, false)
                } else if (state.indeterminate) {
                    builder.setProgress(100, 0, true)
                }
            }
            return attached
        }

        /**
         * Builds a deterministic 100-unit {@link ProgressPlan} for Android 16 {@code ProgressStyle}:
         * - Multi-leg combo ({@code card.legs.size >= 2}): per-leg colored {@code Segment}s
         *   (completed {@code #398B83}, active {@code #60FADD}, pending {@code #354957}) summing
         *   strictly to {@code 100}, with boundary transfer {@code Point}s and tracker positioned
         *   inside the active leg.
         * - Driving / single-leg: 1–2 colored {@code Segment}s ({@code #51F5D2} / {@code #354957})
         *   summing to {@code 100}, optional maneuver {@code Point}s, or indeterminate when no
         *   route percentage is known.
         */
        @JvmStatic
        @JvmOverloads
        fun buildProgressPlan(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData,
            extraPoints: IntArray? = null
        ): ProgressPlan {
            if (card.legs.size >= 2) {
                val window = NavigationSymbols.visibleLegWindow(card.legs, card.currentLeg, MAX_PROGRESS_SEGMENTS)
                val count = (window.last - window.first + 1).coerceAtLeast(1)
                val activeLeg = card.currentLeg.coerceIn(0, card.legs.lastIndex)

                val baseLen = 100 / count
                val remainder = 100 % count
                val segments = ArrayList<ProgressSegmentSpec>(count)
                val boundaryPoints = ArrayList<ProgressPointSpec>((count - 1).coerceAtLeast(0))

                var cursor = 0
                var activeStart = 0
                var activeLen = baseLen
                for (slot in 0 until count) {
                    val legIdx = window.first + slot
                    val segLen = baseLen + if (slot < remainder) 1 else 0
                    val color = when {
                        legIdx < activeLeg -> NavigationSymbols.COLOR_RAIL_DONE_LINE
                        legIdx == activeLeg -> NavigationSymbols.COLOR_RAIL_CURRENT_BG
                        else -> NavigationSymbols.COLOR_RAIL_PENDING_LINE
                    }
                    segments.add(ProgressSegmentSpec(length = segLen, color = color))
                    if (legIdx == activeLeg) {
                        activeStart = cursor
                        activeLen = segLen
                    }
                    cursor += segLen
                    if (slot < count - 1 && cursor in 1..99) {
                        val ptColor = when {
                            legIdx < activeLeg -> NavigationSymbols.COLOR_RAIL_DONE_FG
                            legIdx == activeLeg -> NavigationSymbols.COLOR_RAIL_CURRENT_BG
                            else -> NavigationSymbols.COLOR_RAIL_PENDING_FG
                        }
                        boundaryPoints.add(ProgressPointSpec(position = cursor, color = ptColor))
                    }
                }

                val explicit = card.progressPercent.takeIf { it in 0..100 }
                    ?: state.progressPercent.takeIf { it in 0..100 }
                val progress = if (explicit != null && explicit in activeStart..(activeStart + activeLen)) {
                    explicit
                } else {
                    (activeStart + (activeLen / 2).coerceAtLeast(1)).coerceIn(0, 100)
                }

                return ProgressPlan(
                    segments = segments,
                    points = boundaryPoints,
                    progress = progress,
                    indeterminate = false
                )
            }

            val pct = card.progressPercent.takeIf { it in 0..100 }
                ?: state.progressPercent.takeIf { it in 0..100 }
                ?: -1
            if (pct in 0..100) {
                val segments = when (pct) {
                    0 -> listOf(ProgressSegmentSpec(100, NavigationSymbols.COLOR_RAIL_PENDING_LINE))
                    100 -> listOf(ProgressSegmentSpec(100, NavigationSymbols.COLOR_MINT_METRIC))
                    else -> listOf(
                        ProgressSegmentSpec(pct, NavigationSymbols.COLOR_MINT_METRIC),
                        ProgressSegmentSpec(100 - pct, NavigationSymbols.COLOR_RAIL_PENDING_LINE)
                    )
                }
                val pts = (extraPoints ?: intArrayOf())
                    .filter { it in (pct + 1)..99 }
                    .distinct()
                    .map { ProgressPointSpec(it, NavigationSymbols.COLOR_MINT_ACTIVE) }
                return ProgressPlan(
                    segments = segments,
                    points = pts,
                    progress = pct,
                    indeterminate = false
                )
            }

            return ProgressPlan(
                segments = listOf(ProgressSegmentSpec(100, NavigationSymbols.COLOR_MINT_METRIC)),
                points = emptyList(),
                progress = 0,
                indeterminate = true
            )
        }

        /**
         * Android 8–15 standalone native custom dark-gradient card via
         * {@link Notification.DecoratedCustomViewStyle} ({@code RenderRoute.NATIVE_CUSTOM_REMOTE_VIEWS}).
         *
         * <p>Zero floating windows or {@code SYSTEM_ALERT_WINDOW}. Returns {@code false} cleanly
         * when {@code context} does not own our compiled XML layouts (e.g. embedded APK).
         */
        @JvmStatic
        fun applyNativeCustomRemoteViews(
            context: Context,
            builder: Notification.Builder,
            card: NavigationCardData
        ): Boolean {
            if (!NativeIslandRemoteViews.isAvailable(context)) return false
            val views = NativeIslandRemoteViews.buildAll(context, card) ?: return false

            val headline = buildPlainHeadline(card)
            val summary = card.road.ifBlank { card.detail }
            val sub = card.headerText(compact = false)

            builder.setStyle(Notification.DecoratedCustomViewStyle())
                .setCustomContentView(views.compact)
                .setCustomBigContentView(views.expanded)
                .setContentTitle(headline)
                .setContentText(summary)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_NAVIGATION)

            if (sub.isNotBlank()) {
                builder.setSubText(sub)
            }
            return true
        }

        /**
         * Universal standard rich notification fallback ({@code RenderRoute.STANDARD_RICH_NOTIFICATION})
         * using structured {@link Notification.BigTextStyle}, {@code largeIcon}, and progress bar.
         */
        @JvmStatic
        @JvmOverloads
        fun applyStandardRichNotification(
            context: Context,
            builder: Notification.Builder,
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData,
            largeIcon: Bitmap? = null
        ) {
            val heroBmp = largeIcon ?: runCatching {
                NavigationArtwork.iconForCard(card, 224, withDarkTileBackdrop = true)
            }.getOrNull()
            if (heroBmp != null) {
                builder.setLargeIcon(heroBmp)
            }

            val headline = formatCardTitle(state, card)
            val summary = formatCardBody(state, card)
            val expandedText = formatExpandedCardText(state, card)
            val sub = card.headerText(compact = false).ifBlank { state.subContent }

            builder.setContentTitle(headline)
                .setContentText(summary)
                .setStyle(Notification.BigTextStyle().bigText(expandedText))
                .setColor(resolveCardAccentColor(state, card))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_NAVIGATION)

            if (sub.isNotBlank()) {
                builder.setSubText(sub)
            }

            val pct = card.progressPercent.takeIf { it in 0..100 }
                ?: state.progressPercent.takeIf { it in 0..100 }
                ?: -1
            if (pct in 0..100) {
                builder.setProgress(100, pct, false)
            } else if (state.indeterminate) {
                builder.setProgress(100, 0, true)
            }
        }

        /** Some map services reuse their Notification. Do not feed our old source/mode back into parsing. */
        internal fun restoreOriginalText(extras: Bundle) {
            for (key in arrayOf(Notification.EXTRA_SUB_TEXT, Notification.EXTRA_TEXT)) {
                if (!extras.containsKey(WRITTEN + key)) continue
                if (extras.getCharSequence(key)?.toString() == extras.getString(WRITTEN + key)) {
                    val original = extras.getCharSequence(ORIGINAL + key)
                    if (original != null) extras.putCharSequence(key, original) else extras.remove(key)
                }
                extras.remove(ORIGINAL + key)
                extras.remove(WRITTEN + key)
            }
        }

        private fun putDisplayText(extras: Bundle, key: String, value: String) {
            val original = extras.getCharSequence(key)
            if (original?.toString() == value) return
            extras.putCharSequence(ORIGINAL + key, original)
            extras.putString(WRITTEN + key, value)
            extras.putString(key, value)
        }

        internal fun labelNative(
            notification: Notification, pkg: String, state: NavigationNotificationParser.NavigationState,
            fontScale: Float, nativeChip: Boolean
        ) {
            val source = NavigationSource.fromPackage(pkg) ?: return
            val extras = notification.extras ?: return
            val previous = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
            if (!previous.startsWith(source.fullName)) {
                val label = source.fullName + " · " + state.mode.label
                putDisplayText(
                    extras, Notification.EXTRA_SUB_TEXT,
                    if (previous.isBlank()) label else "$label · $previous"
                )
            }
            if (nativeChip) {
                val current = extras.getCharSequence(EXTRA_SHORT_CRITICAL_TEXT)?.toString().orEmpty()
                val chip = NavigationPresentation.shortText(source, current.ifBlank { state.chipText }, fontScale)
                extras.putString(EXTRA_SHORT_CRITICAL_TEXT, chip)
            }
        }

        // Keep a standard Live Update template. A custom RemoteViews or BigPictureStyle
        // would make the Android 16 notification ineligible for promotion.
        internal fun title(state: NavigationNotificationParser.NavigationState): CharSequence {
            val metric = firstMetric.find(state.title)?.groups?.get(1)?.range ?: return state.title
            return SpannableString(state.title).apply {
                setSpan(StyleSpan(android.graphics.Typeface.BOLD), metric.first, metric.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(NavigationSymbols.COLOR_MINT_METRIC), metric.first, metric.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        private fun buildPlainHeadline(card: NavigationCardData): String {
            if (card.metric.isNotBlank()) {
                return buildString {
                    append(card.metric.trim())
                    append(card.unit.trim())
                    if (card.instruction.isNotBlank()) append(card.instruction.trim())
                }
            }
            return card.instruction.ifBlank { card.mode }.ifBlank { "导航中" }
        }

        private fun isSameHostApp(context: Context?, card: NavigationCardData): Boolean {
            val hostPkg = context?.packageName ?: return false
            if (EmbeddedSettingsPolicy.isHostPackage(hostPkg)) return true
            val src = NavigationSource.fromPackage(hostPkg)
            return src != null && (card.source == src.fullName || card.sourceShortName == src.shortName)
        }

        private fun formatPromotedSubText(
            context: Context?,
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): String {
            val hostPkg = context?.packageName
            if (!EmbeddedSettingsPolicy.isHostPackage(hostPkg)) {
                if (state.subContent.isNotBlank()) return state.subContent
                return card.headerText(compact = false)
            }
            val rawMode = card.mode.trim().ifBlank { state.mode.label.trim() }
            val modeLabel = when (rawMode) {
                "驾车" -> "驾车导航"
                "步行" -> "步行导航"
                "骑行" -> "骑行导航"
                "电动车" -> "电动车导航"
                "打车" -> "打车行程"
                "巡航" -> "巡航模式"
                "" -> "实时导航"
                else -> rawMode
            }
            return if (card.hasTimelineRail) {
                "$modeLabel · 第 ${card.currentLeg + 1}/${card.legs.size} 段"
            } else {
                modeLabel
            }
        }

        private fun extractRemainingMinutes(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): Int {
            val sources = arrayOf(card.detail, state.subContent, state.detail)
            for (src in sources) {
                if (src.isBlank()) continue
                val m = durationMinutesRx.find(src)
                if (m != null) {
                    val h = m.groupValues[1].toIntOrNull() ?: 0
                    val min = m.groupValues[2].toIntOrNull() ?: 0
                    val total = h * 60 + min
                    if (total in 1..720) return total
                }
                val hOnly = hoursOnlyRx.find(src)
                if (hOnly != null) {
                    val h = hOnly.groupValues[1].toIntOrNull() ?: 0
                    if (h in 1..12) return h * 60
                }
            }
            return -1
        }

        private fun applyHeaderCountdown(
            builder: Notification.Builder,
            extras: Bundle?,
            remainingMinutes: Int,
            fallbackWhen: Long
        ) {
            if (remainingMinutes > 0) {
                val targetMs = System.currentTimeMillis() + remainingMinutes * 60_000L
                builder.setWhen(targetMs)
                builder.setShowWhen(true)
                builder.setUsesChronometer(true)
                builder.setChronometerCountDown(true)
                if (extras != null) {
                    extras.putBoolean(Notification.EXTRA_SHOW_WHEN, true)
                    extras.putBoolean(Notification.EXTRA_SHOW_CHRONOMETER, true)
                    extras.putBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, true)
                }
            } else {
                if (fallbackWhen > 0L) builder.setWhen(fallbackWhen)
                builder.setUsesChronometer(false)
                builder.setChronometerCountDown(false)
                builder.setShowWhen(false)
                if (extras != null) {
                    extras.putBoolean(Notification.EXTRA_SHOW_WHEN, false)
                    extras.remove(Notification.EXTRA_SHOW_CHRONOMETER)
                    extras.remove(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
                }
            }
        }

        private fun isBoilerplateLine(raw: String): Boolean {
            val s = raw.trim()
            if (s.isEmpty()) return true
            if (boilerplateText.matches(s)) return true
            return s.contains("正在为您导航") || s.contains("持续为您导航") ||
                s == "正在导航" || s == "导航中"
        }

        private fun formatPromotedTitle(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): CharSequence {
            val sb = SpannableStringBuilder()
            val metric = card.metric.trim()
            val unit = card.unit.trim()
            val inst = card.instruction.trim()

            if (metric.isNotEmpty()) {
                val hasTrailingAfter = !card.isTransitOrCombo && unit.endsWith("后") && unit.length > 1
                val coreMetric = if (hasTrailingAfter) {
                    metric + unit.removeSuffix("后")
                } else if (card.isTransitOrCombo && unit == "站") {
                    "${metric}站"
                } else {
                    metric + unit
                }

                val mStart = sb.length
                sb.append(coreMetric)
                val mEnd = sb.length
                sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), mStart, mEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(1.28f), mStart, mEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(COLOR_PROMOTED_ACCENT), mStart, mEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

                if (hasTrailingAfter) {
                    val uStart = sb.length
                    sb.append("后")
                    val uEnd = sb.length
                    sb.setSpan(RelativeSizeSpan(0.90f), uStart, uEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(COLOR_UNIT_SUFFIX), uStart, uEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                val suffix = when {
                    card.isTransitOrCombo && unit == "站" -> buildString {
                        if (inst.isNotEmpty()) append(" ").append(inst)
                        val roadClean = card.road.trim().removeSuffix("下车").trim()
                        if (roadClean.isNotEmpty() && !inst.contains(roadClean)) {
                            append(" · ").append(roadClean)
                        }
                    }
                    inst.isNotEmpty() -> " $inst"
                    else -> ""
                }
                if (suffix.isNotEmpty()) {
                    val sStart = sb.length
                    sb.append(suffix)
                    val sEnd = sb.length
                    sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), sStart, sEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(1.08f), sStart, sEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(COLOR_TITLE_WHITE), sStart, sEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                return sb
            }
            return title(state)
        }

        /**
         * Exploits HyperOS 3 `PromotedNotificationParamUtils:124` (`@id/text` `maxLines = 3`) and
         * Binder-safe `ParcelableSpan`s (`ForegroundColorSpan`, `BackgroundColorSpan`, `StyleSpan`):
         * - Line 1: Bold `#F5FBFF` road/station (`进入 柳岸路` / `人民公园站下车`) + muted lane / next-turn hint.
         * - Line 2: Styled inline KPI chips (` 剩 5.2公里 ` ` 约 12分钟 ` `预计 20:38`) OR colored 5-stage
         *   transit rail (`步行 › ` **` 2号线 `** ` › 换乘 › 101路 › 步行`).
         * - Line 3 (transit only when extra ETA/next-leg note exists): muted summary line.
         */
        private fun formatPromotedBody(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData,
            subText: String = ""
        ): CharSequence {
            val sb = SpannableStringBuilder()
            val roadRaw = card.road.trim().takeUnless { isBoilerplateLine(it) }.orEmpty()
            val detailPool = listOf(card.detail, state.subContent, state.detail)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !isBoilerplateLine(it) && it != subText }
                .distinct()
                .joinToString(" · ")

            // Line 1: Primary road / station + optional lane or following-turn hint
            val roadDisplay = when {
                roadRaw.isEmpty() -> ""
                card.isTransitOrCombo -> roadRaw
                roadRaw.startsWith("进入") || roadRaw.startsWith("沿") || roadRaw.startsWith("前往") -> roadRaw
                else -> "进入 $roadRaw"
            }
            if (roadDisplay.isNotEmpty()) {
                val s = sb.length
                sb.append(roadDisplay)
                sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(COLOR_TITLE_WHITE), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            val hintParts = ArrayList<String>(2)
            val lane = state.laneGuidance.trim().takeUnless { isBoilerplateLine(it) }.orEmpty()
            if (lane.isNotEmpty() && !roadDisplay.contains(lane)) hintParts.add(lane)
            val followPrefix = card.detail.split("·").map { it.trim() }
                .firstOrNull { it.startsWith("随后") }
            if (!followPrefix.isNullOrEmpty() && !roadDisplay.contains(followPrefix)) {
                hintParts.add(followPrefix)
            }
            if (hintParts.isNotEmpty()) {
                val s = sb.length
                if (sb.isNotEmpty()) sb.append(" · ")
                sb.append(hintParts.joinToString(" · "))
                sb.setSpan(ForegroundColorSpan(COLOR_DETAIL_MUTED), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            // Line 2 (Multi-stage transit): Colored 5-stage rail with BackgroundColorSpan active chip
            if (card.hasTimelineRail) {
                val window = NavigationSymbols.visibleLegWindow(card.legs, card.currentLeg, 5)
                val labels = window.map { idx ->
                    val prev = card.legs.getOrNull(idx - 1)?.mode
                    val next = card.legs.getOrNull(idx + 1)?.mode
                    idx to NavigationSymbols.labelForLeg(card.legs[idx], prev, next)
                }.filter { it.second.isNotBlank() }
                if (labels.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    labels.forEachIndexed { pos, (legIdx, label) ->
                        if (pos > 0) {
                            val sepStart = sb.length
                            sb.append(" › ")
                            sb.setSpan(ForegroundColorSpan(COLOR_ETA_MUTED), sepStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        val tokenStart = sb.length
                        if (legIdx == card.currentLeg) {
                            sb.append(" ").append(label).append(" ")
                            sb.setSpan(BackgroundColorSpan(COLOR_CHIP_BG), tokenStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), tokenStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            sb.setSpan(ForegroundColorSpan(NavigationSymbols.COLOR_RAIL_CURRENT_BG), tokenStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        } else {
                            sb.append(label)
                            sb.setSpan(ForegroundColorSpan(COLOR_DETAIL_MUTED), tokenStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                }
            }

            // Line 2 (Driving/Walk/Bike) or Line 3 (Transit): Styled KPI chips (remaining dist / time / ETA)
            val remDistToken = remainingDistTokenRx.find(detailPool)?.value
                ?.replace("剩余 ", "剩 ")?.replace("剩余", "剩 ")?.replace(Regex("\\s+"), " ")?.trim()
            val remTimeToken = remainingTimeTokenRx.find(detailPool)?.value
                ?.replace("剩余", "约")?.replace("还需", "约")?.replace(Regex("\\s+"), " ")?.trim()
                ?.let { if (it.startsWith("约")) it else "约 $it" }
            val etaClockToken = arrivalClockTokenRx.find(detailPool)?.value?.trim()
                ?.let { if (it.startsWith("预计")) it else "预计 $it" }

            if (!remDistToken.isNullOrEmpty() || !remTimeToken.isNullOrEmpty() || !etaClockToken.isNullOrEmpty()) {
                if (sb.isNotEmpty()) sb.append('\n')
                var appendedChip = false
                if (!remDistToken.isNullOrEmpty()) {
                    appendKpiChip(sb, remDistToken)
                    appendedChip = true
                }
                if (!remTimeToken.isNullOrEmpty()) {
                    if (appendedChip) sb.append("  ")
                    appendKpiChip(sb, remTimeToken)
                    appendedChip = true
                }
                if (!etaClockToken.isNullOrEmpty()) {
                    if (appendedChip) sb.append("  ")
                    val s = sb.length
                    sb.append(etaClockToken)
                    sb.setSpan(ForegroundColorSpan(COLOR_ETA_MUTED), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else {
                // Fallback non-boilerplate detail snippet when no numeric KPI tokens exist
                val plainExtra = card.detail.trim()
                    .takeUnless { isBoilerplateLine(it) || it == roadRaw || it == followPrefix }
                    .orEmpty()
                if (plainExtra.isNotEmpty() && !sb.toString().contains(plainExtra)) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    val s = sb.length
                    sb.append(plainExtra)
                    sb.setSpan(ForegroundColorSpan(COLOR_DETAIL_MUTED), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }

            if (sb.isEmpty()) {
                val fallback = state.detail.trim().takeUnless { isBoilerplateLine(it) }
                    ?: state.route.trim().takeUnless { isBoilerplateLine(it) }
                    ?: card.mode.trim().ifBlank { state.mode.label.trim() }.ifBlank { "实时导航" }
                sb.append(fallback)
                sb.setSpan(ForegroundColorSpan(COLOR_DETAIL_MUTED), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return sb
        }

        private fun appendKpiChip(sb: SpannableStringBuilder, text: String) {
            val start = sb.length
            sb.append(" ").append(text).append(" ")
            val end = sb.length
            sb.setSpan(BackgroundColorSpan(COLOR_CHIP_BG), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(NavigationSymbols.COLOR_MINT_HERO), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        /**
         * Visual upgrade layer for Android 16 `ProgressStyle` (keeps `buildProgressPlan()` untouched
         * for unit tests):
         * - Emits **ZERO `ProgressStyle.Point`s** because Android 16 renders `Point` as oversized
         *   `12dp × 12dp` sharp 2dp-corner squares (`■`).
         * - Multi-leg transit keeps gap-separated per-leg colored pill segments (`#398B83` done,
         *   `#60FADD` active, `#2A3E4C` pending).
         * - Driving / single-leg uses 2 sleek pill segments (`#51F5D2` completed + `#263846` remaining).
         */
        private fun upgradeVisualProgressPlan(plan: ProgressPlan): ProgressPlan {
            if (plan.segments.size >= 3) {
                val cleanSegs = plan.segments.map { seg ->
                    val col = if (seg.color == NavigationSymbols.COLOR_RAIL_PENDING_LINE) {
                        COLOR_TRACK_TRANSIT_PENDING
                    } else {
                        seg.color
                    }
                    ProgressSegmentSpec(seg.length, col)
                }
                return ProgressPlan(
                    segments = cleanSegs,
                    points = emptyList(),
                    progress = plan.progress.coerceIn(0, 100),
                    indeterminate = false
                )
            }

            val pct = if (plan.indeterminate) 18 else plan.progress.coerceIn(0, 100)
            if (pct >= 100) {
                return ProgressPlan(
                    segments = listOf(ProgressSegmentSpec(100, COLOR_PROMOTED_ACCENT)),
                    points = emptyList(),
                    progress = 100,
                    indeterminate = false
                )
            }
            val completed = pct.coerceIn(8, 94)
            val remaining = (100 - completed).coerceAtLeast(1)
            return ProgressPlan(
                segments = listOf(
                    ProgressSegmentSpec(completed, COLOR_PROMOTED_ACCENT),
                    ProgressSegmentSpec(remaining, COLOR_TRACK_REMAINING)
                ),
                points = emptyList(),
                progress = completed,
                indeterminate = false
            )
        }

        private fun formatCardTitle(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): CharSequence {
            if (card.metric.isNotBlank()) {
                val m = card.metric.trim()
                val u = card.unit.trim()
                val inst = card.instruction.trim()
                val raw = m + u + inst
                val highlightEnd = (m.length + u.length).coerceAtMost(raw.length)
                return SpannableString(raw).apply {
                    if (highlightEnd > 0) {
                        setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, highlightEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        setSpan(ForegroundColorSpan(NavigationSymbols.COLOR_MINT_METRIC), 0, highlightEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }
            return title(state)
        }

        private fun formatCardBody(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): String {
            return listOf(card.road, card.detail)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(" · ")
                .ifBlank { state.detail }
        }

        private fun formatExpandedCardText(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): String {
            val lines = ArrayList<String>(3)
            val primary = card.road.trim()
            val detail = card.detail.trim()
            if (primary.isNotEmpty()) lines.add(primary)
            if (detail.isNotEmpty() && detail != primary) lines.add(detail)
            if (card.hasTimelineRail) {
                val window = NavigationSymbols.visibleLegWindow(card.legs, card.currentLeg, 5)
                val chain = window.map { idx ->
                    val prev = card.legs.getOrNull(idx - 1)?.mode
                    val next = card.legs.getOrNull(idx + 1)?.mode
                    val label = NavigationSymbols.labelForLeg(card.legs[idx], prev, next)
                    if (idx == card.currentLeg) "[$label]" else label
                }.filter { it.isNotBlank() }.joinToString(" → ")
                if (chain.isNotEmpty()) lines.add(chain)
            }
            if (lines.isEmpty()) {
                val fallback = state.detail.trim()
                if (fallback.isNotEmpty()) lines.add(fallback)
            }
            return lines.joinToString("\n")
        }

        @JvmStatic
        @JvmOverloads
        @Suppress("DEPRECATION")
        fun enhance(
            notification: Notification,
            state: NavigationNotificationParser.NavigationState,
            context: Context?,
            forceRebuildForPromoted: Boolean = false,
            card: NavigationCardData? = null,
            islandStyle: Int = LiveActivityConfig.islandStyle()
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

            return rebuildWithPromotedAndProgressStyle(
                notification,
                state,
                context,
                forceRebuildForPromoted,
                card,
                islandStyle
            )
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
            if (state.sourceName.isNotEmpty()) {
                putDisplayText(extras, Notification.EXTRA_SUB_TEXT, state.subContent)
                if (state.route.isNotEmpty()) putDisplayText(extras, Notification.EXTRA_TEXT, state.detail)
            } else if (state.subContent.isNotEmpty() && extras.getCharSequence(Notification.EXTRA_SUB_TEXT).isNullOrEmpty()) {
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

        private fun stripMiuiFocusKeys(extras: Bundle) {
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_PARAM)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_PARAM_CUSTOM)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_TICKER)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_PICS)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_ACTIONS)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_RV)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_RV_NIGHT)
            extras.remove("miui.focus.rv.night")
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_RV_ISLAND_EXPAND)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_RV_AOD)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_RV_FULL_AOD)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_RV_TINY)
            extras.remove(HyperIslandPayload.EXTRA_FOCUS_RV_TINY_NIGHT)
            extras.remove("miui.focus.rvBar")
            extras.remove(HyperIslandPayload.EXTRA_ENABLE_FLOAT)
            extras.remove(HyperIslandPayload.EXTRA_ISLAND_FIRST_FLOAT)
            extras.remove(HyperIslandPayload.EXTRA_ISLAND_UPDATE_NO_FLOAT)
        }

        private fun clearCustomRemoteViews(builder: Notification.Builder) {
            runCatching { builder.setCustomContentView(null) }
            runCatching { builder.setCustomBigContentView(null) }
            runCatching { builder.setCustomHeadsUpContentView(null) }
        }

        private fun rebuildWithPromotedAndProgressStyle(
            source: Notification,
            state: NavigationNotificationParser.NavigationState,
            context: Context,
            stripMiuiFocusExtras: Boolean = false,
            suppliedCard: NavigationCardData? = null,
            islandStyle: Int = LiveActivityConfig.islandStyle()
        ): CompatResult {
            if (LiveActivityConfig.normalizeStyle(islandStyle) == LiveActivityConfig.STYLE_RELAY) {
                return rebuildWithPromotedRelay(source, state, context, stripMiuiFocusExtras, suppliedCard)
            }
            try {
                val card = suppliedCard ?: NavigationCardData.fromState(state)
                val omitSourceInSub = isSameHostApp(context, card)
                val promotedSubText = formatPromotedSubText(context, state, card)
                val remainingMins = extractRemainingMinutes(state, card)
                // Only apply card-split title/body formatting inside real map/module packages (where
                // card.source is populated or context is a map host); generic test contexts without
                // source preserve state.title/state.detail verbatim while still styling the metric span.
                val useStructuredCard = suppliedCard != null || omitSourceInSub || card.source.isNotBlank()
                val promotedTitle = if (useStructuredCard) {
                    formatPromotedTitle(state, card)
                } else {
                    title(state)
                }
                val promotedBody = if (useStructuredCard) {
                    formatPromotedBody(state, card, promotedSubText)
                } else {
                    state.detail
                }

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
                // Remove stale text/timestamp keys copied from source so setExtras() never clobbers
                // builder.setContentTitle/Text/SubText/ShowWhen below.
                mergedExtras.remove(Notification.EXTRA_TITLE)
                mergedExtras.remove(Notification.EXTRA_TITLE_BIG)
                mergedExtras.remove(Notification.EXTRA_TEXT)
                mergedExtras.remove(Notification.EXTRA_SUB_TEXT)
                mergedExtras.remove(Notification.EXTRA_SUMMARY_TEXT)
                mergedExtras.remove(Notification.EXTRA_BIG_TEXT)
                mergedExtras.remove(Notification.EXTRA_TEMPLATE)
                mergedExtras.remove(Notification.EXTRA_SHOW_WHEN)
                mergedExtras.remove(Notification.EXTRA_SHOW_CHRONOMETER)
                mergedExtras.remove(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
                if (stripMiuiFocusExtras) {
                    stripMiuiFocusKeys(mergedExtras)
                }
                mergedExtras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                mergedExtras.putString(EXTRA_SHORT_CRITICAL_TEXT, state.chipText)
                mergedExtras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
                if (promotedSubText.isNotEmpty()) {
                    mergedExtras.putCharSequence(Notification.EXTRA_SUB_TEXT, promotedSubText)
                }
                if (state.progressPercent >= 0) {
                    mergedExtras.putInt(Notification.EXTRA_PROGRESS, state.progressPercent)
                    mergedExtras.putInt(Notification.EXTRA_PROGRESS_MAX, 100)
                    mergedExtras.putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, state.indeterminate)
                } else if (state.indeterminate) {
                    mergedExtras.putBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true)
                }

                val monochromeNavBadge: Icon? = runCatching {
                    Icon.createWithBitmap(NavigationArtwork.pillIcon(card.symbol, 64, Color.WHITE))
                }.getOrNull()
                val smallIcon: Icon? = monochromeNavBadge ?: try {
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

                val original = runCatching { source.getLargeIcon() }.getOrNull()
                val medallion = runCatching { NavigationArtwork.promotedLargeIcon(card, 192) }.getOrNull()
                if (medallion != null) {
                    mergedExtras.remove(Notification.EXTRA_LARGE_ICON)
                    mergedExtras.remove(Notification.EXTRA_LARGE_ICON_BIG)
                    builder.setLargeIcon(medallion)
                } else if (original != null) {
                    builder.setLargeIcon(original)
                }

                builder.setExtras(mergedExtras)
                clearCustomRemoteViews(builder)

                builder.setContentTitle(promotedTitle)
                    .setContentText(promotedBody)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setColor(COLOR_PROMOTED_ACCENT)
                    .setColorized(false)
                    .setGroupSummary(false)
                    .setCategory(source.category ?: Notification.CATEGORY_NAVIGATION)

                if (promotedSubText.isNotEmpty()) {
                    builder.setSubText(promotedSubText)
                }

                if (source.contentIntent != null) builder.setContentIntent(source.contentIntent)
                if (source.deleteIntent != null) builder.setDeleteIntent(source.deleteIntent)
                // Live ticking header countdown when remainingMinutes > 0 (and host map context);
                // otherwise strictly hide "• 现在" while preserving source.when for callers/tests.
                val useCountdown = EmbeddedSettingsPolicy.isHostPackage(context.packageName) && remainingMins > 0
                applyHeaderCountdown(builder, mergedExtras, if (useCountdown) remainingMins else -1, source.`when`)

                var actionCount = 0
                var hasReturnAction = false
                val actions = source.actions
                if (actions != null) {
                    for (action in actions) {
                        if (action != null) {
                            builder.addAction(action)
                            actionCount++
                            if (action.title?.toString()?.contains("返回") == true) {
                                hasReturnAction = true
                            }
                        }
                    }
                }
                if (EmbeddedSettingsPolicy.isHostPackage(context.packageName) &&
                    !hasReturnAction &&
                    actionCount < 2 &&
                    source.contentIntent != null
                ) {
                    runCatching {
                        val label = SpannableString("返回导航").apply {
                            setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            setSpan(ForegroundColorSpan(COLOR_PROMOTED_ACCENT), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        val actionIcon = Icon.createWithBitmap(
                            NavigationArtwork.pillIcon("nav", 48, COLOR_PROMOTED_ACCENT)
                        )
                        builder.addAction(Notification.Action.Builder(actionIcon, label, source.contentIntent).build())
                    }
                }

                // Android 16+ (API 36) promoted ongoing & short critical text via reflection
                requestPromotion(builder, state)

                // Android 16+ Notification.ProgressStyle + Segment + start/landscape-tracker/end icons
                val startIcon = runCatching {
                    Icon.createWithBitmap(NavigationArtwork.startDotIcon(44))
                }.getOrNull()
                val tracker = runCatching {
                    Icon.createWithBitmap(NavigationArtwork.landscapeTrackerIcon(card.navMode, card.symbol, 120, 60))
                }.getOrNull()
                val endIcon = runCatching {
                    Icon.createWithBitmap(NavigationArtwork.endPinIcon(52))
                }.getOrNull()
                val visualPlan = upgradeVisualProgressPlan(buildProgressPlan(state, card))
                val progressStyleAttached = attachProgressPlan(builder, visualPlan, tracker, endIcon, startIcon)
                if (!progressStyleAttached && (!visualPlan.indeterminate || state.indeterminate)) {
                    builder.setProgress(
                        100,
                        if (!visualPlan.indeterminate) visualPlan.progress else 0,
                        visualPlan.indeterminate
                    )
                }

                val rebuilt = builder.build()
                val keepFlags = Notification.FLAG_ONGOING_EVENT or
                    Notification.FLAG_FOREGROUND_SERVICE or
                    Notification.FLAG_NO_CLEAR or
                    Notification.FLAG_ONLY_ALERT_ONCE
                rebuilt.flags = rebuilt.flags or (source.flags and keepFlags)
                // Preserve promoted extras without overwriting our polished subText / contentText / showWhen.
                val rebuiltExtras = rebuilt.extras ?: Bundle().also { rebuilt.extras = it }
                rebuiltExtras.putBoolean(Notification.EXTRA_SHOW_WHEN, useCountdown)
                if (!useCountdown) {
                    rebuiltExtras.remove(Notification.EXTRA_SHOW_CHRONOMETER)
                    rebuiltExtras.remove(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
                }
                rebuiltExtras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                rebuiltExtras.putString(EXTRA_SHORT_CRITICAL_TEXT, state.chipText)
                rebuiltExtras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
                if (promotedSubText.isNotEmpty()) {
                    rebuiltExtras.putCharSequence(Notification.EXTRA_SUB_TEXT, promotedSubText)
                }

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

        private fun rebuildWithPromotedRelay(
            source: Notification,
            state: NavigationNotificationParser.NavigationState,
            context: Context,
            stripMiuiFocusExtras: Boolean = false,
            suppliedCard: NavigationCardData? = null
        ): CompatResult {
            try {
                val card = suppliedCard ?: NavigationCardData.fromState(state)
                val relay = NavigationCardData.toRelayPresentation(card, state)
                val isHost = EmbeddedSettingsPolicy.isHostPackage(context.packageName)
                val useStructuredCard = suppliedCard != null || isSameHostApp(context, card) || card.source.isNotBlank()
                val promotedSubText = formatRelaySubText(context, state, card, relay)
                val promotedTitle: CharSequence = if (useStructuredCard) {
                    formatRelayTitle(relay, state, card)
                } else {
                    state.title.ifBlank { relay.title }
                }
                val promotedBody: CharSequence = if (useStructuredCard) {
                    formatRelaySubtitle(relay, state)
                } else {
                    state.detail.ifBlank { relay.subtitle }
                }
                val chip = if (isHost || useStructuredCard) {
                    ColorOsFluidCloudAdapter.sanitizeChipText(
                        relay.androidChip.ifBlank { state.chipText },
                        maxCodePoints = 6
                    )
                } else {
                    state.chipText.ifBlank {
                        ColorOsFluidCloudAdapter.sanitizeChipText(relay.androidChip, maxCodePoints = 6)
                    }
                }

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
                mergedExtras.remove(Notification.EXTRA_TITLE)
                mergedExtras.remove(Notification.EXTRA_TITLE_BIG)
                mergedExtras.remove(Notification.EXTRA_TEXT)
                mergedExtras.remove(Notification.EXTRA_SUB_TEXT)
                mergedExtras.remove(Notification.EXTRA_SUMMARY_TEXT)
                mergedExtras.remove(Notification.EXTRA_BIG_TEXT)
                mergedExtras.remove(Notification.EXTRA_TEMPLATE)
                mergedExtras.remove(Notification.EXTRA_SHOW_WHEN)
                mergedExtras.remove(Notification.EXTRA_SHOW_CHRONOMETER)
                mergedExtras.remove(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
                mergedExtras.remove(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS)
                mergedExtras.remove(Notification.EXTRA_PROGRESS)
                mergedExtras.remove(Notification.EXTRA_PROGRESS_MAX)
                mergedExtras.remove(Notification.EXTRA_PROGRESS_INDETERMINATE)
                mergedExtras.remove(Notification.EXTRA_LARGE_ICON)
                mergedExtras.remove(Notification.EXTRA_LARGE_ICON_BIG)
                if (stripMiuiFocusExtras) {
                    stripMiuiFocusKeys(mergedExtras)
                }
                mergedExtras.putBoolean(Notification.EXTRA_SHOW_WHEN, false)
                mergedExtras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                if (chip.isNotEmpty()) {
                    mergedExtras.putString(EXTRA_SHORT_CRITICAL_TEXT, chip)
                }
                mergedExtras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
                if (promotedSubText.isNotEmpty()) {
                    mergedExtras.putCharSequence(Notification.EXTRA_SUB_TEXT, promotedSubText)
                }

                val smallIcon: Icon? = runCatching {
                    Icon.createWithBitmap(
                        NavigationArtwork.relaySmallIcon(relay.iconKey.ifBlank { card.symbol }, 64, Color.WHITE)
                    )
                }.getOrNull() ?: try {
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

                val markBmp = runCatching { NavigationArtwork.relayMark(card, relay, 192) }.getOrNull()
                val originalLarge = runCatching { source.getLargeIcon() }.getOrNull()
                if (markBmp != null) {
                    builder.setLargeIcon(markBmp)
                } else if (originalLarge != null) {
                    builder.setLargeIcon(originalLarge)
                }

                builder.setExtras(mergedExtras)
                clearCustomRemoteViews(builder)

                builder.setContentTitle(promotedTitle)
                    .setContentText(promotedBody)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setColor(NavigationArtwork.COLOR_RELAY_ACCENT)
                    .setColorized(false)
                    .setGroupSummary(false)
                    .setCategory(source.category ?: Notification.CATEGORY_NAVIGATION)
                    .setProgress(0, 0, false)

                if (promotedSubText.isNotEmpty()) {
                    builder.setSubText(promotedSubText)
                }

                if (source.contentIntent != null) builder.setContentIntent(source.contentIntent)
                if (source.deleteIntent != null) builder.setDeleteIntent(source.deleteIntent)
                if (source.`when` > 0L) builder.setWhen(source.`when`)
                builder.setShowWhen(false)
                runCatching { builder.setUsesChronometer(false) }
                runCatching { builder.setChronometerCountDown(false) }

                // Relay layout omits bulky action rows (tapping card invokes contentIntent directly).
                val attachBigText = relay.hasNext && relay.nextText.isNotBlank()
                if (attachBigText) {
                    builder.setStyle(Notification.BigTextStyle().bigText(formatRelayBigText(promotedBody, relay.nextText.trim())))
                } else {
                    builder.setStyle(null)
                }

                invokeBuilderBoolean(builder, "setRequestPromotedOngoing", true)
                if (chip.isNotEmpty()) {
                    invokeBuilderCharSequence(builder, "setShortCriticalText", chip)
                }

                val rebuilt = builder.build()
                val keepFlags = Notification.FLAG_ONGOING_EVENT or
                    Notification.FLAG_FOREGROUND_SERVICE or
                    Notification.FLAG_NO_CLEAR or
                    Notification.FLAG_ONLY_ALERT_ONCE
                rebuilt.flags = rebuilt.flags or (source.flags and keepFlags)

                val rebuiltExtras = rebuilt.extras ?: Bundle().also { rebuilt.extras = it }
                rebuiltExtras.remove(HyperIslandPayload.EXTRA_PROGRESS_SEGMENTS)
                rebuiltExtras.remove(Notification.EXTRA_PROGRESS)
                rebuiltExtras.remove(Notification.EXTRA_PROGRESS_MAX)
                rebuiltExtras.remove(Notification.EXTRA_PROGRESS_INDETERMINATE)
                rebuiltExtras.remove(Notification.EXTRA_SHOW_CHRONOMETER)
                rebuiltExtras.remove(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
                rebuiltExtras.putBoolean(Notification.EXTRA_SHOW_WHEN, false)
                rebuiltExtras.putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                if (chip.isNotEmpty()) {
                    rebuiltExtras.putString(EXTRA_SHORT_CRITICAL_TEXT, chip)
                }
                rebuiltExtras.putBoolean(HyperIslandPayload.EXTRA_NK_SELF_ENHANCED, true)
                if (promotedSubText.isNotEmpty()) {
                    rebuiltExtras.putCharSequence(Notification.EXTRA_SUB_TEXT, promotedSubText)
                }

                return CompatResult(
                    applied = true,
                    rebuilt = true,
                    preservedRemoteViews = false,
                    progressStyleAttached = false,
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
                    if (LiveActivityPlatform.nativeSurface() == "三星 Now Bar" && Color.luminance(color) > 0.7f) {
                        COLOR_PROGRESS
                    } else {
                        color
                    }
                } else {
                    COLOR_PROGRESS
                }
            } catch (_: Throwable) {
                COLOR_PROGRESS
            }
        }

        private fun resolveCardAccentColor(
            state: NavigationNotificationParser.NavigationState,
            card: NavigationCardData
        ): Int {
            if (LiveActivityPlatform.nativeSurface() == "三星 Now Bar") {
                return resolveAccentColor(state)
            }
            if (card.accentColorHex.isNotBlank()) {
                runCatching { return Color.parseColor(card.accentColorHex) or 0xFF000000.toInt() }
            }
            return resolveAccentColor(state)
        }

        internal fun requestPromotion(builder: Notification.Builder, state: NavigationNotificationParser.NavigationState) {
            invokeBuilderBoolean(builder, "setRequestPromotedOngoing", true)
            if (state.chipText.isNotBlank()) invokeBuilderCharSequence(builder, "setShortCriticalText", state.chipText)
        }

        internal fun attachProgressStyle(
            builder: Notification.Builder,
            state: NavigationNotificationParser.NavigationState,
            tracker: Icon? = null,
            points: IntArray? = null,
            card: NavigationCardData? = null,
            endIcon: Icon? = null,
            startIcon: Icon? = null
        ): Boolean {
            val resolvedCard = card ?: NavigationCardData.fromState(state)
            val plan = upgradeVisualProgressPlan(buildProgressPlan(state, resolvedCard, points))
            val resolvedStartIcon = startIcon ?: runCatching {
                Icon.createWithBitmap(NavigationArtwork.startDotIcon(44))
            }.getOrNull()
            val resolvedTracker = tracker ?: runCatching {
                Icon.createWithBitmap(NavigationArtwork.landscapeTrackerIcon(resolvedCard.navMode, resolvedCard.symbol, 120, 60))
            }.getOrNull()
            val resolvedEndIcon = endIcon ?: runCatching {
                Icon.createWithBitmap(NavigationArtwork.endPinIcon(52))
            }.getOrNull()
            return attachProgressPlan(builder, plan, resolvedTracker, resolvedEndIcon, resolvedStartIcon)
        }

        private fun attachProgressPlan(
            builder: Notification.Builder,
            plan: ProgressPlan,
            tracker: Icon?,
            endIcon: Icon? = null,
            startIcon: Icon? = null
        ): Boolean {
            return try {
                val psClass = Class.forName("android.app.Notification\$ProgressStyle")
                val ps = psClass.getConstructor().newInstance()

                // Critical: false preserves custom per-segment colors on Android 16+.
                invokeOptional(ps, "setStyledByProgress", arrayOf(Boolean::class.javaPrimitiveType!!), false)
                if (startIcon != null) {
                    invokeOptional(ps, "setProgressStartIcon", arrayOf(Icon::class.java), startIcon)
                }
                if (tracker != null) {
                    invokeOptional(ps, "setProgressTrackerIcon", arrayOf(Icon::class.java), tracker)
                }
                if (endIcon != null) {
                    invokeOptional(ps, "setProgressEndIcon", arrayOf(Icon::class.java), endIcon)
                }

                if (plan.points.isNotEmpty()) {
                    runCatching {
                        val pointClass = Class.forName("android.app.Notification\$ProgressStyle\$Point")
                        val pointCtor = pointClass.getConstructor(Int::class.javaPrimitiveType)
                        for (spec in plan.points) {
                            if (spec.position !in 1..99) continue
                            val marker = pointCtor.newInstance(spec.position)
                            invokeOptional(marker, "setColor", arrayOf(Int::class.javaPrimitiveType!!), spec.color)
                            invokeOptional(ps, "addProgressPoint", arrayOf(pointClass), marker)
                        }
                    }
                }

                if (!plan.indeterminate && plan.progress in 0..100) {
                    invokeOptional(ps, "setProgress", arrayOf(Int::class.javaPrimitiveType!!), plan.progress)
                } else {
                    invokeOptional(ps, "setProgressIndeterminate", arrayOf(Boolean::class.javaPrimitiveType!!), true)
                }

                runCatching {
                    val segClass = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
                    val segCtor = segClass.getConstructor(Int::class.javaPrimitiveType!!)
                    val created = ArrayList<Any>(plan.segments.size)
                    var anyAdded = false
                    for (spec in plan.segments) {
                        if (spec.length <= 0) continue
                        val seg = segCtor.newInstance(spec.length)
                        invokeOptional(seg, "setColor", arrayOf(Int::class.javaPrimitiveType!!), spec.color)
                        created.add(seg)
                        if (invokeOptional(ps, "addProgressSegment", arrayOf(segClass), seg)) {
                            anyAdded = true
                        }
                    }
                    if (!anyAdded && created.isNotEmpty()) {
                        invokeOptional(ps, "setProgressSegments", arrayOf(List::class.java), created)
                    }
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
