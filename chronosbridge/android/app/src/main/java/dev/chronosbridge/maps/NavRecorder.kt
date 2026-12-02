package dev.chronosbridge.maps

import android.app.Notification
import android.content.ContentValues
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RemoteViews
import android.widget.TextView
import dev.chronosbridge.BridgeListenerService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Запись того, что навигатор кладёт в уведомление ("шторку"): все поля extras, дерево кастомной вёрстки
 * (RemoteViews: тексты, id, видимость, картинки) и PNG-снимки этой вёрстки и картинок.
 * Результат - zip в Загрузки/ChronosBridge: dump.txt + images (PNG-файлы).
 */
@Suppress("DEPRECATION")
object NavRecorder {
    @Volatile var active = false
        private set
    @Volatile var entryCount = 0
        private set
    @Volatile var imageCount = 0
        private set
    @Volatile var lastError = ""
        private set

    private const val MAX_IMAGES = 150
    private const val MAX_IMAGE_BYTES = 30L * 1024 * 1024
    private const val MAX_TEXT_CHARS = 6_000_000
    private const val MIN_INTERVAL_MS = 400L
    private const val SHOT_EVERY_MS = 5_000L
    private const val GRAY = 0xFF7F7F7F

    private val lock = Any()
    private val entries = StringBuilder()
    private val images = LinkedHashMap<String, ByteArray>()
    private val imageByCrc = HashMap<Long, String>()
    private val lastSig = HashMap<String, Long>()
    private val lastStruct = HashMap<String, Long>()
    private val lastShotAt = HashMap<String, Long>()
    private var imageBytes = 0L
    private var lastAt = 0L
    private var startWall = 0L
    private var startReal = 0L
    private var entryNo = 0

    fun start() {
        synchronized(lock) {
            entries.setLength(0)
            images.clear(); imageByCrc.clear()
            lastSig.clear(); lastStruct.clear(); lastShotAt.clear()
            imageBytes = 0; lastAt = 0; entryNo = 0
            entryCount = 0; imageCount = 0; lastError = ""
            startWall = System.currentTimeMillis()
            startReal = SystemClock.elapsedRealtime()
            active = true
        }
        BridgeListenerService.instance?.captureActiveNow() // сразу снять то, что уже висит в шторке
    }

