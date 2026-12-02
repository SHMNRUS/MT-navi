package dev.chronosbridge.maps

import android.app.Notification
import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import dev.chronosbridge.protocol.NavInfo

object NavSources {
    const val YANDEX_NAVI = "ru.yandex.yandexnavi"
    const val YANDEX_MAPS = "ru.yandex.yandexmaps"
    const val DGIS = "ru.dublgis.dgismobile"
    val all = setOf(YANDEX_NAVI, YANDEX_MAPS, DGIS)
}

private fun Bundle.textOf(key: String): String = getCharSequence(key)?.toString()?.trim().orEmpty()

/** Все текстовые поля уведомления одним списком (без повторов). */
fun Notification.allTexts(): List<String> {
    val e = extras ?: return emptyList()
    val out = mutableListOf<String>()
    for (k in listOf(
        Notification.EXTRA_TITLE,
        Notification.EXTRA_TEXT,
        Notification.EXTRA_SUB_TEXT,
        Notification.EXTRA_BIG_TEXT,
        Notification.EXTRA_SUMMARY_TEXT
    )) {
        val s = e.textOf(k)
        if (s.isNotEmpty()) out += s
    }
    e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { out += it.toString() }
    return out.distinct()
}

/** Дамп всех extras в лог — нужен, чтобы увидеть, что реально кладут 2ГИС/Яндекс. */
@Suppress("DEPRECATION")
fun Notification.dump(pkg: String): String = buildString {
    append("pkg=$pkg flags=$flags ongoing=${flags and Notification.FLAG_ONGOING_EVENT != 0}\n")
    val e = extras ?: return@buildString
    for (k in e.keySet()) append("  $k = ${e.get(k)}\n")
}

/**
 * ЭВРИСТИКА. Форматы уведомлений 2ГИС и Яндекса я не проверял — разбираем по шаблонам:
 * расстояния ("300 м", "4,5 км"), время ("1 ч 25 мин"), ETA ("23:56").
 * После просмотра дампа (Log tag "NavDump") пишите отдельные парсеры под каждое приложение.
 */
object HeuristicNavParser {
    private val dist = Regex("""(\d+(?:[.,]\d+)?)\s*(км|м|km|m)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val hours = Regex("""(\d+)\s*(?:ч|час\p{L}*|h|hr)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val mins = Regex("""(\d+)\s*(?:мин\p{L}*|min\p{L}*)""", RegexOption.IGNORE_CASE)
    private val eta = Regex("""(?<!\d)([01]?\d|2[0-3]):([0-5]\d)(?!\d)""")

    fun parse(texts: List<String>): NavInfo? {
        if (texts.isEmpty()) return null
        val joined = texts.joinToString(" | ")

        val ds = dist.findAll(joined).map { it.value.trim() }.toList()
        val h = hours.find(joined)?.groupValues?.get(1)
        val m = mins.find(joined)?.groupValues?.get(1)
        // всегда полное время: часы + минуты, а не только минуты
        val duration = listOfNotNull(h?.let { "$it ч" }, m?.let { "$it мин" }).joinToString(" ")
        val etaStr = eta.find(joined)?.value.orEmpty()

        if (ds.isEmpty() && duration.isEmpty() && etaStr.isEmpty()) return null

        val directions = texts.firstOrNull { line -> line.none { it.isDigit() } } ?: texts.first()
        return NavInfo(
            title = ds.firstOrNull().orEmpty(),               // до ближайшего манёвра
            distance = if (ds.size >= 2) ds.last() else "",   // до цели
            duration = duration,
            eta = etaStr,
            directions = directions
        )
    }
}

/** Всё, что телефон может отправить на плату за один кадр навигации. */
class NavFrame(
    val info: NavInfo,
    val icon: ByteArray? = null,                 // стрелка манёвра / значок камеры, 48x48, 1 бит (288 байт)
    val iconCrc: Long = 0L,                      // по нему плата понимает, что картинка сменилась
    val lanes: List<ByteArray> = emptyList(),    // полосы движения, 32x32, 1 бит (по 128 байт)
    val laneMask: Int = 0,                       // бит i = полоса i подсвечена (по ней нужно ехать)
    val debug: String = ""                       // что нашёл разбор (для окна «Данные навигатора»)
) {
    val laneSig: Int by lazy { lanes.fold(lanes.size) { h, b -> 31 * h + b.contentHashCode() } }
}

/**
 * Яндекс Навигатор (формат проверен по дампам версии 31.1.4, Android 15).
 *
 * Что лежит в уведомлении:
 *  - extras android.title - расстояние до ближайшего события: манёвра, камеры, пункта назначения
 *    ("700 м", "4 км"); на «плоской» вёрстке с полосами бывает "250 м · Кавказский бульвар";
 *  - extras android.text - что там: "Направо", "Налево", название улицы, "Камера контроля скорости",
 *    "Почти на месте" (может быть null - тогда едем прямо без названия);
 *  - кастомная вёрстка (RemoteViews, bigContentView): #remainingDistanceView - остаток пути до цели,
 *    #timeOfArrivalView - время прибытия, #remainingTimeView - остаток времени ("15 мин");
 *  - картинки: #primaryIconTinted - стрелка манёвра, #primaryIcon - значок камеры (contentView),
 *    #lane1..#lane8 - полосы движения (bigContentView, подсвеченные ярче тусклых).
 */
@Suppress("DEPRECATION")
object YandexNavParser {
    private const val SEP = " · "
    private const val MAX_LANES = 8

