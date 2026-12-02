package dev.chronosbridge

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.chronosbridge.ble.ChronosBle

/**
 * Единое BLE-подключение для экрана и службы уведомлений + автоподключение.
 * Пока автоподключение включено и процесс жив (а служба уведомлений держит его живым),
 * каждые 20 секунд проверяем связь и при необходимости ищем плату заново.
 */
object BridgeConn {
    private const val RETRY_MS = 20_000L
    private val main = Handler(Looper.getMainLooper())
    private var client: ChronosBle? = null
    private var looping = false
    private var lastAttempt = 0L

    /** Для экрана: сюда приходят изменения состояния связи (из главного потока). */
    @Volatile var uiListener: ((Boolean) -> Unit)? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)

    fun autoConnect(ctx: Context) = prefs(ctx).getBoolean("auto", false)
    fun namePrefix(ctx: Context) = prefs(ctx).getString("name", "Chronos") ?: "Chronos"
    fun saveName(ctx: Context, v: String) = prefs(ctx).edit().putString("name", v).apply()

    fun setAutoConnect(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("auto", on).apply()
        if (on) startAuto(ctx) else main.removeCallbacks(loop)
    }

    fun hasPermissions(ctx: Context): Boolean {
        val need = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return need.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    fun client(ctx: Context): ChronosBle {
        client?.let { return it }
        val c = ChronosBle(ctx.applicationContext) { ok -> main.post { uiListener?.invoke(ok) } }
        client = c
        BridgeListenerService.ble = c
        return c
    }

    fun isReady() = client?.isReady == true

    /** Одна попытка: поиск платы по имени и подключение. false, если не хватает разрешений или Bluetooth выключен. */
    fun connect(ctx: Context, force: Boolean = false): Boolean {
        if (!hasPermissions(ctx)) return false
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) return false
        val c = client(ctx)
        if (c.isReady) return true
        val now = System.currentTimeMillis()
        if (!force && now - lastAttempt < 16_000) return true // предыдущий поиск ещё идёт
        lastAttempt = now
        c.scanAndConnect(adapter, namePrefix(ctx))
        return true
    }

    private lateinit var appCtx: Context

    private val loop = object : Runnable {
        override fun run() {
            if (!autoConnect(appCtx)) { looping = false; return }
            if (!isReady()) connect(appCtx)
            main.postDelayed(this, RETRY_MS)
        }
    }

    /** Запускает цикл автоподключения (если включено). Безопасно вызывать много раз. */
    fun startAuto(ctx: Context) {
        appCtx = ctx.applicationContext
        if (!autoConnect(appCtx) || looping) return
        looping = true
        main.post(loop)
    }
}
