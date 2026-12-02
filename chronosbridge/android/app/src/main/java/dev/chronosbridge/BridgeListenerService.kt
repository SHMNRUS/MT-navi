package dev.chronosbridge

import android.app.Notification
import android.content.ComponentName
import android.os.Handler
import android.os.HandlerThread
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import dev.chronosbridge.ble.ChronosBle
import dev.chronosbridge.maps.NavRecorder
import dev.chronosbridge.maps.NavSources
import dev.chronosbridge.maps.dump
import dev.chronosbridge.maps.dumpFull
import dev.chronosbridge.maps.isNavNotification
import dev.chronosbridge.maps.parseNavigation
import dev.chronosbridge.protocol.ChronosPackets
import dev.chronosbridge.protocol.NavInfo
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "Bridge"

class BridgeListenerService : NotificationListenerService() {

    companion object {
        private const val MIN_SEND_GAP_MS = 250L
        /** Activity создаёт ChronosBle (после выдачи разрешений) и кладёт сюда. */
        @Volatile var ble: ChronosBle? = null
        @Volatile var mirrorEnabled = true
        @Volatile var debugDump = true   // выключить, когда парсеры настроены

        // диагностика, показывается на главном экране
        @Volatile var listenerConnected = false
        @Volatile var instance: BridgeListenerService? = null
        @Volatile var lastEvent = "ещё ничего не приходило"
        @Volatile var latency = "задержка: данных пока нет"
        @Volatile var lastNavDump = "Уведомлений от навигатора ещё не было. Включите навигацию в 2ГИС или Яндексе и откройте это окно снова."
    }

    // Разбор шторки (две раскладки RemoteViews и картинки) идёт не в потоке системы, а в своём потоке и только по
    // самому свежему уведомлению: очередь из устаревших кадров не копится, поэтому задержка не нарастает.
    private val navThread = HandlerThread("chronos-nav").also { it.start() }
    private val navHandler = Handler(navThread.looper)
    private val pendingNav = AtomicReference<StatusBarNotification?>(null)
    private val navRunnable = Runnable {
        val sbn = pendingNav.getAndSet(null) ?: return@Runnable
        try {
            handleNav(sbn)
        } catch (t: Throwable) {
            lastEvent = "ошибка: ${t.javaClass.simpleName}"
            Log.e(TAG, "nav error", t)
        }
    }

    private fun scheduleNav(sbn: StatusBarNotification, delayMs: Long = 0L) {
        pendingNav.set(sbn)
        navHandler.removeCallbacks(navRunnable)
        navHandler.postDelayed(navRunnable, delayMs)
    }

    private var lastNav: NavInfo? = null
    private var lastSentAt = 0L
    private var lastIconCrc = -1L       // какая картинка манёвра сейчас на плате (-1 - никакой)
    private var lastLaneSig = 0         // какой набор полос на плате
    private var lastLaneMask = -1       // какие полосы подсвечены
    private var lanesShown = false
    private var lastLaneAt = 0L

    /** Забыть, что отправлено на плату (связь пропала или навигация закончилась): следующий кадр уйдёт целиком. */
    private fun resetSent() {
        lastNav = null
        lastIconCrc = -1L
        lastLaneSig = 0
        lastLaneMask = -1
        lanesShown = false
    }
    private val lastTextByKey = HashMap<String, String>() // чтобы не слать одно и то же при обновлении уведомления

    override fun onDestroy() {
        navHandler.removeCallbacksAndMessages(null)
        navThread.quitSafely()
        super.onDestroy()
    }

