package dev.chronosbridge.map

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Регион из списка regions.json: файл .pmtiles по ссылке. */
class Region(val id: String, val name: String, val url: String, val sizeMb: Int, val sha256: String)

/** Состояние региона в приложении. */
class RegionState(val kind: Int, val done: Long = 0, val total: Long = 0, val text: String = "") {
    companion object {
        const val NONE = 0       // не скачан
        const val RUNNING = 1    // качается (или ждёт сеть)
        const val FINALIZING = 2 // докачан, проверяется
        const val INSTALLED = 3  // установлен
        const val FAILED = 4     // ошибка, текст в text
    }
}

/**
 * Загрузка карт по регионам. Список регионов - файл regions.json по вашей ссылке (формат см. README и regions.example.json).
 * Качает системный DownloadManager: докачка, ожидание Wi-Fi, уведомление и работа в фоне - на нём.
 * Файл сначала качается как *.part, затем проверяется (формат PMTiles и sha256, если указан) и переименовывается в *.pmtiles.
 */
object RegionStore {
    private const val PREFS = "bridge"
    private const val KEY_CATALOG = "regions_url"
    private const val KEY_CACHE = "regions_json"
    private const val KEY_WIFI = "regions_wifi_only"
    private const val KEY_DL = "region_dl_"     // + id -> номер загрузки в DownloadManager
    private const val KEY_SHA = "region_sha_"   // + id -> ожидаемая sha256
    private const val KEY_ERR = "region_err_"   // + id -> последняя ошибка проверки

    private val finalizing = HashSet<String>()

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Список регионов по умолчанию (файл в репозитории проекта). Можно заменить на свой в окне «Карты регионов». */
    const val DEFAULT_CATALOG = "https://raw.githubusercontent.com/SHMNRUS/MT-navi/main/maps/regions.json"
    /** Запасная ссылка, пока ветка с картами не слита в main. */
    private const val FALLBACK_CATALOG = "https://raw.githubusercontent.com/SHMNRUS/MT-navi/claude/regions-maps/maps/regions.json"

    fun catalogUrl(ctx: Context): String =
        (sp(ctx).getString(KEY_CATALOG, "") ?: "").ifBlank { DEFAULT_CATALOG }
    fun setCatalogUrl(ctx: Context, url: String) = sp(ctx).edit().putString(KEY_CATALOG, url.trim()).apply()
    fun wifiOnly(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_WIFI, true)
    fun setWifiOnly(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean(KEY_WIFI, v).apply()

    // ---- список регионов ----

    /** id для имени файла: только a-z, 0-9, _ и -. */
    fun safeId(s: String): String {
        val id = s.lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_')
        return if (id.isEmpty()) "region" + (s.hashCode().toLong() and 0xFFFFFFFFL).toString(16) else id.take(60)
    }

    fun parse(json: String): List<Region> {
        val arr = JSONObject(json).getJSONArray("regions")
        val out = ArrayList<Region>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val url = o.getString("url").trim()
            if (!url.startsWith("https://")) throw IOException("у региона ${o.optString("name")} ссылка не https://")
            val name = o.getString("name")
            out.add(
                Region(
                    id = safeId(o.optString("id").ifEmpty { name }),
                    name = name,
                    url = url,
                    sizeMb = o.optInt("size_mb", 0),
                    sha256 = o.optString("sha256").trim().lowercase()
                )
            )
        }
        return out
    }