    fun capture(ctx: Context, sbn: StatusBarNotification, force: Boolean = false) {
        if (!active) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastAt < MIN_INTERVAL_MS) return
        lastAt = now
        try {
            synchronized(lock) { doCapture(ctx, sbn, now) }
        } catch (t: Throwable) {
            lastError = t.javaClass.simpleName + ": " + t.message
        }
    }

    // ---------- сохранение ----------

    /** Останавливает запись и пишет zip. Возвращает uri (Android 10+) и текст для пользователя. */
    fun stopAndSave(ctx: Context): Pair<Uri?, String> {
        synchronized(lock) {
            active = false
            if (entryNo == 0) {
                return Pair(null, "Уведомлений навигатора не пришло, сохранять нечего.\n" +
                    "Проверьте, что навигация запущена, а в доступе к уведомлениям включён Chronos Bridge." +
                    (if (lastError.isNotEmpty()) "\nОшибка при записи: $lastError" else ""))
            }
            val name = "chronos_navdump_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".zip"
            return try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ChronosBridge")
                    }
                    val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        ?: throw IllegalStateException("MediaStore вернул null")
                    ctx.contentResolver.openOutputStream(uri)?.use { writeZip(ctx, it) }
                        ?: throw IllegalStateException("не удалось открыть файл")
                    Pair(uri, "Сохранено: Загрузки/ChronosBridge/$name\nЗаписей: $entryNo, картинок: ${images.size}.\n" +
                        "В файле могут быть названия улиц и пункт назначения - просмотрите перед отправкой.")
                } else {
                    val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
                    val f = File(dir, name)
                    f.outputStream().use { writeZip(ctx, it) }
                    Pair(null, "Сохранено: ${f.absolutePath}\nЗаписей: $entryNo, картинок: ${images.size}.")
                }
            } catch (t: Throwable) {
                Pair(null, "Не удалось сохранить: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun writeZip(ctx: Context, out: OutputStream) {
        val head = StringBuilder()
        head.append("Chronos Bridge: запись уведомлений навигатора\n")
        head.append("Устройство: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(", Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
        head.append("Начало: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(startWall))).append('\n')
        for (p in NavSources.all) {
            val v = try { ctx.packageManager.getPackageInfo(p, 0).versionName } catch (_: Throwable) { "не установлено" }
            head.append(p).append(": ").append(v).append('\n')
        }
        head.append("Записей: ").append(entryNo).append(", картинок: ").append(images.size).append("\n\n")
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("dump.txt"))
            z.write((head.toString() + entries.toString()).toByteArray(Charsets.UTF_8))
            z.closeEntry()
            for ((n, d) in images) {
                z.putNextEntry(ZipEntry("images/$n"))
                z.write(d)
                z.closeEntry()
            }
        }
    }

    // ---------- сбор ----------

    private class Sink(val text: StringBuilder, val struct: CRC32)

    private fun doCapture(ctx: Context, sbn: StatusBarNotification, now: Long) {
        if (entries.length > MAX_TEXT_CHARS) return
        val n = sbn.notification
        val pkg = sbn.packageName
        val full = StringBuilder()
        val shots = ArrayList<Pair<String, Bitmap>>()
        val views = ArrayList<Pair<String, View>>()
        val struct = CRC32()

        full.append("flags=").append(n.flags).append(" category=").append(n.category)
            .append(" channel=").append(n.channelId).append(" group=").append(n.group)
            .append(" visibility=").append(n.visibility).append(" color=").append(n.color).append('\n')
        full.append("ticker=").append(n.tickerText).append('\n')
        n.actions?.forEach { full.append("action: ").append(it.title).append('\n') }

        full.append("-- extras --\n")
        describeBundle(ctx, n.extras, 0, full, shots)
        n.getLargeIcon()?.let { ic ->
            full.append("largeIcon: ").append(ic.toString()).append('\n')
            iconBitmap(ctx, ic)?.let { shots.add("largeIcon" to it) }
        }

        full.append("-- custom views --\n")
        describeViews(ctx, pkg, "contentView", n.contentView, full, struct, views)
        describeViews(ctx, pkg, "bigContentView", n.bigContentView, full, struct, views)
        describeViews(ctx, pkg, "headsUpContentView", n.headsUpContentView, full, struct, views)

        // не пишем запись, если ничего не изменилось с прошлого раза
        val crc = CRC32()
        crc.update(full.toString().toByteArray())
        if (lastSig[pkg] == crc.value) return
        lastSig[pkg] = crc.value

        entryNo++
        val saved = ArrayList<String>()
        for ((lbl, bmp) in shots) saved.add(saveImage(lbl, bmp))

        // снимок вёрстки: при изменении структуры/картинок (полосы, значки) и не реже раза в 5 секунд
        val structNow = struct.value
        val due = lastStruct[pkg] != structNow || now - (lastShotAt[pkg] ?: 0L) >= SHOT_EVERY_MS
        if (due && views.isNotEmpty()) {
            lastStruct[pkg] = structNow
            lastShotAt[pkg] = now
            for ((kind, v) in views) {
                try { saved.add(saveImage("view_$kind", renderView(v))) } catch (_: Throwable) {}
            }
        }

        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        entries.append("===== #").append(entryNo).append("  ").append(t).append("  +")
            .append((SystemClock.elapsedRealtime() - startReal) / 1000).append("с  ").append(pkg).append(" =====\n")
        entries.append(full)
        if (saved.isNotEmpty()) entries.append("картинки: ").append(saved.joinToString(", ")).append('\n')
        entries.append('\n')
        entryCount = entryNo
    }

    private fun label(s: String): String =
        s.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').takeLast(32).ifEmpty { "img" }

    private fun describeBundle(
        ctx: Context, b: Bundle?, depth: Int, out: StringBuilder, shots: MutableList<Pair<String, Bitmap>>
    ) {
        if (b == null) return
        val pad = "  ".repeat(depth + 1)
        for (k in b.keySet().sorted()) {
            val v: Any? = try { b.get(k) } catch (t: Throwable) { "<ошибка чтения: " + t.javaClass.simpleName + ">" }
            when (v) {
                null -> out.append(pad).append(k).append(" = null\n")
                is Bitmap -> {
                    out.append(pad).append(k).append(" = Bitmap ").append(v.width).append('x').append(v.height).append('\n')
                    shots.add(label(k) to v)
                }
                is Icon -> {
                    out.append(pad).append(k).append(" = ").append(v.toString()).append('\n')
                    iconBitmap(ctx, v)?.let { shots.add(label(k) to it) }
                }
                is Bundle -> {
                    out.append(pad).append(k).append(" = Bundle:\n")
                    if (depth < 3) describeBundle(ctx, v, depth + 1, out, shots)
                }
                is Array<*> -> {
                    out.append(pad).append(k).append(" = [").append(v.size).append("]\n")
                    v.forEachIndexed { i, e -> describeItem(ctx, pad + "  ", i, e, depth, out, shots) }
                }
                is IntArray -> out.append(pad).append(k).append(" = ").append(v.contentToString()).append('\n')
                is LongArray -> out.append(pad).append(k).append(" = ").append(v.contentToString()).append('\n')
                is CharSequence -> out.append(pad).append(k).append(" = \"").append(v).append("\"\n")
                else -> out.append(pad).append(k).append(" = ").append(v.toString())
                    .append(" (").append(v.javaClass.simpleName).append(")\n")
            }
        }
    }

    private fun describeItem(
        ctx: Context, pad: String, i: Int, e: Any?, depth: Int, out: StringBuilder,
        shots: MutableList<Pair<String, Bitmap>>
    ) {
        out.append(pad).append('[').append(i).append("] ")
        when (e) {
            null -> out.append("null\n")
            is Notification -> {
                out.append("Notification:\n")
                if (depth < 3) describeBundle(ctx, e.extras, depth + 2, out, shots)
                e.getLargeIcon()?.let { ic -> iconBitmap(ctx, ic)?.let { shots.add("page_largeIcon" to it) } }
            }
            is Bundle -> {
                out.append("Bundle:\n")
                if (depth < 3) describeBundle(ctx, e, depth + 2, out, shots)
            }
            is Bitmap -> {
                out.append("Bitmap ").append(e.width).append('x').append(e.height).append('\n')
                shots.add("item_bitmap" to e)
            }
            else -> out.append(e.toString()).append('\n')
        }
    }

    private fun describeViews(
        ctx: Context, pkg: String, kind: String, rv: RemoteViews?, out: StringBuilder, struct: CRC32,
        views: MutableList<Pair<String, View>>
    ) {
        if (rv == null) {
            out.append(kind).append(": нет\n")
            return
        }
        try {
            val res: Resources? = try { ctx.packageManager.getResourcesForApplication(pkg) } catch (_: Throwable) { null }
            val layoutName: String = try { res?.getResourceName(rv.layoutId) ?: rv.layoutId.toString() } catch (_: Throwable) { rv.layoutId.toString() }
            val v = rv.apply(ctx, FrameLayout(ctx))
            val dm = ctx.resources.displayMetrics
            val w = dm.widthPixels - (24 * dm.density).toInt()
            v.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            v.layout(0, 0, v.measuredWidth, v.measuredHeight)
            out.append(kind).append(": layout=").append(layoutName).append(" size=")
                .append(v.measuredWidth).append('x').append(v.measuredHeight).append('\n')
            walk(v, 0, res, Sink(out, struct))
            views.add(kind to v)
        } catch (t: Throwable) {
            out.append(kind).append(": ОШИБКА ").append(t.javaClass.simpleName).append(": ").append(t.message).append('\n')
        }
    }

    private fun walk(v: View, depth: Int, res: Resources?, s: Sink) {
        val pad = "  ".repeat(depth + 1)
        val idName: String? = try {
            if (v.id != View.NO_ID && res != null) res.getResourceEntryName(v.id) else null
        } catch (_: Throwable) { null }

        val line = StringBuilder()
        line.append(pad).append(v.javaClass.simpleName)
        if (idName != null) line.append(" #").append(idName)
        line.append(" vis=").append(
            when (v.visibility) {
                View.VISIBLE -> "V"
                View.INVISIBLE -> "I"
                else -> "G"
            }
        )
        if (v.alpha != 1f) line.append(" alpha=").append(v.alpha)
        if (v.isSelected) line.append(" selected")
        val structPart = StringBuilder(line.toString())

        if (v is TextView) line.append(" text=\"").append(v.text).append('"')
        if (v is ImageView) {
            val d = v.drawable
            val part = " drawable=" + (d?.javaClass?.simpleName ?: "null") + " " +
                (d?.intrinsicWidth ?: 0) + "x" + (d?.intrinsicHeight ?: 0) +
                " img=" + (if (d != null) java.lang.Long.toHexString(drawableCrc(d)) else "-")
            line.append(part)
            structPart.append(part)
        }
        if (v is ProgressBar) line.append(" progress=").append(v.progress).append('/').append(v.max)
        v.contentDescription?.let { line.append(" desc=\"").append(it).append('"') }
        line.append('\n')

        s.text.append(line)
        s.struct.update(structPart.toString().toByteArray())

        if (v is ViewGroup) {
            for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1, res, s)
        }
    }

    // ---------- картинки ----------

    private fun drawableBitmap(d: Drawable, maxSide: Int, bg: Int = 0): Bitmap {
        var w = if (d.intrinsicWidth > 0) d.intrinsicWidth else 64
        var h = if (d.intrinsicHeight > 0) d.intrinsicHeight else 64
        val k = min(1f, maxSide.toFloat() / max(w, h))
        w = max(1, (w * k).toInt())
        h = max(1, (h * k).toInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        if (bg != 0) c.drawColor(bg)
        d.setBounds(0, 0, w, h)
        d.draw(c)
        return bmp
    }

    private fun drawableCrc(d: Drawable): Long = try {
        pixelsCrc(drawableBitmap(d, 96))
    } catch (_: Throwable) { 0L }

    private fun iconBitmap(ctx: Context, icon: Icon): Bitmap? = try {
        icon.loadDrawable(ctx)?.let { drawableBitmap(it, 256, GRAY.toInt()) }
    } catch (_: Throwable) { null }

    private fun renderView(v: View): Bitmap {
        val w = max(1, v.measuredWidth)
        val h = max(1, min(v.measuredHeight, 1800))
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(GRAY.toInt())
        v.draw(c)
        return bmp
    }

    private fun pixelsCrc(src: Bitmap): Long {
        val b = if (Build.VERSION.SDK_INT >= 26 && src.config == Bitmap.Config.HARDWARE)
            src.copy(Bitmap.Config.ARGB_8888, false) else src
        val buf = ByteBuffer.allocate(b.byteCount)
        b.copyPixelsToBuffer(buf)
        val crc = CRC32()
        crc.update(buf.array(), 0, buf.position())
        return crc.value
    }

    /** Сохраняет PNG (без повторов по содержимому). Возвращает имя файла. */
    private fun saveImage(lbl: String, src: Bitmap): String {
        var bmp = src
        if (Build.VERSION.SDK_INT >= 26 && bmp.config == Bitmap.Config.HARDWARE) bmp = bmp.copy(Bitmap.Config.ARGB_8888, false)
        val side = max(bmp.width, bmp.height)
        if (side > 600) {
            val k = 600f / side
            bmp = Bitmap.createScaledBitmap(bmp, max(1, (bmp.width * k).toInt()), max(1, (bmp.height * k).toInt()), true)
        }
        val crc = pixelsCrc(bmp)
        imageByCrc[crc]?.let { return it }
        if (images.size >= MAX_IMAGES || imageBytes >= MAX_IMAGE_BYTES) return "(лимит картинок)"
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val name = String.format(Locale.US, "%04d_%s.png", entryNo, lbl)
        val bytes = bos.toByteArray()
        images[name] = bytes
        imageBytes += bytes.size
        imageByCrc[crc] = name
        imageCount = images.size
        return name
    }
}
