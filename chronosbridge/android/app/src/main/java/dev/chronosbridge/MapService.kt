package dev.chronosbridge

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import dev.chronosbridge.map.MapRenderer
import dev.chronosbridge.map.OfflineRoads
import dev.chronosbridge.map.RoadCache
import dev.chronosbridge.map.RoadSnapshot

/**
 * Мини-карта: GPS + дороги OpenStreetMap -> векторные кадры на плату раз в ~секунду.
 * Работает как служба переднего плана (с уведомлением), иначе Android отключает GPS в фоне.
 */
class MapService : Service() {

    companion object {
        @Volatile var status = "выключена"
        private const val CHANNEL = "chronos_map"
        /** Как часто обновлять карту на плате, мс. Чаще, чем телефон выдаёт GPS-точки, кадры не пойдут. */
        private const val MAP_INTERVAL_MS = 300L

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, MapService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MapService::class.java))
        }
    }

    private lateinit var lm: LocationManager
    private var thread: HandlerThread? = null
    private val cache = RoadCache()
    private var lastBearing = 0f
    private var lastSend = 0L
    private var frameId = 0
    private var scaleSm = 1.0f
    private var lastGpsAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        OfflineRoads.restore(applicationContext)
        startUpdates()
        return START_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Мини-карта на плате", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Chronos Bridge")
            .setContentText("Карта отправляется на плату")
            .setSmallIcon(android.R.drawable.ic_menu_mapmode)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(1, n)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startUpdates() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            status = "нет разрешения на геолокацию"
            stopSelf()
            return
        }
        if (thread != null) return
        lm = getSystemService(LocationManager::class.java)
        val t = HandlerThread("chronos-map").also { it.start() }
        thread = t
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, MAP_INTERVAL_MS, 0f, listener, t.looper)
            status = "ожидание GPS (нужен открытый горизонт)…"
            // запасной источник по сети/Wi-Fi, пока GPS не поймал спутники (например, в помещении)
            try {
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, listener, t.looper)
                }
            } catch (_: Throwable) {}
        } catch (e: Throwable) {
            status = "GPS недоступен: ${e.javaClass.simpleName}"
            Log.e("MapService", "location", e)
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            try {
                handle(loc)
            } catch (t: Throwable) {
                status = "ошибка: ${t.javaClass.simpleName}"
                Log.e("MapService", "frame", t)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, st: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) { status = "GPS выключен в телефоне" }
    }

    private fun handle(loc: Location) {
        val now = SystemClock.elapsedRealtime()
        if (loc.provider == LocationManager.GPS_PROVIDER) lastGpsAt = now
        else if (lastGpsAt != 0L && now - lastGpsAt < 5000) return // пока есть GPS, сетевые точки не берём
        if (now - lastSend < MAP_INTERVAL_MS) return
        if (loc.hasBearing() && loc.speed > 1.5f) lastBearing = loc.bearing // стоим - сохраняем прежнее направление

        cache.ensure(loc.latitude, loc.longitude)
        val snap = cache.snapshot ?: RoadSnapshot(loc.latitude, loc.longitude, emptyList())

        // чем быстрее едем, тем крупнее охват (плавно)
        val target = (1.1f - loc.speed * 0.02f).coerceIn(0.45f, 1.1f)
        scaleSm += 0.25f * (target - scaleSm)

        val client = BridgeConn.client(applicationContext)
        if (!client.isReady) { status = "нет связи с платой"; return }

        val packets = MapRenderer.render(snap, loc.latitude, loc.longitude, lastBearing, scaleSm, frameId++ and 0xFF)
        client.sendMapFrame(packets)
        lastSend = now

        val err = cache.lastError
        status = "${loc.provider}: кадр ${packets.size} пак., дорог ${snap.roads.size}" +
            (if (cache.snapshot == null) ", загрузка дорог…" else ", дороги: ${cache.source}") +
            (if (err.isNotEmpty()) ", ошибка: $err" else "")
    }

    override fun onDestroy() {
        try { lm.removeUpdates(listener) } catch (_: Throwable) {}
        thread?.quitSafely()
        thread = null
        val client = BridgeConn.client(applicationContext)
        if (client.isReady) {
            client.sendMapFrame(emptyList()) // выбросить ещё не отправленные кадры карты
            client.send(MapRenderer.hidePacket())
        }
        status = "выключена"
        super.onDestroy()
    }
}