    /** Последний успешно загруженный список (работает без интернета). */
    fun cached(ctx: Context): List<Region> = try {
        sp(ctx).getString(KEY_CACHE, null)?.let { parse(it) } ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    /** Скачивает список регионов по сохранённой ссылке (блокирует поток). */
    fun fetchCatalog(ctx: Context): List<Region> {
        val url = catalogUrl(ctx)
        if (!url.startsWith("https://")) throw IOException("укажите ссылку на regions.json, она должна начинаться с https://")
        val text = try {
            download(url)
        } catch (t: IOException) {
            if (url != DEFAULT_CATALOG) throw t
            try { download(FALLBACK_CATALOG) } catch (_: IOException) { throw t }
        }
        val list = parse(text) // проверяем разбор до сохранения
        sp(ctx).edit().putString(KEY_CACHE, text).apply()
        return list
    }

    private fun download(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "ChronosBridge/0.1 (personal project)")
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.use { it.readLimited(1 shl 20) }.toString(Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private fun java.io.InputStream.readLimited(limit: Int): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            bos.write(buf, 0, n)
            if (bos.size() > limit) throw IOException("список регионов слишком большой")
        }
        return bos.toByteArray()
    }

    // ---- загрузка ----

    private fun dm(ctx: Context) = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    /** Номера id, по которым идёт или ждёт проверки загрузка. */
    fun pendingIds(ctx: Context): List<String> =
        sp(ctx).all.keys.filter { it.startsWith(KEY_DL) }.map { it.removePrefix(KEY_DL) }.sorted()

    fun installedFile(ctx: Context, id: String): File? =
        OfflineRoads.regionsDir(ctx)?.let { File(it, "$id.pmtiles") }?.takeIf { it.isFile }

