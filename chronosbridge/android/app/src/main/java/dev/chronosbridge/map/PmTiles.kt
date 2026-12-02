package dev.chronosbridge.map

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.GZIPInputStream

/**
 * Чтение PMTiles v3 (один файл с векторными тайлами). Только чтение; тайлы MVT; сжатие тайлов и каталогов
 * none или gzip (так пишут planetiler и tilemaker по умолчанию). Вызывать из одного фонового потока.
 */
class PmTiles(private val ch: FileChannel, private val owner: Closeable? = null) : Closeable {
    val minZoom: Int
    val maxZoom: Int
    val minLon: Double
    val minLat: Double
    val maxLon: Double
    val maxLat: Double

    private val rootOff: Long
    private val rootLen: Long
    private val leafOff: Long
    private val dataOff: Long
    private val dirComp: Int
    private val tileComp: Int

    private class Dir(val ids: LongArray, val runs: IntArray, val lens: IntArray, val offs: LongArray)

    private var root: Dir? = null
    private val leafCache = object : LinkedHashMap<Long, Dir>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Dir>?) = size > 24
    }

    init {
        val h = read(0, 127)
        if (String(h, 0, 7, Charsets.US_ASCII) != "PMTiles") throw IOException("это не файл PMTiles")
        if (h[7].toInt() != 3) throw IOException("поддерживается только PMTiles версии 3")
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        rootOff = b.getLong(8)
        rootLen = b.getLong(16)
        leafOff = b.getLong(40)
        dataOff = b.getLong(56)
        dirComp = h[97].toInt()
        tileComp = h[98].toInt()
        if (h[99].toInt() != 1) throw IOException("в файле не векторные тайлы (MVT)")
        minZoom = h[100].toInt() and 0xFF
        maxZoom = h[101].toInt() and 0xFF
        minLon = b.getInt(102) / 1e7
        minLat = b.getInt(106) / 1e7
        maxLon = b.getInt(110) / 1e7
        maxLat = b.getInt(114) / 1e7
    }

    private fun read(offset: Long, len: Int): ByteArray {
        val buf = ByteBuffer.allocate(len)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = ch.read(buf, pos)
            if (n < 0) throw EOFException("файл PMTiles оборван")
            pos += n
        }
        return buf.array()
    }

    private fun decompress(b: ByteArray, comp: Int): ByteArray = when (comp) {
        0, 1 -> b
        2 -> GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() }
        else -> throw IOException("сжатие тайлов ($comp) не поддерживается, нужен gzip")
    }

    private class Varint(val b: ByteArray) {
        var p = 0
        fun next(): Long {
            var shift = 0
            var r = 0L
            while (true) {
                val x = b[p++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl shift)
                if (x < 0x80) return r
                shift += 7
            }
        }
    }

    private fun readDir(off: Long, len: Long): Dir {
        val r = Varint(decompress(read(off, len.toInt()), dirComp))
        val n = r.next().toInt()
        val ids = LongArray(n)
        var last = 0L
        for (i in 0 until n) { last += r.next(); ids[i] = last }
        val runs = IntArray(n)
        for (i in 0 until n) runs[i] = r.next().toInt()
        val lens = IntArray(n)
        for (i in 0 until n) lens[i] = r.next().toInt()
        val offs = LongArray(n)
        for (i in 0 until n) {
            val v = r.next()
            offs[i] = if (v == 0L && i > 0) offs[i - 1] + lens[i - 1] else v - 1
        }
        return Dir(ids, runs, lens, offs)
    }

    /** Тайл z/x/y (схема XYZ, y сверху) - сырые байты MVT или null, если такого тайла в файле нет. */
    fun getTile(z: Int, x: Int, y: Int): ByteArray? {
        if (z < minZoom || z > maxZoom) return null
        val id = tileId(z, x, y)
        var off = rootOff
        var len = rootLen
        for (depth in 0 until 4) {
            val dir: Dir = if (depth == 0) {
                root ?: readDir(off, len).also { root = it }
            } else {
                leafCache.getOrPut(off) { readDir(off, len) }
            }
            // последняя запись с ids <= id
            var lo = 0
            var hi = dir.ids.size - 1
            var i = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (dir.ids[mid] <= id) { i = mid; lo = mid + 1 } else hi = mid - 1
            }
            if (i < 0) return null
            if (dir.runs[i] > 0) {
                if (id >= dir.ids[i] + dir.runs[i]) return null
                return decompress(read(dataOff + dir.offs[i], dir.lens[i]), tileComp)
            }
            off = leafOff + dir.offs[i]
            len = dir.lens[i].toLong()
        }
        return null
    }

    override fun close() {
        try { ch.close() } catch (_: Throwable) {}
        try { owner?.close() } catch (_: Throwable) {}
    }

    companion object {
        /** Номер тайла вдоль кривой Гильберта по всем масштабам (как в спецификации PMTiles). */
        fun tileId(z: Int, x: Int, y: Int): Long {
            var acc = 0L
            for (t in 0 until z) acc += 1L shl (2 * t)
            val n = 1L shl z
            var tx = x.toLong()
            var ty = y.toLong()
            var d = 0L
            var s = n / 2
            while (s > 0) {
                val rx = if ((tx and s) > 0) 1L else 0L
                val ry = if ((ty and s) > 0) 1L else 0L
                d += s * s * ((3 * rx) xor ry)
                if (ry == 0L) {
                    if (rx == 1L) { tx = n - 1 - tx; ty = n - 1 - ty }
                    val t = tx; tx = ty; ty = t
                }
                s /= 2
            }
            return acc + d
        }
    }
}