    override fun onListenerConnected() {
        listenerConnected = true
        instance = this
        BridgeConn.startAuto(applicationContext) // автоподключение работает и без открытого приложения
        Log.i(TAG, "listener connected")
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        instance = null
        Log.w(TAG, "listener disconnected, requesting rebind")
        try {
            requestRebind(ComponentName(this, BridgeListenerService::class.java))
        } catch (t: Throwable) {
            Log.e(TAG, "rebind failed", t)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            if (sbn.packageName == packageName) return
            if (isNavNotification(sbn.packageName, sbn.notification)) {
                lastEvent = "навигатор: ${sbn.packageName}"
                scheduleNav(sbn)
            } else if (mirrorEnabled) {
                handleMirror(sbn)
            } else {
                lastEvent = "дублирование выключено: ${sbn.packageName}"
            }
        } catch (t: Throwable) {
            lastEvent = "ошибка: ${t.javaClass.simpleName}"
            Log.e(TAG, "notification error", t) // OEM-прошивки любят кидать неожиданные исключения
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        lastTextByKey.remove(sbn.key)
        if (isNavNotification(sbn.packageName, sbn.notification)) {
            // выполняем в потоке навигации, чтобы не гоняться с разбором кадра
            navHandler.removeCallbacks(navRunnable)
            pendingNav.set(null)
            navHandler.post {
                ble?.let {
                    it.send(ChronosPackets.navigationStop())
                    if (lanesShown) it.send(ChronosPackets.lanesHide())
                }
                resetSent()
            }
        }
    }

    /** Снять то, что навигатор уже показывает в шторке (для начала записи). */
    fun captureActiveNow() {
        try {
            activeNotifications?.forEach {
                if (it.packageName in NavSources.all) NavRecorder.capture(this, it, force = true)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "active capture failed", t)
        }
    }

    private fun handleNav(sbn: StatusBarNotification) {
        val n = sbn.notification
        lastNavDump = n.dumpFull(sbn.packageName)
        NavRecorder.capture(this, sbn)
        if (debugDump) Log.d("NavDump", n.dump(sbn.packageName))

        val tStart = System.currentTimeMillis()
        val lagSystem = tStart - sbn.postTime // сколько система везла уведомление до нас
        val frame = parseNavigation(this, sbn.packageName, n) ?: return
        val tParsed = System.currentTimeMillis()
        if (frame.debug.isNotEmpty()) lastNavDump += frame.debug
        val info = frame.info
        val now = System.currentTimeMillis()

        val c = ble
        if (c == null || !c.isReady) { resetSent(); return }

        val iconCrc = if (frame.icon != null) frame.iconCrc else -1L
        val lanesChanged = frame.laneSig != lastLaneSig || frame.laneMask != lastLaneMask
        val lanePulse = frame.lanes.isNotEmpty() && now - lastLaneAt > 3000 // плата прячет полосы, если долго тихо
        if (info == lastNav && iconCrc == lastIconCrc && !lanesChanged && !lanePulse) return // не спамим одинаковым
        val wait = MIN_SEND_GAP_MS - (now - lastSentAt)
        if (wait > 0) { // слишком рано: не выбрасываем кадр, а отправим его чуть позже (иначе последнее обновление терялось)
            scheduleNav(sbn, wait)
            return
        }
        lastNav = info
        lastSentAt = now

        // стрелка манёвра - раньше текстового пакета, чтобы плата взяла уже новую; шлём только при смене
        val icon = frame.icon
        if (icon != null && iconCrc != lastIconCrc) {
            ChronosPackets.navigationIcon(icon, frame.iconCrc).forEach { c.send(it) }
        }
        lastIconCrc = iconCrc
        c.send(ChronosPackets.navigationText(info, hasIcon = icon != null, iconCrc = if (icon != null) frame.iconCrc else 0L))

        // полосы движения
        if (frame.lanes.isNotEmpty()) {
            if (frame.laneSig != lastLaneSig) {
                frame.lanes.forEachIndexed { i, g -> c.send(ChronosPackets.laneGlyph(i, frame.lanes.size, g)) }
            }
            c.send(ChronosPackets.laneState(frame.lanes.size, frame.laneMask))
            lanesShown = true
            lastLaneAt = now
        } else if (lanesShown) {
            c.send(ChronosPackets.lanesHide())
            lanesShown = false
        }
        lastLaneSig = frame.laneSig
        lastLaneMask = frame.laneMask
        val tEnd = System.currentTimeMillis()
        latency = "Задержка (последний кадр навигации): система доставила через $lagSystem мс после публикации, " +
            "разбор ${tParsed - tStart} мс, постановка в очередь ${tEnd - tParsed} мс, в очереди BLE ${c.pendingWrites()} записей"
    }

    private fun handleMirror(sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        val n = sbn.notification
        if (!AppFilter.passes(this, pkg)) { lastEvent = "пропуск (фильтр приложений): $pkg"; return }
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) { lastEvent = "пропуск (сводка группы): $pkg"; return }
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) { lastEvent = "пропуск (постоянное): $pkg"; return }

        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (n.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: n.extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isEmpty() && text.isEmpty()) { lastEvent = "пропуск (пустое): $pkg"; return }

        val signature = "$title|$text"
        if (lastTextByKey[sbn.key] == signature) { lastEvent = "пропуск (повтор): $pkg"; return }
        if (lastTextByKey.size > 200) lastTextByKey.clear()
        lastTextByKey[sbn.key] = signature

        val client = ble
        if (client == null || !client.isReady) {
            lastEvent = "НЕ отправлено, нет связи с платой: $pkg"
            return
        }

        val app = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }
        client.sendUrgent(ChronosPackets.notification(pkg, app, title, text))
        lastEvent = "отправлено: $pkg"
        latency = "Задержка (последнее уведомление): система доставила через ${System.currentTimeMillis() - sbn.postTime} мс после публикации, в очереди BLE ${client.pendingWrites()} записей. ${client.stats()}"
    }
}
