package org.navkit.core

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.widget.RemoteViews
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure framework-RemoteViews builder for native dark-gradient island cards:
 * - HyperOS SuperIsland (`miui.focus.rv.island.expand`, `miui.focus.rv`, `miui.focus.rvNight`,
 *   `miui.focus.rvAod`, `miui.focus.rv.tiny`)
 * - Android 8–15 `DecoratedCustomViewStyle` custom shade views
 *
 * <p>Resolves layout/view IDs via [android.content.res.Resources.getIdentifier] so embedded APKs
 * lacking module XML layouts return `null` cleanly instead of throwing `Resources.NotFoundException`.
 * Keeps total bitmap payload compact (< 200 KB per card) by reusing cached bitmaps from
 * [NavigationArtwork].
 */
object NativeIslandRemoteViews {

    data class CardViews(
        @JvmField val expanded: RemoteViews,
        @JvmField val limited: RemoteViews,
        @JvmField val compact: RemoteViews
    )

    private const val LAYOUT_EXPANDED = "nk_island_card_expanded"
    private const val LAYOUT_LIMITED = "nk_island_card_limited"
    private const val LAYOUT_COMPACT = "nk_island_card_compact"
    private const val MAX_STAGES_EXPANDED = 5
    private const val MAX_STAGES_LIMITED = 3

    private val idCache = ConcurrentHashMap<String, Int>()

    /** Returns `true` when [context]'s package owns our compiled `nk_island_card_*` XML layouts. */
    @JvmStatic
    fun isAvailable(context: Context?): Boolean {
        if (context == null) return false
        return resolveId(context, LAYOUT_EXPANDED, "layout") != 0 &&
            resolveId(context, LAYOUT_LIMITED, "layout") != 0 &&
            resolveId(context, LAYOUT_COMPACT, "layout") != 0
    }

    /** Build a [RemoteViews] for the requested [density], or `null` if layouts are unavailable. */
    @JvmStatic
    fun build(context: Context?, card: NavigationCardData, density: CardDensity): RemoteViews? = when (density) {
        CardDensity.EXPANDED -> buildExpanded(context, card)
        CardDensity.LIMITED -> buildLimited(context, card)
        CardDensity.COLLAPSED -> buildCompact(context, card)
    }

    /** Build expanded, limited/AOD, and compact RemoteViews in one call (returns `null` if unavailable). */
    @JvmStatic
    fun buildAll(context: Context?, card: NavigationCardData): CardViews? {
        if (context == null) return null
        val expanded = buildExpanded(context, card) ?: return null
        val limited = buildLimited(context, card) ?: return null
        val compact = buildCompact(context, card) ?: return null
        return CardViews(expanded = expanded, limited = limited, compact = compact)
    }

    /** Full dark-gradient expanded card (fits cleanly within HyperOS 3's 364dp x 168dp clamp). */
    @JvmStatic
    fun buildExpanded(context: Context?, card: NavigationCardData): RemoteViews? {
        if (context == null) return null
        val layoutId = resolveId(context, LAYOUT_EXPANDED, "layout")
        if (layoutId == 0) return null
        return runCatching {
            val rv = RemoteViews(context.packageName, layoutId)
            bindRichCard(context, rv, card, limited = false)
            rv
        }.getOrNull()
    }

    /** Space-constrained / AOD card (hides meta line, compact 42dp hero icon, <= 128dp tall). */
    @JvmStatic
    fun buildLimited(context: Context?, card: NavigationCardData): RemoteViews? {
        if (context == null) return null
        val layoutId = resolveId(context, LAYOUT_LIMITED, "layout")
        if (layoutId == 0) return null
        return runCatching {
            val rv = RemoteViews(context.packageName, layoutId)
            bindRichCard(context, rv, card, limited = true)
            rv
        }.getOrNull()
    }