/** Минимальный разбор векторного тайла (Mapbox Vector Tile): только линии дорог из слоя transportation (схема OpenMapTiles). */
object Mvt {
    /** Дорога в долях тайла: x вправо, y вниз, 0..1 (за границей - буфер тайла). cls как в Road: 0, 1, 2. */
    class Line(val cls: Int, val pts: FloatArray)

    private class Pb(val b: ByteArray, var p: Int, val end: Int) {
        fun more() = p < end
        fun varint(): Long {
            var s = 0
            var r = 0L
            while (true) {
                val x = b[p++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl s)
                if (x < 0x80) return r
                s += 7
            }
        }
        fun len(): Int = varint().toInt()
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> p += 8
                2 -> p += len()
                5 -> p += 4
                else -> throw IOException("тайл повреждён (protobuf, тип $wire)")
            }
        }
    }

    fun roadClass(c: String?): Int = when (c) {
        "motorway", "trunk", "primary" -> 2
        "secondary", "tertiary" -> 1
        "minor" -> 0
        else -> -1 // service, track, path, rail, ferry и прочее на мини-карту не берём
    }

    fun transportationLines(data: ByteArray): List<Line> {
        val out = ArrayList<Line>()
        val t = Pb(data, 0, data.size)
        while (t.more()) {
            val tag = t.varint().toInt()
            if (tag == ((3 shl 3) or 2)) {
                val n = t.len()
                layer(data, t.p, t.p + n, out)
                t.p += n
            } else {
                t.skip(tag and 7)
            }
        }
        return out
    }

    private fun layer(b: ByteArray, start: Int, end: Int, out: MutableList<Line>) {
        val r = Pb(b, start, end)
        var name = ""
        var extent = 4096
        val keys = ArrayList<String>()
        val vals = ArrayList<String?>()
        val feats = ArrayList<IntArray>()
        while (r.more()) {
            val tag = r.varint().toInt()
            when (tag) {
                (1 shl 3) or 2 -> { val n = r.len(); name = String(b, r.p, n, Charsets.UTF_8); r.p += n }
                (2 shl 3) or 2 -> { val n = r.len(); feats.add(intArrayOf(r.p, r.p + n)); r.p += n }
                (3 shl 3) or 2 -> { val n = r.len(); keys.add(String(b, r.p, n, Charsets.UTF_8)); r.p += n }
                (4 shl 3) or 2 -> { val n = r.len(); vals.add(stringValue(b, r.p, r.p + n)); r.p += n }
                (5 shl 3) or 0 -> extent = r.varint().toInt()
                else -> r.skip(tag and 7)
            }
        }
        if (name != "transportation") return
        for (f in feats) feature(b, f[0], f[1], keys, vals, extent, out)
    }

    private fun stringValue(b: ByteArray, start: Int, end: Int): String? {
        val r = Pb(b, start, end)
        while (r.more()) {
            val tag = r.varint().toInt()
            if (tag == ((1 shl 3) or 2)) {
                val n = r.len()
                return String(b, r.p, n, Charsets.UTF_8)
            }
            r.skip(tag and 7)
        }
        return null
    }

    private fun feature(
        b: ByteArray, start: Int, end: Int,
        keys: List<String>, vals: List<String?>, extent: Int, out: MutableList<Line>
    ) {
        val r = Pb(b, start, end)
        var type = 0
        var tagS = -1
        var tagE = -1
        var geoS = -1
        var geoE = -1
        while (r.more()) {
            val tag = r.varint().toInt()
            when (tag) {
                (2 shl 3) or 2 -> { val n = r.len(); tagS = r.p; tagE = r.p + n; r.p += n }
                (3 shl 3) or 0 -> type = r.varint().toInt()
                (4 shl 3) or 2 -> { val n = r.len(); geoS = r.p; geoE = r.p + n; r.p += n }
                else -> r.skip(tag and 7)
            }
        }
        if (type != 2 || geoS < 0) return // нужны только линии

        var className: String? = null
        if (tagS >= 0) {
            val tr = Pb(b, tagS, tagE)
            while (tr.more()) {
                val k = tr.varint().toInt()
                if (!tr.more()) break
                val v = tr.varint().toInt()
                if (k < keys.size && keys[k] == "class") className = vals.getOrNull(v)
            }
        }
        val cls = roadClass(className)
        if (cls < 0) return

        val g = Pb(b, geoS, geoE)
        var x = 0
        var y = 0
        var cur = ArrayList<Float>()
        fun flush() {
            if (cur.size >= 4) out.add(Line(cls, cur.toFloatArray()))
            cur = ArrayList()
        }
        while (g.more()) {
            val cmd = g.varint().toInt()
            val id = cmd and 7
            val count = cmd ushr 3
            when (id) {
                1, 2 -> for (i in 0 until count) {
                    val dx = g.varint().toInt()
                    val dy = g.varint().toInt()
                    x += (dx ushr 1) xor -(dx and 1)
                    y += (dy ushr 1) xor -(dy and 1)
                    if (id == 1) flush() // MoveTo начинает новую линию
                    cur.add(x.toFloat() / extent)
                    cur.add(y.toFloat() / extent)
                }
                7 -> {}
                else -> return
            }
        }
        flush()
    }
}
