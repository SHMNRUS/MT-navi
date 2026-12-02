package dev.chronosbridge.protocol

import java.io.ByteArrayOutputStream

/** Поля навигации, которые понимает ChronosESP32 (все — просто строки). */
data class NavInfo(
    val title: String = "",       // расстояние до ближайшего манёвра ("300 м")
    val duration: String = "",    // ПОЛНОЕ оставшееся время ("1 ч 25 мин"), не только минуты
    val distance: String = "",    // оставшееся расстояние до цели
    val eta: String = "",         // время прибытия ("23:56")
    val directions: String = "",  // текст манёвра / улица
    val speed: String = ""
)

object ChronosPackets {

    private const val MAX_FIELD_BYTES = 80

    /**
     * Навигационный текстовый пакет: 0xAB | len(BE) | 0xFE 0xEF 0x80 | hasIcon | isNav | crc[4] | строки\0
     * Раскладка взята из описания ChronosESP32 (CF_NAV_DATA, status 0x80).
     * Без иконки (hasIcon=0) — MVP; иконка 48x48 1bpp идёт отдельными пакетами 0xEE.
     */
    fun navigationText(nav: NavInfo, hasIcon: Boolean = false, iconCrc: Long = 0L): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0xFE); body.write(0xEF); body.write(0x80)
        body.write(if (hasIcon) 1 else 0)
        body.write(1) // isNavigation = true
        for (shift in intArrayOf(24, 16, 8, 0)) body.write(((iconCrc shr shift) and 0xFF).toInt())
        // порядок строго такой: title, duration, distance, eta, directions, speed
        for (s in listOf(nav.title, nav.duration, nav.distance, nav.eta, nav.directions, nav.speed)) {
            body.write(cstr(s)); body.write(0)
        }
        return frame(body.toByteArray())
    }

    /**
     * Иконка манёвра: 3 пакета 0xEE по 96 байт = 48x48, 1 бит (строки сверху вниз, старший бит - левый пиксель).
     * Раскладка по ChronosESP32::dataReceived(), case 0xEE: data[6]=номер куска, data[7..10]=CRC, data[11..106]=данные.
     * Шлём ДО текстового пакета навигации, в котором hasIcon=1 и тот же CRC.
     */
    fun navigationIcon(bits: ByteArray, crc: Long): List<ByteArray> {
        require(bits.size == 288) { "иконка должна быть 48x48x1 бит = 288 байт" }
        return (0 until 3).map { pos ->
            val body = ByteArrayOutputStream()
            body.write(0xFE); body.write(0xEE); body.write(0x80); body.write(pos)
            for (shift in intArrayOf(24, 16, 8, 0)) body.write(((crc shr shift) and 0xFF).toInt())
            body.write(bits, pos * 96, 96)
            frame(body.toByteArray())
        }
    }

    // ---- Полосы движения: свой opcode 0xD2 (прошивка принимает через watch.setDataCallback) ----

    /** Спрятать полосы. */
    fun lanesHide(): ByteArray = frame(byteArrayOf(0xFE.toByte(), 0xD2.toByte(), 0x00))

    /** Картинка полосы idx (из count): FE D2 01 idx count w h данные. Шлём только когда набор полос сменился. */
    fun laneGlyph(idx: Int, count: Int, bits: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0xFE); body.write(0xD2); body.write(0x01)
        body.write(idx); body.write(count); body.write(32); body.write(32)
        body.write(bits, 0, bits.size)
        return frame(body.toByteArray())
    }

    /** Сколько полос и какие подсвечены (бит i маски = полоса i): FE D2 02 count mask. Повторяется как «пульс». */
    fun laneState(count: Int, mask: Int): ByteArray =
        frame(byteArrayOf(0xFE.toByte(), 0xD2.toByte(), 0x02, count.toByte(), mask.toByte()))

    /** Навигация выключена (status 0x00) — устройство вернёт заглушку. */
    fun navigationStop(): ByteArray = frame(byteArrayOf(0xFE.toByte(), 0xEF.toByte(), 0x00))

    private const val MAX_TITLE_BYTES = 29      // splitTitle в прошивке делит по ':' только если ':' стоит раньше 30-го байта
    private const val MAX_NOTIFICATION_BYTES = 200

    /** Иконка (id приложения) из таблицы ChronosESP32::appName(). 0x01/0x02 зарезервированы под звонок. */
    fun iconFor(pkg: String): Int = when (pkg) {
        "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus",
        "org.thunderdog.challegram" -> 0x18
        "com.whatsapp" -> 0x0A
        "com.whatsapp.w4b" -> 0x20
        "com.viber.voip" -> 0x16
        "com.vkontakte.android" -> 0x17
        "com.google.android.gm" -> 0x0B
        "com.facebook.orca" -> 0x11
        "com.facebook.katana" -> 0x10
        "com.instagram.android" -> 0x12
        "com.twitter.android" -> 0x0F
        "com.skype.raider" -> 0x08
        "jp.naver.line.android" -> 0x0E
        "com.tencent.mm" -> 0x09
        "com.kakao.talk" -> 0x14
        "com.android.email", "com.samsung.android.email.provider" -> 0x04
        else -> 0x03 // "Message" (SMS и всё остальное)
    }

    /**
     * Уведомление: 0xAB | len | 0xFE 0x72 0x80 | icon | 0x02 | "Заголовок:Текст" (без \0).
     * Раскладка и обработка проверены по ChronosESP32::dataReceived(), case 0x72:
     * data[6]=icon, data[7]=state (2 = новое уведомление), data[8..] = строка; splitTitle
     * режет её по первому ':' (если он раньше 30-го байта), иначе заголовок = имя приложения.
     * Байт data[5] прошивка в этой ветке не читает.
     */
    fun notification(pkg: String, appLabel: String, title: String, text: String): ByteArray {
        val head = title.ifBlank { appLabel }
            .replace(':', '-').replace('\n', ' ').replace('\r', ' ').trim()
        val t = String(cutUtf8(head, MAX_TITLE_BYTES), Charsets.UTF_8)
        val msg = cutUtf8(t + ":" + text.replace('\r', ' ').trim(), MAX_NOTIFICATION_BYTES)

        val body = ByteArrayOutputStream()
        body.write(0xFE); body.write(0x72); body.write(0x80)
        body.write(iconFor(pkg))
        body.write(0x02)
        body.write(msg)
        return frame(body.toByteArray())
    }


    /**
     * Синхронизация времени: 0xAB | len | 0xFE 0x93 0x80 | 0x00 | год(BE,2) | месяц | день | час | мин | сек.
     * Раскладка по ChronosESP32::dataReceived(), case 0x93:
     * setTime(data[13], data[12], data[11], data[10], data[9], data[7]*256+data[8]).
     * Месяц передаём 1..12 (это предположение: тело setTime в загруженном файле не видно).
     */
    fun time(cal: java.util.Calendar = java.util.Calendar.getInstance()): ByteArray {
        val y = cal.get(java.util.Calendar.YEAR)
        val body = byteArrayOf(
            0xFE.toByte(), 0x93.toByte(), 0x80.toByte(), 0x00,
            (y shr 8).toByte(), y.toByte(),
            (cal.get(java.util.Calendar.MONTH) + 1).toByte(),
            cal.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
            cal.get(java.util.Calendar.HOUR_OF_DAY).toByte(),
            cal.get(java.util.Calendar.MINUTE).toByte(),
            cal.get(java.util.Calendar.SECOND).toByte()
        )
        return frame(body)
    }

    /** Входящий звонок (icon=0x01) или отмена (icon=0x02); в строке номер телефона или имя. */
    fun ringer(number: String, active: Boolean): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0xFE); body.write(0x72); body.write(0x80)
        body.write(if (active) 0x01 else 0x02)
        body.write(0x00)
        body.write(cutUtf8(number.trim(), 90))
        return frame(body.toByteArray())
    }

    private fun cutUtf8(s: String, max: Int): ByteArray {
        val bytes = s.replace('\u0000', ' ').toByteArray(Charsets.UTF_8)
        if (bytes.size <= max) return bytes
        var end = max
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return bytes.copyOfRange(0, end)
    }

    // 0xAB, длина тела (BE, без 3 байт заголовка), тело
    private fun frame(body: ByteArray): ByteArray {
        val out = ByteArray(body.size + 3)
        out[0] = 0xAB.toByte()
        out[1] = (body.size shr 8).toByte()
        out[2] = body.size.toByte()
        System.arraycopy(body, 0, out, 3, body.size)
        return out
    }

    private fun cstr(s: String): ByteArray {
        val bytes = s.replace('\u0000', ' ').trim().toByteArray(Charsets.UTF_8)
        if (bytes.size <= MAX_FIELD_BYTES) return bytes
        var end = MAX_FIELD_BYTES
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end-- // не рвём UTF-8 символ
        return bytes.copyOfRange(0, end)
    }
}