    /** Запускает загрузку. Возвращает текст ошибки или null. */
    fun start(ctx: Context, r: Region): String? {
        val dir = OfflineRoads.regionsDir(ctx) ?: return "нет доступной памяти для карт"
        dir.mkdirs()
        val s = sp(ctx)
        if (s.contains(KEY_DL + r.id)) return null // уже качается
        File(dir, r.id + ".part").delete()
        if (r.sizeMb > 0 && dir.usableSpace < r.sizeMb * 1_048_576L * 11 / 10) {
            return "мало места: нужно около ${r.sizeMb} МБ"
        }
        return try {
            val req = DownloadManager.Request(Uri.parse(r.url))
                .setTitle(r.name)
                .setDescription("Карта региона")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setAllowedOverMetered(!wifiOnly(ctx))
                .setDestinationInExternalFilesDir(ctx, "maps", r.id + ".part")
            val dlId = dm(ctx).enqueue(req)
            s.edit().putLong(KEY_DL + r.id, dlId).putString(KEY_SHA + r.id, r.sha256).remove(KEY_ERR + r.id).apply()
            null
        } catch (t: Throwable) {
            "не удалось начать загрузку: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /** Отмена загрузки. */
    fun cancel(ctx: Context, id: String) {
        val s = sp(ctx)
        val dlId = s.getLong(KEY_DL + id, -1L)
        if (dlId >= 0) try { dm(ctx).remove(dlId) } catch (_: Throwable) {}
        s.edit().remove(KEY_DL + id).remove(KEY_SHA + id).apply()
        OfflineRoads.regionsDir(ctx)?.let { File(it, "$id.part").delete() }
    }

    /** Удаляет установленный регион. */
    fun delete(ctx: Context, id: String) {
        installedFile(ctx, id)?.delete()
        sp(ctx).edit().remove(KEY_ERR + id).apply()
        OfflineRoads.reload(ctx)
    }

    private fun pausedText(reason: Int) = when (reason) {
        DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "ждёт Wi-Fi"
        DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "ждёт сеть"
        DownloadManager.PAUSED_WAITING_TO_RETRY -> "повтор через время"
        else -> "пауза"
    }

    private fun failedText(reason: Int) = when {
        reason in 100..599 -> "сервер ответил HTTP $reason"
        reason == DownloadManager.ERROR_INSUFFICIENT_SPACE -> "не хватило места"
        reason == DownloadManager.ERROR_DEVICE_NOT_FOUND -> "нет карты памяти"
        reason == DownloadManager.ERROR_CANNOT_RESUME -> "не удалось докачать"
        reason == DownloadManager.ERROR_HTTP_DATA_ERROR -> "ошибка передачи данных"
        reason == DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "слишком много переадресаций"
        else -> "код ошибки $reason"
    }

    /** Состояние региона; заодно запускает проверку докачанного файла. */
    fun state(ctx: Context, id: String): RegionState {
        val s = sp(ctx)
        val dlId = s.getLong(KEY_DL + id, -1L)
        if (dlId >= 0) {
            synchronized(finalizing) { if (id in finalizing) return RegionState(RegionState.FINALIZING, text = "проверка файла…") }
            try {
                dm(ctx).query(DownloadManager.Query().setFilterById(dlId))?.use { c ->
                    if (c.moveToFirst()) {
                        val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        when (status) {
                            DownloadManager.STATUS_SUCCESSFUL -> {
                                val local = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
                                startFinalize(ctx, id, dlId, local)
                                return RegionState(RegionState.FINALIZING, text = "проверка файла…")
                            }
                            DownloadManager.STATUS_FAILED -> {
                                val text = failedText(reason)
                                cancel(ctx, id)
                                s.edit().putString(KEY_ERR + id, text).apply()
                                return RegionState(RegionState.FAILED, text = text)
                            }
                            DownloadManager.STATUS_PAUSED ->
                                return RegionState(RegionState.RUNNING, done, total, pausedText(reason))
                            else -> return RegionState(RegionState.RUNNING, done, total)
                        }
                    }
                }
            } catch (_: Throwable) {}
            // загрузку убрали из системы (например, из шторки) - забываем
            s.edit().remove(KEY_DL + id).remove(KEY_SHA + id).apply()
        }
        installedFile(ctx, id)?.let { return RegionState(RegionState.INSTALLED, done = it.length(), total = it.length()) }
        val err = s.getString(KEY_ERR + id, null)
        return if (err != null) RegionState(RegionState.FAILED, text = err) else RegionState(RegionState.NONE)
    }

    /** Проверка докачанного файла в фоне: формат PMTiles, sha256, переименование, подключение. */
    private fun startFinalize(ctx: Context, id: String, dlId: Long, localUri: String?) {
        synchronized(finalizing) { if (!finalizing.add(id)) return }
        val app = ctx.applicationContext
        Thread {
            val s = sp(app)
            val dir = OfflineRoads.regionsDir(app)
            var part: File? = localUri?.let { Uri.parse(it).path }?.let { File(it) }
            if (part == null || !part.isFile) part = dir?.let { File(it, "$id.part") }
            var error: String? = null
            try {
                if (dir == null || part == null || !part.isFile) throw IOException("файл не найден")
                OfflineRoads.validate(part)
                val want = s.getString(KEY_SHA + id, "") ?: ""
                if (want.isNotEmpty()) {
                    val got = sha256(part)
                    if (!got.equals(want, ignoreCase = true)) throw IOException("не совпала контрольная сумма sha256")
                }
                val target = File(dir, "$id.pmtiles")
                target.delete()
                if (!part.renameTo(target)) throw IOException("не удалось переименовать файл")
            } catch (t: Throwable) {
                error = "файл не подошёл: " + (t.message ?: t.javaClass.simpleName)
                part?.delete()
            }
            try { dm(app).remove(dlId) } catch (_: Throwable) {}
            val ed = s.edit().remove(KEY_DL + id).remove(KEY_SHA + id)
            if (error != null) ed.putString(KEY_ERR + id, error) else ed.remove(KEY_ERR + id)
            ed.apply()
            synchronized(finalizing) { finalizing.remove(id) }
            OfflineRoads.reload(app)
        }.start()
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Размер в человеческом виде. */
    fun sizeText(bytes: Long): String =
        if (bytes >= 1_048_576L * 1024) "%.1f ГБ".format(bytes / 1_073_741_824.0) else "${bytes / 1_048_576} МБ"
}
