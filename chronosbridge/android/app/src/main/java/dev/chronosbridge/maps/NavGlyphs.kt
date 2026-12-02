package dev.chronosbridge.maps

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import java.util.zip.CRC32
import kotlin.math.max

/**
 * Картинки из шторки навигатора (стрелка манёвра, значок камеры, полосы) -> 1-битные значки для платы.
 * Формат значка: строки сверху вниз, в байте старший бит - левый пиксель, 1 = рисуем (как LVGL A1).
 */
object NavGlyphs {
    const val ICON_PX = 48        // стрелка манёвра, штатный размер иконки навигации Chronos
    const val ICON_FIT_PX = 44    // стрелку растягиваем до этого размера внутри 48x48
    const val LANE_PX = 32        // одна полоса движения
    private const val SS = 4      // суперсэмплинг: рисуем в 4 раза крупнее и усредняем

    /** Покрытие 0..1 для каждого пикселя и «яркость» картинки (подсвеченная полоса ярче тусклой). */
    class Cover(val w: Int, val h: Int, val a: FloatArray, val strength: Float)

    /**
     * ink = true - для значка камеры: это белый круг с красным ободом и тёмной камерой внутри. По альфе он превращался
     * в сплошной белый круг, поэтому рисуем «чернила»: тёмные и цветные пиксели (обод, камера), светлый фон не рисуем.
     */
    fun cover(d: Drawable, px: Int, ink: Boolean = false): Cover? {
        val side = px * SS
        val bmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        try {
            d.setBounds(0, 0, side, side)
            d.draw(Canvas(bmp))
            val pix = IntArray(side * side)
            bmp.getPixels(pix, 0, side, 0, 0, side, side)

            var minAlpha = 255
            var strength = 0f
            val luma = FloatArray(pix.size)
            for (i in pix.indices) {
                val p = pix[i]
                val al = p ushr 24
                if (al < minAlpha) minAlpha = al
                val l = (0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)) / 255f
                luma[i] = l
                val v = al / 255f * l
                if (v > strength) strength = v
            }
            // есть прозрачный фон - форму задаёт альфа; иначе (непрозрачная картинка) - яркость
            val useAlpha = minAlpha < 200
            val cov = FloatArray(pix.size) { i ->
                if (ink) {
                    val p = pix[i]
                    val r = ((p shr 16) and 255) / 255f
                    val g = ((p shr 8) and 255) / 255f
                    val b = (p and 255) / 255f
                    val sat = max(r, max(g, b)) - kotlin.math.min(r, kotlin.math.min(g, b))
                    (p ushr 24) / 255f * max(1f - luma[i], sat)
                } else if (useAlpha) (pix[i] ushr 24) / 255f else luma[i]
            }
            // Тусклые (неактивные) полосы у Яндекса - это полупрозрачная картинка (альфа около 0,35): без выравнивания
            // они не проходят порог и пропадают. Растягиваем покрытие до максимума; «яркость» (strength) остаётся
            // абсолютной - по ней потом различаются подсвеченные и тусклые полосы.
            var peak = 0f
            for (v in cov) if (v > peak) peak = v
            if (peak in 0.02f..0.98f) for (i in cov.indices) cov[i] = (cov[i] / peak).coerceAtMost(1f)
            return Cover(side, side, cov, strength)
        } catch (_: Throwable) {
            return null
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Уменьшает покрытие до out x out бит. crop = true: вырезать по границам рисунка и вписать в fit x fit
     * по центру (для стрелки); false: взять картинку целиком (для полос).
     * Возвращает null, если рисунок пустой.
     */
    fun glyph(c: Cover, out: Int, fit: Int, crop: Boolean, threshold: Float = 0.5f): ByteArray? {
        var x0 = 0
        var y0 = 0
        var x1 = c.w - 1
        var y1 = c.h - 1
        if (crop) {
            x0 = c.w; y0 = c.h; x1 = -1; y1 = -1
            for (y in 0 until c.h) for (x in 0 until c.w) {
                if (c.a[y * c.w + x] > 0.5f) {
                    if (x < x0) x0 = x
                    if (x > x1) x1 = x
                    if (y < y0) y0 = y
                    if (y > y1) y1 = y
                }
            }
            if (x1 < x0 || y1 < y0) return null
        }
        val side = max(x1 - x0 + 1, y1 - y0 + 1).toFloat()
        val scale = side / fit                       // пикселей исходника на пиксель значка
        val cx = (x0 + x1 + 1) / 2f
        val cy = (y0 + y1 + 1) / 2f
        val stride = out / 8
        val bits = ByteArray(stride * out)
        for (oy in 0 until out) for (ox in 0 until out) {
            var sum = 0f
            for (sy in 0 until 4) for (sx in 0 until 4) {
                val fx = cx + (ox + (sx + 0.5f) / 4f - out / 2f) * scale
                val fy = cy + (oy + (sy + 0.5f) / 4f - out / 2f) * scale
                if (fx < 0f || fy < 0f) continue
                val ix = fx.toInt()
                val iy = fy.toInt()
                if (ix < c.w && iy < c.h) sum += c.a[iy * c.w + ix]
            }
            if (sum / 16f >= threshold) {
                val i = oy * stride + ox / 8
                bits[i] = (bits[i].toInt() or (0x80 shr (ox % 8))).toByte()
            }
        }
        return bits
    }

    fun crc(bytes: ByteArray): Long {
        val c = CRC32()
        c.update(bytes)
        return c.value
    }
}