    private fun clean(s: String?): String =
        s.orEmpty().replace('\u00a0', ' ').replace('\u202f', ' ').trim()

    /** Видимые TextView (id -> текст) и ImageView (id -> картинка) раскрытой вёрстки. */
    private class Scan {
        val texts = HashMap<String, String>()
        val images = HashMap<String, Drawable>()
        val seen = ArrayList<String>() // все элементы с именем: "имя:класс:виден" (для отладки)
    }

    fun parse(ctx: Context, pkg: String, n: Notification): NavFrame? {
        val e = n.extras ?: return null
        val rawTitle = clean(e.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        val rawText = clean(e.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        if (rawTitle.isEmpty() && rawText.isEmpty()) return null

        val parts = rawTitle.split(SEP, limit = 2)
        val street = if (parts.size > 1) parts[1].trim() else ""
        val first = parts[0].trim()
        // бывает служебный заголовок вместо расстояния ("Навигатор запущен") - это текст, а не дистанция
        val isDistance = first.firstOrNull()?.isDigit() == true

        val res: Resources? = try { ctx.packageManager.getResourcesForApplication(pkg) } catch (_: Throwable) { null }
        val small = res?.let { scan(ctx, it, n.contentView) }   // свёрнутая: стрелка и расстояние
        val big = res?.let { scan(ctx, it, n.bigContentView) }  // развёрнутая: полосы, остаток пути, время
        val v: Map<String, String> = (big?.texts?.takeIf { it.isNotEmpty() } ?: small?.texts).orEmpty()

        val info = NavInfo(
            title = if (isDistance) first else "",           // расстояние до манёвра / камеры
            duration = v["remainingTimeView"].orEmpty(),     // остаток времени
            distance = v["remainingDistanceView"].orEmpty(), // остаток пути
            eta = v["timeOfArrivalView"].orEmpty(),          // время прибытия
            // "Направо" / улица / "Камера контроля скорости"
            directions = rawText.ifEmpty { street }.ifEmpty { if (isDistance) "" else first }
        )

        // Стрелка манёвра (primaryIconTinted) или значок камеры (primaryIcon). В развёрнутой вёрстке с полосами
        // стрелки нет, поэтому берём её из свёрнутой.
        val tinted = small?.images?.get("primaryIconTinted") ?: big?.images?.get("primaryIconTinted")
        val isCamera = tinted == null // нет стрелки манёвра - в шапке значок камеры
        val iconDrawable = tinted ?: small?.images?.get("primaryIcon") ?: big?.images?.get("primaryIcon")
        val icon = iconDrawable?.let { d ->
            NavGlyphs.cover(d, NavGlyphs.ICON_PX, isCamera)?.let { NavGlyphs.glyph(it, NavGlyphs.ICON_PX, NavGlyphs.ICON_FIT_PX, true) }
        }

        // Полосы: lane1..lane8, видимые подряд с первой.
        val covers = ArrayList<NavGlyphs.Cover>()
        for (i in 1..MAX_LANES) {
            val d = big?.images?.get("lane$i") ?: break
            covers.add(NavGlyphs.cover(d, NavGlyphs.LANE_PX) ?: break)
        }
        val lanes = covers.mapNotNull { NavGlyphs.glyph(it, NavGlyphs.LANE_PX, NavGlyphs.LANE_PX, false, 0.35f) }
        var mask = 0
        if (lanes.size == covers.size && lanes.isNotEmpty()) {
            val top = covers.maxOf { it.strength }
            // подсвеченные полосы ярче тусклых
            // у Яндекса подсвеченная полоса почти белая (яркость около 0,9), тусклая около 0,35; если ярких нет - все серые
            covers.forEachIndexed { i, c -> if (top < 0.05f || (top >= 0.55f && c.strength >= top * 0.85f)) mask = mask or (1 shl i) }
        }

        val dbg = buildString {
            append("--- разбор Яндекса ---\n")
            append("contentView=").append(n.contentView != null).append(" bigContentView=").append(n.bigContentView != null).append('\n')
            append("свёрнутая: ").append(small?.seen?.joinToString(", ") ?: "не раскрылась").append('\n')
            append("развёрнутая: ").append(big?.seen?.joinToString(", ") ?: "не раскрылась").append('\n')
            append("полос найдено: ").append(covers.size).append(", в кадре: ").append(lanes.size)
            append(", маска=").append(mask).append(", яркость=")
            append(covers.joinToString(",") { "%.2f".format(it.strength) }).append('\n')
        }
        return NavFrame(
            info = info,
            icon = icon,
            iconCrc = icon?.let { NavGlyphs.crc(it) } ?: 0L,
            lanes = if (lanes.size == covers.size) lanes else emptyList(),
            laneMask = mask,
            debug = dbg
        )
    }

    private fun scan(ctx: Context, res: Resources, rv: RemoteViews?): Scan? {
        if (rv == null) return null
        return try {
            Scan().also { collect(rv.apply(ctx, FrameLayout(ctx)), res, it, true) }
        } catch (_: Throwable) {
            null // вёрстка не раскрылась - основные поля берём из extras
        }
    }

    private fun collect(v: View, res: Resources, s: Scan, parentVisible: Boolean) {
        val vis = parentVisible && v.visibility == View.VISIBLE
        if (v.id != View.NO_ID) {
            val seenName: String? = try { res.getResourceEntryName(v.id) } catch (_: Throwable) { null }
            if (seenName != null) s.seen.add(seenName + ":" + v.javaClass.simpleName + ":" + (if (vis) "виден" else "СКРЫТ"))
        }
        if (vis && v.id != View.NO_ID) {
            val name: String? = try { res.getResourceEntryName(v.id) } catch (_: Throwable) { null }
            if (name != null) {
                if (v is TextView) {
                    val t = clean(v.text?.toString())
                    if (t.isNotEmpty()) s.texts[name] = t
                } else if (v is ImageView) {
                    v.drawable?.let { s.images[name] = it }
                }
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), res, s, vis)
    }
}

/** Это уведомление - навигационная шторка? (Яндекс Карты шлют ещё и рекламу, её за навигацию не считаем.) */
fun isNavNotification(pkg: String, n: Notification): Boolean = when (pkg) {
    NavSources.YANDEX_NAVI, NavSources.DGIS -> true
    NavSources.YANDEX_MAPS -> n.category == Notification.CATEGORY_NAVIGATION
    else -> false
}

fun parseNavigation(ctx: Context, pkg: String, n: Notification): NavFrame? = when (pkg) {
    NavSources.YANDEX_NAVI, NavSources.YANDEX_MAPS -> YandexNavParser.parse(ctx, pkg, n)
    else -> parserFor(pkg)(n.allTexts())?.let { NavFrame(it) }
}

/** Точка расширения: под каждое приложение можно подставить свой парсер. */
fun parserFor(pkg: String): (List<String>) -> NavInfo? = when (pkg) {
    NavSources.YANDEX_NAVI, NavSources.YANDEX_MAPS, NavSources.DGIS -> HeuristicNavParser::parse
    else -> { _ -> null }
}

/** Расширенный дамп для отладки: всё, что есть в уведомлении навигатора (поля, действия, наличие картинок и кастомной вёрстки). */
@Suppress("DEPRECATION")
fun Notification.dumpFull(pkg: String): String = buildString {
    append(dump(pkg))
    append("category=").append(category).append(" channel=").append(channelId).append('\n')
    append("ticker=").append(tickerText).append('\n')
    append("largeIcon=").append(getLargeIcon() != null).append(" smallIcon=").append(getSmallIcon() != null).append('\n')
    append("contentView=").append(contentView != null).append(" bigContentView=").append(bigContentView != null).append('\n')
    actions?.forEach { append("action: ").append(it.title).append('\n') }
}
