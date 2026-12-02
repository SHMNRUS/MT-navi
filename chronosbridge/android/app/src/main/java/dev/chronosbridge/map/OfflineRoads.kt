package dev.chronosbridge.map

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Дороги из офлайн-файлов PMTiles (данные © OpenStreetMap contributors, ODbL) вместо запроса в интернет.
 * Источники: файлы регионов, скачанные в приложении (папка maps), и один файл, выбранный вручную.
 * Нужен слой transportation схемы OpenMapTiles (его делает planetiler по умолчанию, см. README).
 */
object OfflineRoads {
    private const val PREFS = "bridge"
    private const val KEY_URI = "pmtiles_uri"
    private const val KEY_NAME = "pmtiles_name"
    private const val ZOOM = 14 // здесь в тайлах планетилера есть все улицы

    @Volatile private var files: List<PmTiles> = emptyList()
    @Volatile private var loaded = false
    @Volatile var info: String = "нет файлов"
        private set

    /** Папка файлов регионов (в памяти приложения, удаляется вместе с ним). */
    fun regionsDir(ctx: Context): File? = ctx.getExternalFilesDir("maps")

    fun regionFiles(ctx: Context): List<File> =
        regionsDir(ctx)?.listFiles { f -> f.isFile && f.name.endsWith(".pmtiles") }?.sortedBy { it.name } ?: emptyList()

    /** Подключает файлы при первом обращении. Безопасно вызывать много раз. */
    @Synchronized
    fun restore(ctx: Context) {
        if (!loaded) reload(ctx)
    }

    /** Перечитывает файлы: после скачивания, удаления или выбора файла. */
    @Synchronized
    fun reload(ctx: Context) {
        val old = files
        val opened = ArrayList<PmTiles>()
        val names = ArrayList<String>()
        val errors = ArrayList<String>()
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.getString(KEY_URI, null)?.let { uri ->
            val name = sp.getString(KEY_NAME, null) ?: "выбранный файл"
            try {
                opened.add(openUri(ctx, Uri.parse(uri)))
                names.add(name)
            } catch (t: Throwable) {
                errors.add("$name: ${t.message ?: t.javaClass.simpleName}")
            }
        }
        for (f in regionFiles(ctx)) {
            try {
                opened.add(openFile(f))
                names.add(f.nameWithoutExtension)
            } catch (t: Throwable) {
                errors.add("${f.name}: ${t.message ?: t.javaClass.simpleName}")
            }
        }
        files = opened
        loaded = true
        for (p in old) p.close()
        info = (if (names.isEmpty()) "нет файлов" else "${names.size} шт.: " + names.joinToString(", ")) +
            (if (errors.isEmpty()) "" else " (не открылись: " + errors.joinToString("; ") + ")")
    }

    /** Файл, выбранный пользователем вручную: проверяем и запоминаем. Бросает исключение с понятным текстом. */
    @Synchronized
    fun choose(ctx: Context, uri: Uri) {
        openUri(ctx, uri).close() // только проверка, что это годный PMTiles
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_URI, uri.toString()).putString(KEY_NAME, displayName(ctx, uri) ?: "выбранный файл").apply()
        reload(ctx)
    }

    /** Убрать вручную выбранный файл (скачанные регионы не трогаем). */
    @Synchronized
    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_URI).remove(KEY_NAME).apply()
        reload(ctx)
    }

    private fun displayName(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Throwable) { null }

    private fun openUri(ctx: Context, uri: Uri): PmTiles {
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("не удалось открыть файл")
        return try {
            PmTiles(FileInputStream(pfd.fileDescriptor).channel, pfd)
        } catch (t: Throwable) {
            try { pfd.close() } catch (_: Throwable) {}
            throw t
        }
    }

    /** Проверяет, что файл - годный PMTiles (бросает исключение, если нет). */
    fun validate(file: File) {
        openFile(file).close()
    }

    private fun openFile(f: File): PmTiles {
        val fis = FileInputStream(f)
        return try {
            PmTiles(fis.channel, fis)
        } catch (t: Throwable) {
            try { fis.close() } catch (_: Throwable) {}
            throw t
        }
    }

    /**
     * Дороги вокруг точки в радиусе radiusM из всех файлов. null - файлов нет или ни в одном нет тайлов этого места
     * (тогда RoadCache возьмёт дороги из интернета).
     */
    fun load(lat0: Double, lon0: Double, radiusM: Int): RoadSnapshot? {
        val list = files
        if (list.isEmpty()) return null
        val roads = ArrayList<Road>()
        var found = false
        for (tiles in list) {
            if (loadFrom(tiles, lat0, lon0, radiusM, roads)) found = true
        }
        return if (found) RoadSnapshot(lat0, lon0, roads) else null
    }

    private fun loadFrom(tiles: PmTiles, lat0: Double, lon0: Double, radiusM: Int, roads: MutableList<Road>): Boolean {
        val z = min(ZOOM, tiles.maxZoom)
        if (z < tiles.minZoom) return false
        val n = 1 shl z

        val kx = 111320.0 * cos(Math.toRadians(lat0))
        val ky = 110540.0
        val dLon = radiusM / kx
        val dLat = radiusM / ky
        val x0 = tileX(lon0 - dLon, n).coerceIn(0, n - 1)
        val x1 = tileX(lon0 + dLon, n).coerceIn(0, n - 1)
        val y0 = tileY(lat0 + dLat, n).coerceIn(0, n - 1)
        val y1 = tileY(lat0 - dLat, n).coerceIn(0, n - 1)

        var found = false
        for (ty in y0..y1) for (tx in x0..x1) {
            val data = tiles.getTile(z, tx, ty) ?: continue
            found = true
            for (line in Mvt.transportationLines(data)) {
                val m = line.pts.size / 2
                val xy = FloatArray(line.pts.size)
                var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
                var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                for (j in 0 until m) {
                    val gx = (tx.toDouble() + line.pts[2 * j]) / n
                    val gy = (ty.toDouble() + line.pts[2 * j + 1]) / n
                    val lon = gx * 360.0 - 180.0
                    val lat = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * gy))))
                    val px = ((lon - lon0) * kx).toFloat()
                    val py = ((lat - lat0) * ky).toFloat()
                    xy[2 * j] = px
                    xy[2 * j + 1] = py
                    if (px < minX) minX = px
                    if (px > maxX) maxX = px
                    if (py < minY) minY = py
                    if (py > maxY) maxY = py
                }
                // далёкие дороги из соседних тайлов не храним
                if (maxX < -radiusM || minX > radiusM || maxY < -radiusM || minY > radiusM) continue
                roads.add(Road(line.cls, xy))
            }
        }
        return found
    }

    private fun tileX(lon: Double, n: Int): Int = floor((lon + 180.0) / 360.0 * n).toInt()

    private fun tileY(lat: Double, n: Int): Int {
        val r = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
        return floor((1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * n).toInt()
    }
}
