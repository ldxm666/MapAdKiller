package org.navkit.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable

/** Only a fixed-size alpha mask crosses processes. No host Drawable, resource ID, URI or bitmap is retained. */
internal object TurnGlyph {
    private const val SIZE = 64
    private class Entry(val id: String, val turn: String, val alpha: ByteArray?)
    @Volatile private var current: Entry? = null

    fun clear() { current = null }

    fun update(id: String, turn: String, load: () -> Drawable?) {
        if (turn.isEmpty()) return clear()
        if (current?.let { it.id == id && it.turn == turn } == true) return
        val alpha = runCatching {
            // Draw only a copy. Mutating the map's Drawable can change its own navigation panel.
            val icon = load()?.constantState?.newDrawable()?.mutate() ?: return@runCatching null
            val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, SIZE, SIZE)
            icon.draw(Canvas(bitmap))
            val pixels = IntArray(SIZE * SIZE)
            bitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
            val bytes = ByteArray(pixels.size) { (pixels[it] ushr 24).toByte() }
            bytes.takeIf { valid(it) }
        }.getOrNull()
        current = Entry(id, turn, alpha)
    }

    fun forTurn(t: NavigationTelemetry?): ByteArray? =
        if (t?.mode == NavMode.DRIVING) current?.takeIf { it.turn == t.maneuver }?.alpha else null

    private fun valid(alpha: ByteArray) = alpha.size == SIZE * SIZE &&
        alpha.count { (it.toInt() and 255) >= 128 } in 100..2800

    fun decode(alpha: ByteArray?): Bitmap? {
        if (alpha == null || !valid(alpha)) return null
        val pixels = IntArray(alpha.size) { (alpha[it].toInt() shl 24) or 0xffffff }
        return Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888)
    }

    fun badge(mask: Bitmap, accent: String): Bitmap {
        val badge = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(badge)
        canvas.drawCircle(72f, 72f, 66f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(accent) })
        canvas.drawBitmap(mask, null, Rect(23, 23, 121, 121), Paint(Paint.FILTER_BITMAP_FLAG))
        return badge
    }
}
