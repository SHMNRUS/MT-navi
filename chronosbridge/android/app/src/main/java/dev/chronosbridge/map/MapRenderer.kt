package dev.chronosbridge.map

import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Превращает дороги вокруг в компактные пакеты для платы (opcode 0xD1).
 * Карта "по ходу движения": направление взгляда вверх, пользователь в точке (USER_X, USER_Y)
 * экрана 360x360 (плата масштабирует под свой экран).
 *
 * Пакет: AB | длина(2) | FE D1 | mode | frameId | idx | count | radius10 | полилинии...
 *   mode 1 - кадр, 0 - скрыть карту.
 * Полилиния: class, n, x(int16 BE), y(int16 BE), затем (n-1) пар смещений (int8 dx, int8 dy).
 */
object MapRenderer {
    const val USER_X = 180f
    const val USER_Y = 230f
    private const val LIM_LO = -10f
    private const val LIM_HI = 370f
    private const val MAX_POINTS = 850   // на плате буфер 900 точек
    private const val MAX_WAYS = 120     // на плате буфер 128 полилиний
    private const val MAX_PACKET = 240
    private const val HEADER = 10
    private const val MAX_POLY_POINTS = 100

    private class Run {
        var x = FloatArray(16)
        var y = FloatArray(16)
        var n = 0
        fun add(px: Float, py: Float) {
            if (n == x.size) { x = x.copyOf(n * 2); y = y.copyOf(n * 2) }
            x[n] = px; y[n] = py; n++
        }
    }

    private class Poly(val cls: Int, val x: IntArray, val y: IntArray, val dist: Float)

    /** Выдуманный перекрёсток для проверки отображения на плате без GPS и интернета. */
    fun demoSnapshot(): RoadSnapshot {
        val roads = ArrayList<Road>()
        roads.add(Road(2, floatArrayOf(0f, -400f, 0f, 400f)))                       // главная прямая
        for (y in floatArrayOf(-120f, 60f, 200f)) roads.add(Road(0, floatArrayOf(-300f, y, 300f, y))) // улицы
        roads.add(Road(1, floatArrayOf(-250f, -250f, 250f, 250f)))                   // диагональ
        val arc = FloatArray(2 * 13)
        for (i in 0..12) {                                                          // дуга справа
            val a = Math.toRadians(-90.0 + i * 15.0)
            arc[2 * i] = (200 + 150 * cos(a)).toFloat()
            arc[2 * i + 1] = (150 * sin(a)).toFloat()
        }
        roads.add(Road(1, arc))
        return RoadSnapshot(0.0, 0.0, roads)
    }

    fun hidePacket(): ByteArray = wrap(0, 0, 0, 0, 0, ByteArray(0))

    fun render(
        snap: RoadSnapshot, lat: Double, lon: Double,
        bearingDeg: Float, scale: Float, frameId: Int
    ): List<ByteArray> {
        val ux = (lon - snap.lon) * 111320.0 * cos(Math.toRadians(snap.lat))
        val uy = (lat - snap.lat) * 110540.0
        val th = Math.toRadians(bearingDeg.toDouble())
        val c = cos(th).toFloat()
        val s = sin(th).toFloat()

        val polys = ArrayList<Poly>()
        for (road in snap.roads) {
            val n = road.xy.size / 2
            val sx = FloatArray(n)
            val sy = FloatArray(n)
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (i in 0 until n) {
                val dx = (road.xy[2 * i] - ux).toFloat()
                val dy = (road.xy[2 * i + 1] - uy).toFloat()
                val right = dx * c - dy * s      // вправо от направления движения
                val fwd = dx * s + dy * c        // вперёд по ходу движения
                sx[i] = USER_X + right * scale
                sy[i] = USER_Y - fwd * scale
                minX = min(minX, sx[i]); maxX = max(maxX, sx[i])
                minY = min(minY, sy[i]); maxY = max(maxY, sy[i])
            }
            if (maxX < LIM_LO || minX > LIM_HI || maxY < LIM_LO || minY > LIM_HI) continue
            clipRuns(sx, sy, n) { run -> addPolys(polys, road.cls, run) }
        }

        polys.sortWith(compareByDescending<Poly> { it.cls }.thenBy { it.dist })
        val blobs = ArrayList<ByteArray>()
        var points = 0
        for (p in polys) {
            if (blobs.size >= MAX_WAYS) break
            if (points + p.x.size > MAX_POINTS) continue
            blobs.add(encode(p))
            points += p.x.size
        }

        val maxPayload = MAX_PACKET - HEADER
        val payloads = ArrayList<ByteArray>()
        var cur = ByteArrayOutputStream()
        for (b in blobs) {
            if (cur.size() + b.size > maxPayload) {
                payloads.add(cur.toByteArray())
                cur = ByteArrayOutputStream()
            }
            cur.write(b)
        }
        if (cur.size() > 0 || payloads.isEmpty()) payloads.add(cur.toByteArray())

        val radius10 = ((USER_Y / scale) / 10f).toInt().coerceIn(0, 255)
        return payloads.mapIndexed { i, p -> wrap(1, frameId, i, payloads.size, radius10, p) }
    }

