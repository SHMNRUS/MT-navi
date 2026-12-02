package dev.chronosbridge.map

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.cos
import kotlin.math.hypot

/** Дорога: класс (0 - обычная, 1 - средняя, 2 - главная) и вершины xy в метрах от центра кэша (x - восток, y - север). */
class Road(val cls: Int, val xy: FloatArray)

class RoadSnapshot(val lat: Double, val lon: Double, val roads: List<Road>)

/**
 * Дороги вокруг текущего положения из OpenStreetMap: сначала из офлайн-файла PMTiles (если выбран и покрывает место),
 * иначе из интернета (Overpass API). Берём круг радиусом 600 м
 * и обновляем, когда отъехали от центра больше чем на 200 м. Запрос идёт в фоне, старые данные
 * показываются, пока грузятся новые.
 */
class RoadCache {
    @Volatile var snapshot: RoadSnapshot? = null
        private set
    @Volatile var lastError: String = ""
        private set
    /** Откуда последние дороги: "офлайн-файл" или "интернет". */
    @Volatile var source: String = ""
        private set
    @Volatile private var fetching = false
    @Volatile private var retryAfter = 0L

    companion object {
        private const val RADIUS_M = 600
        private const val REFETCH_M = 200.0
        private val MIRRORS = arrayOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter"
        )
        private const val KINDS =
            "motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|" +
                "motorway_link|trunk_link|primary_link|secondary_link|tertiary_link"

        fun classOf(highway: String): Int = when (highway) {
            "motorway", "trunk", "primary", "motorway_link", "trunk_link", "primary_link" -> 2
            "secondary", "tertiary", "secondary_link", "tertiary_link" -> 1
            else -> 0
        }
    }

    /** Вызывать при каждой точке GPS: сама решит, нужна ли новая загрузка. */
    fun ensure(lat: Double, lon: Double) {
        if (fetching || System.currentTimeMillis() < retryAfter) return
        val s = snapshot
        if (s != null) {
            val x = (lon - s.lon) * 111320.0 * cos(Math.toRadians(s.lat))
            val y = (lat - s.lat) * 110540.0
            if (hypot(x, y) < REFETCH_M) return
        }
        fetching = true
        Thread {
            try {
                snapshot = load(lat, lon)
                lastError = ""
            } catch (t: Throwable) {
                lastError = t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "")
                retryAfter = System.currentTimeMillis() + 8_000
            } finally {
                fetching = false
            }
        }.start()
    }

    private fun load(lat: Double, lon: Double): RoadSnapshot {
        try {
            OfflineRoads.load(lat, lon, RADIUS_M)?.let { source = "офлайн-файл"; return it }
        } catch (t: Throwable) {
            // битый файл или ошибка чтения - не стоим, берём интернет
            lastError = "офлайн-файл: " + t.javaClass.simpleName + (t.message?.let { ": $it" } ?: "")
        }
        source = "интернет"
        val query = "[out:json][timeout:15];way[\"highway\"~\"^($KINDS)\$\"](around:$RADIUS_M,$lat,$lon);out geom qt;"
        val errors = StringBuilder()
        for (url in MIRRORS) {
            try {
                return parse(download(url, query), lat, lon)
            } catch (t: Throwable) {
                // коротко запоминаем, какое зеркало что ответило (видно в строке «Карта» в приложении)
                errors.append(URL(url).host.removePrefix("overpass").removePrefix("-api").trim('.')).append(": ")
                    .append(t.javaClass.simpleName.removeSuffix("Exception")).append("; ")
            }
        }
        throw IOException(errors.toString())
    }

    private fun download(url: String, query: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 6_000
            conn.readTimeout = 18_000
            conn.setRequestProperty("User-Agent", "ChronosBridge/0.1 (personal project)")
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(("data=" + URLEncoder.encode(query, "UTF-8")).toByteArray()) }
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(text: String, lat0: Double, lon0: Double): RoadSnapshot {
        val kx = 111320.0 * cos(Math.toRadians(lat0))
        val ky = 110540.0
        val els = JSONObject(text).getJSONArray("elements")
        val roads = ArrayList<Road>(els.length())
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            if (e.optString("type") != "way") continue
            val hw = e.optJSONObject("tags")?.optString("highway").orEmpty()
            if (hw.isEmpty()) continue
            val g = e.optJSONArray("geometry") ?: continue
            val n = g.length()
            if (n < 2) continue
            val xy = FloatArray(n * 2)
            for (j in 0 until n) {
                val p = g.getJSONObject(j)
                xy[2 * j] = ((p.getDouble("lon") - lon0) * kx).toFloat()
                xy[2 * j + 1] = ((p.getDouble("lat") - lat0) * ky).toFloat()
            }
            roads.add(Road(classOf(hw), xy))
        }
        return RoadSnapshot(lat0, lon0, roads)
    }
}