    /** 1-line collapsed shade header / `miui.focus.rv.tiny` (~44dp tall). */
    @JvmStatic
    fun buildCompact(context: Context?, card: NavigationCardData): RemoteViews? {
        if (context == null) return null
        val layoutId = resolveId(context, LAYOUT_COMPACT, "layout")
        if (layoutId == 0) return null
        return runCatching {
            val highDpi = Build.VERSION.SDK_INT >= 31
            val rv = RemoteViews(context.packageName, layoutId)
            val bg = if (highDpi) {
                NavigationArtwork.cardBackground(240, 64, 0f)
            } else {
                NavigationArtwork.cardBackground(90, 24, 0f)
            }
            setBitmap(context, rv, "nk_island_bg", bg)
            setBitmap(context, rv, "nk_island_compact_icon", NavigationArtwork.pillIcon(card.symbol, if (highDpi) 72 else 48))

            val brand = card.sourceShortName
            val sourceId = resolveId(context, "nk_island_compact_source", "id")
            if (sourceId != 0) {
                if (brand.isNotEmpty()) {
                    rv.setViewVisibility(sourceId, View.VISIBLE)
                    rv.setTextViewText(sourceId, boldText("$brand ·"))
                } else {
                    rv.setViewVisibility(sourceId, View.GONE)
                }
            }

            setTextOrHide(context, rv, "nk_island_compact_chip", card.pillChip(false), bold = true)
            val sub = card.road.ifBlank { card.detail }
            setTextOrHide(context, rv, "nk_island_compact_sub", sub)
            setAccessibility(context, rv, card)
            rv
        }.getOrNull()
    }

    private fun bindRichCard(
        context: Context,
        rv: RemoteViews,
        card: NavigationCardData,
        limited: Boolean
    ) {
        val highDpi = Build.VERSION.SDK_INT >= 31
        // 1. Full-bleed dark radial-gradient background (zero inner corners/rim — SystemUI clips cleanly).
        //    On API 31+, NavigationArtwork wraps bitmaps via Bitmap.asShared() (ashmem FD ~= 0 inline bytes).
        val bgBmp = when {
            limited && highDpi -> NavigationArtwork.cardBackground(300, 120, 0f)
            limited -> NavigationArtwork.cardBackground(100, 40, 0f)
            highDpi -> NavigationArtwork.cardBackground(360, 180, 0f)
            else -> NavigationArtwork.cardBackground(120, 60, 0f)
        }
        setBitmap(context, rv, "nk_island_bg", bgBmp)

        // 2. Top header row (crisp 7dp amber dot + verified source & phase/segment count)
        val header = card.headerText(compact = limited)
        val headerRowId = resolveId(context, "nk_island_header_row", "id")
        if (headerRowId != 0) {
            if (header.isNotEmpty()) {
                rv.setViewVisibility(headerRowId, View.VISIBLE)
                setBitmap(context, rv, "nk_island_dot", NavigationArtwork.amberDot(if (highDpi) 24 else 16))
                setTextOrHide(context, rv, "nk_island_header", header, bold = true)
            } else {
                rv.setViewVisibility(headerRowId, View.GONE)
            }
        }

        // 3. Hero metric + unit + action + next road/stop + optional meta (explicit bold spans for MiSans)
        setTextOrHide(context, rv, "nk_island_metric", card.metric, bold = true)
        setTextOrHide(context, rv, "nk_island_unit", card.unit, bold = true)
        val actionText = card.instruction.ifBlank { if (card.metric.isBlank()) card.mode else "" }
        setTextOrHide(context, rv, "nk_island_action", actionText, bold = true)
        setTextOrHide(context, rv, "nk_island_next", card.road, bold = true)
        if (!limited) {
            setTextOrHide(context, rv, "nk_island_meta", card.detail, bold = false)
        }

        // 4. Right glowing hero icon (76dp @ 3x = 228px expanded; 48dp @ 3x = 144px limited on API 31+)
        val heroPx = when {
            limited && highDpi -> 144
            limited -> 72
            highDpi -> 228
            else -> 112
        }
        setBitmap(context, rv, "nk_island_hero_icon", NavigationArtwork.iconForCard(card, heroPx, false))

        // 5. Bottom multi-stage timeline rail
        bindTimelineRail(context, rv, card, limited)

        // 6. Accessibility description
        setAccessibility(context, rv, card)
    }