    private fun wrap(mode: Int, id: Int, idx: Int, cnt: Int, rad: Int, payload: ByteArray): ByteArray {
        val bodyLen = 7 + payload.size
        val out = ByteArray(3 + bodyLen)
        out[0] = 0xAB.toByte()
        out[1] = (bodyLen shr 8).toByte()
        out[2] = bodyLen.toByte()
        out[3] = 0xFE.toByte()
        out[4] = 0xD1.toByte()
        out[5] = mode.toByte()
        out[6] = id.toByte()
        out[7] = idx.toByte()
        out[8] = cnt.toByte()
        out[9] = rad.toByte()
        System.arraycopy(payload, 0, out, 10, payload.size)
        return out
    }

    private fun encode(p: Poly): ByteArray {
        val n = p.x.size
        val out = ByteArray(6 + 2 * (n - 1))
        out[0] = p.cls.toByte()
        out[1] = n.toByte()
        out[2] = (p.x[0] shr 8).toByte()
        out[3] = p.x[0].toByte()
        out[4] = (p.y[0] shr 8).toByte()
        out[5] = p.y[0].toByte()
        for (k in 1 until n) {
            out[6 + 2 * (k - 1)] = (p.x[k] - p.x[k - 1]).toByte()
            out[7 + 2 * (k - 1)] = (p.y[k] - p.y[k - 1]).toByte()
        }
        return out
    }

    /** Упрощает участок, округляет до пикселей, дробит большие шаги (смещение умещается в int8) и длинные линии. */
    private fun addPolys(out: MutableList<Poly>, cls: Int, run: Run) {
        val keep = simplify(run.x, run.y, run.n, 1.2f)
        val px = ArrayList<Int>()
        val py = ArrayList<Int>()
        for (i in 0 until run.n) {
            if (!keep[i]) continue
            val xi = run.x[i].roundToInt()
            val yi = run.y[i].roundToInt()
            if (px.isEmpty()) {
                px.add(xi); py.add(yi)
                continue
            }
            val lx = px.last()
            val ly = py.last()
            if (xi == lx && yi == ly) continue
            val steps = max(1, ceil(max(abs(xi - lx), abs(yi - ly)) / 120.0).toInt())
            for (k in 1..steps) {
                px.add(lx + ((xi - lx) * k) / steps)
                py.add(ly + ((yi - ly) * k) / steps)
            }
        }
        if (px.size < 2) return
        var start = 0
        while (start < px.size - 1) {
            val end = min(start + MAX_POLY_POINTS - 1, px.size - 1)
            val xs = IntArray(end - start + 1) { px[start + it] }
            val ys = IntArray(end - start + 1) { py[start + it] }
            var d = Float.MAX_VALUE
            for (k in xs.indices) d = min(d, hypot(xs[k] - USER_X, ys[k] - USER_Y))
            out.add(Poly(cls, xs, ys, d))
            start = end
        }
    }

    /** Douglas-Peucker. */
    private fun simplify(x: FloatArray, y: FloatArray, n: Int, eps: Float): BooleanArray {
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(0, n - 1))
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            val dx = x[b] - x[a]
            val dy = y[b] - y[a]
            val len = sqrt(dx * dx + dy * dy)
            var maxD = 0f
            var idx = -1
            for (i in a + 1 until b) {
                val d = if (len == 0f) hypot(x[i] - x[a], y[i] - y[a])
                else abs(dy * (x[i] - x[a]) - dx * (y[i] - y[a])) / len
                if (d > maxD) { maxD = d; idx = i }
            }
            if (idx >= 0 && maxD > eps) {
                keep[idx] = true
                stack.addLast(intArrayOf(a, idx))
                stack.addLast(intArrayOf(idx, b))
            }
        }
        return keep
    }

    /** Режет ломаную по прямоугольнику экрана (Liang-Barsky), выдаёт непрерывные участки внутри него. */
    private fun clipRuns(sx: FloatArray, sy: FloatArray, n: Int, out: (Run) -> Unit) {
        var run = Run()
        for (i in 0 until n - 1) {
            val x0 = sx[i]
            val y0 = sy[i]
            val dx = sx[i + 1] - x0
            val dy = sy[i + 1] - y0
            val p = floatArrayOf(-dx, dx, -dy, dy)
            val q = floatArrayOf(x0 - LIM_LO, LIM_HI - x0, y0 - LIM_LO, LIM_HI - y0)
            var t0 = 0f
            var t1 = 1f
            var ok = true
            for (k in 0..3) {
                if (p[k] == 0f) {
                    if (q[k] < 0f) { ok = false; break }
                } else {
                    val t = q[k] / p[k]
                    if (p[k] < 0f) {
                        if (t > t1) { ok = false; break }
                        if (t > t0) t0 = t
                    } else {
                        if (t < t0) { ok = false; break }
                        if (t < t1) t1 = t
                    }
                }
            }
            if (!ok) {
                if (run.n > 1) out(run)
                run = Run()
                continue
            }
            if (t0 > 0f && run.n > 0) {
                if (run.n > 1) out(run)
                run = Run()
            }
            if (run.n == 0) run.add(x0 + t0 * dx, y0 + t0 * dy)
            run.add(x0 + t1 * dx, y0 + t1 * dy)
            if (t1 < 1f) {
                if (run.n > 1) out(run)
                run = Run()
            }
        }
        if (run.n > 1) out(run)
    }
}