    private fun bindTimelineRail(
        context: Context,
        rv: RemoteViews,
        card: NavigationCardData,
        limited: Boolean
    ) {
        val railContainerId = resolveId(context, "nk_island_rail_container", "id")
        if (railContainerId == 0) return

        // Driving / walk / bike / cruise: omit bottom timeline rail completely.
        if (!card.isTransitOrCombo) {
            rv.setViewVisibility(railContainerId, View.GONE)
            return
        }

        val partialId = resolveId(context, "nk_island_rail_partial", "id")
        val rowId = resolveId(context, "nk_island_rail_row", "id")

        if (!card.hasTimelineRail) {
            if (card.partialSegmentOnly) {
                rv.setViewVisibility(railContainerId, View.VISIBLE)
                if (partialId != 0) rv.setViewVisibility(partialId, View.VISIBLE)
                if (rowId != 0) rv.setViewVisibility(rowId, View.GONE)
            } else {
                rv.setViewVisibility(railContainerId, View.GONE)
            }
            return
        }

        rv.setViewVisibility(railContainerId, View.VISIBLE)
        if (partialId != 0) rv.setViewVisibility(partialId, View.GONE)
        if (rowId != 0) rv.setViewVisibility(rowId, View.VISIBLE)

        val maxCols = if (limited) MAX_STAGES_LIMITED else MAX_STAGES_EXPANDED
        val window = NavigationSymbols.visibleLegWindow(card.legs, card.currentLeg, maxCols)
        val count = window.last - window.first + 1
        val highDpi = Build.VERSION.SDK_INT >= 31
        val badgePx = when {
            limited && highDpi -> 66
            limited -> 32
            highDpi -> 84
            else -> 40
        }

        for (slot in 0 until MAX_STAGES_EXPANDED) {
            val colId = resolveId(context, "nk_stage_col_$slot", "id")
            if (colId == 0) continue
            if (slot >= count) {
                rv.setViewVisibility(colId, View.GONE)
                continue
            }
            rv.setViewVisibility(colId, View.VISIBLE)

            val legIdx = window.first + slot
            val leg = card.legs[legIdx]
            val prevMode = card.legs.getOrNull(legIdx - 1)?.mode
            val nextMode = card.legs.getOrNull(legIdx + 1)?.mode
            val stageState = when {
                legIdx < card.currentLeg -> NavigationSymbols.StageBadgeState.DONE
                legIdx == card.currentLeg -> NavigationSymbols.StageBadgeState.CURRENT
                else -> NavigationSymbols.StageBadgeState.PENDING
            }

            val symKey = NavigationSymbols.symbolKeyForLeg(leg, prevMode, nextMode)
            val label = NavigationSymbols.labelForLeg(leg, prevMode, nextMode)

            // Circular badge bitmap
            setBitmap(context, rv, "nk_stage_icon_$slot", NavigationArtwork.stageBadge(symKey, stageState, badgePx))

            // Left connector (connects legIdx - 1 -> legIdx): done when legIdx <= currentLeg
            val leftLineId = resolveId(context, "nk_stage_line_l_$slot", "id")
            if (leftLineId != 0) {
                if (slot == 0) {
                    rv.setViewVisibility(leftLineId, View.INVISIBLE)
                } else {
                    rv.setViewVisibility(leftLineId, View.VISIBLE)
                    val leftColor = if (legIdx <= card.currentLeg) {
                        NavigationSymbols.COLOR_RAIL_DONE_LINE
                    } else {
                        NavigationSymbols.COLOR_RAIL_PENDING_LINE
                    }
                    rv.setInt(leftLineId, "setBackgroundColor", leftColor)
                }
            }

            // Right connector (connects legIdx -> legIdx + 1): done when legIdx < currentLeg
            val rightLineId = resolveId(context, "nk_stage_line_r_$slot", "id")
            if (rightLineId != 0) {
                if (slot == count - 1) {
                    rv.setViewVisibility(rightLineId, View.INVISIBLE)
                } else {
                    rv.setViewVisibility(rightLineId, View.VISIBLE)
                    val rightColor = if (legIdx < card.currentLeg) {
                        NavigationSymbols.COLOR_RAIL_DONE_LINE
                    } else {
                        NavigationSymbols.COLOR_RAIL_PENDING_LINE
                    }
                    rv.setInt(rightLineId, "setBackgroundColor", rightColor)
                }
            }

            // Stage label + bold highlight + bottom underline on active stage
            val labelId = resolveId(context, "nk_stage_label_$slot", "id")
            if (labelId != 0) {
                val textColor = when (stageState) {
                    NavigationSymbols.StageBadgeState.DONE -> NavigationSymbols.COLOR_RAIL_DONE_FG
                    NavigationSymbols.StageBadgeState.CURRENT -> NavigationSymbols.COLOR_RAIL_CURRENT_BG
                    NavigationSymbols.StageBadgeState.PENDING -> NavigationSymbols.COLOR_RAIL_PENDING_FG
                }
                rv.setTextColor(labelId, textColor)
                val styled: CharSequence = if (stageState == NavigationSymbols.StageBadgeState.CURRENT) {
                    SpannableString(label).apply {
                        setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                } else {
                    label
                }
                rv.setTextViewText(labelId, styled)
            }

            val underlineId = resolveId(context, "nk_stage_underline_$slot", "id")
            if (underlineId != 0) {
                rv.setViewVisibility(
                    underlineId,
                    if (stageState == NavigationSymbols.StageBadgeState.CURRENT) View.VISIBLE else View.INVISIBLE
                )
            }
        }
    }

    private fun setBitmap(context: Context, rv: RemoteViews, idName: String, bmp: android.graphics.Bitmap) {
        val id = resolveId(context, idName, "id")
        if (id != 0) rv.setImageViewBitmap(id, bmp)
    }

    private fun boldText(value: String): CharSequence = SpannableString(value).apply {
        setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun setTextOrHide(
        context: Context,
        rv: RemoteViews,
        idName: String,
        value: String,
        bold: Boolean = false
    ) {
        val id = resolveId(context, idName, "id")
        if (id == 0) return
        if (value.isNotBlank()) {
            rv.setViewVisibility(id, View.VISIBLE)
            rv.setTextViewText(id, if (bold) boldText(value) else value)
        } else {
            rv.setViewVisibility(id, View.GONE)
        }
    }

    private fun setAccessibility(context: Context, rv: RemoteViews, card: NavigationCardData) {
        val rootId = resolveId(context, "nk_island_root", "id")
        if (rootId == 0) return
        val desc = listOf(
            card.sourceLabel,
            card.metric + card.unit + card.instruction,
            card.road,
            card.detail
        ).filter { it.isNotBlank() }.joinToString("，")
        if (desc.isNotBlank()) {
            rv.setContentDescription(rootId, desc)
        }
    }

    private fun resolveId(context: Context, name: String, defType: String): Int {
        val pkg = context.packageName ?: return 0
        val key = "$pkg:$defType:$name"
        idCache[key]?.let { return it }
        val resolved = runCatching {
            context.resources.getIdentifier(name, defType, pkg)
        }.getOrDefault(0)
        // Only cache non-zero IDs (or cache 0 for embedded host pkgs to avoid repeated lookups)
        idCache[key] = resolved
        return resolved
    }
}
