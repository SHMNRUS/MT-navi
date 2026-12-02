package dev.chronosbridge

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.chronosbridge.protocol.ChronosPackets
import dev.chronosbridge.map.OfflineRoads
import dev.chronosbridge.maps.NavRecorder
import dev.chronosbridge.protocol.NavInfo

/** Минимальный экран: доступ к уведомлениям, подключение по BLE, тестовые пакеты. UI собран кодом, без XML. */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var diag: TextView
    private lateinit var recBtn: Button
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            diag.text = diagText()
            recBtn.text = recLabel()
            ui.postDelayed(this, 1000)
        }
    }
    private lateinit var namePrefix: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun button(title: String, action: () -> Unit) = Button(this).apply {
            text = title
            setOnClickListener { action() }
        }

        status = TextView(this).apply { text = "Не подключено"; textSize = 18f }
        diag = TextView(this).apply { textSize = 14f }
        namePrefix = EditText(this).apply {
            setText(BridgeConn.namePrefix(this@MainActivity))
            hint = "Начало имени BLE-устройства"
            setSingleLine()
        }
        val mirror = CheckBox(this).apply {
            text = "Дублировать уведомления приложений"
            isChecked = BridgeListenerService.mirrorEnabled
            setOnCheckedChangeListener { _, v -> BridgeListenerService.mirrorEnabled = v }
        }

        val auto = CheckBox(this).apply {
            text = "Автоматически подключаться к плате"
            isChecked = BridgeConn.autoConnect(this@MainActivity)
            setOnCheckedChangeListener { _, v ->
                BridgeConn.saveName(this@MainActivity, namePrefix.text.toString().trim())
                BridgeConn.setAutoConnect(this@MainActivity, v)
                if (v && !BridgeConn.hasPermissions(this@MainActivity)) requestBlePermissions()
            }
        }
        BridgeConn.uiListener = { ok -> status.text = if (ok) "Подключено" else "Отключено" }

        root.addView(status)
        root.addView(diag)
        root.addView(button("1. Доступ к уведомлениям") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        root.addView(button("Перезапустить службу уведомлений") {
            try {
                NotificationListenerService.requestRebind(ComponentName(this, BridgeListenerService::class.java))
                toast("Запрос на перезапуск отправлен")
            } catch (t: Throwable) {
                toast("Не удалось: ${t.javaClass.simpleName}")
            }
        })
        root.addView(namePrefix, LinearLayout.LayoutParams(MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(button("2. Найти и подключиться") { connect() })
        root.addView(button("Тест: показать навигацию") {
            send(
                ChronosPackets.navigationText(
                    NavInfo(
                        title = "300 м",
                        duration = "1 ч 25 мин",
                        distance = "84 км",
                        eta = "23:56",
                        directions = "Поверните направо"
                    )
                )
            )
        })
        root.addView(button("Тест: полосы движения (4 шт.)") { testLanes() })
        root.addView(button("Тест связи: скорость записи на плату") { probeLink() })
        root.addView(button("Режим записи Bluetooth: переключить") {
            val c = BridgeConn.client(applicationContext)
            c.writeNoResponse = !c.writeNoResponse
            toast("Теперь запись " + (if (c.writeNoResponse) "без подтверждения (быстрее)" else "с подтверждением (надёжнее)"))
        })
        root.addView(button("Тест: остановить навигацию") { send(ChronosPackets.navigationStop()) })
        root.addView(button("Тест: уведомление") {
            send(ChronosPackets.notification("org.telegram.messenger", "Telegram", "Иван", "Привет! Это тест уведомления"))
        })
        root.addView(button("Тест: входящий звонок") {
            send(ChronosPackets.ringer("Иван Петров\n+7 900 123-45-67", true))
        })
        root.addView(button("Тест: отбой звонка") {
            send(ChronosPackets.ringer("", false))
        })
        root.addView(button("Отправить время на плату") { send(ChronosPackets.time()) })
        root.addView(button("Данные навигатора (скопировать для отладки)") { showNavDump() })
        recBtn = button("Запись данных навигатора: начать") { toggleRecording() }
        root.addView(recBtn)
        root.addView(button("Убрать ограничения батареи (быстрее уведомления)") {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                toast("Найдите Chronos Bridge в списке и выберите «Не ограничивать» / «Не оптимизировать»")
            } catch (_: Throwable) {
                toast("Откройте настройки телефона: Приложения > Chronos Bridge > Батарея > Без ограничений")
            }
        })
        root.addView(button("Приложения для уведомлений") {
            startActivity(Intent(this, AppFilterActivity::class.java))
        })
        root.addView(button("Разрешить звонки и контакты") {
            val m = missingCallPerms()
            if (m.isEmpty()) toast("Все разрешения уже выданы")
            else requestPermissions(m.toTypedArray(), 2)
        })
        val mapSwitch = CheckBox(this).apply {
            text = "Мини-карта на плате (GPS и интернет)"
            isChecked = getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("map_on", false)
            setOnCheckedChangeListener { _, v -> setMap(v) }
        }
        root.addView(mapSwitch)
        root.addView(button("Тест: карта на плату (без GPS)") { sendMapDemo() })
        root.addView(button("Офлайн-карта: выбрать файл .pmtiles") { pickOfflineMap() })
        root.addView(button("Карты регионов (скачать, удалить)") {
            startActivity(Intent(this, RegionsActivity::class.java))
        })
        root.addView(button("Офлайн-карта: убрать выбранный вручную файл") {
            OfflineRoads.clear(this)
            toast("Выбранный вручную файл убран")
        })
        root.addView(TextView(this).apply {
            text = "Данные карты © OpenStreetMap contributors (ODbL)"
            textSize = 12f
        })
        root.addView(auto)
        root.addView(mirror)

        setContentView(ScrollView(this).apply { addView(root) })
        if (BridgeConn.isReady()) status.text = "Подключено"
        BridgeConn.startAuto(this)
        OfflineRoads.restore(this)
        if (getSharedPreferences("bridge", MODE_PRIVATE).getBoolean("map_on", false) && mapPermsOk()) MapService.start(this)
    }

    private fun recLabel() =
        if (NavRecorder.active) "Остановить запись и сохранить (" + NavRecorder.entryCount + " зап., " + NavRecorder.imageCount + " карт.)"
        else "Запись данных навигатора: начать"

    private fun toggleRecording() {
        if (!NavRecorder.active) {
            if (!BridgeListenerService.listenerConnected) {
                toast("Сначала включите доступ к уведомлениям (и нажмите «Перезапустить службу уведомлений»)")
                return
            }
            NavRecorder.start()
            toast("Запись идёт. Включите навигацию, проедьте участок с камерами и полосами, затем вернитесь сюда")
        } else {
            val (uri, msg) = NavRecorder.stopAndSave(this)
            val b = AlertDialog.Builder(this)
                .setTitle("Запись остановлена")
                .setMessage(msg)
                .setNegativeButton("Закрыть", null)
            if (uri != null && Build.VERSION.SDK_INT >= 29) {
                b.setPositiveButton("Отправить") { _, _ ->
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, "Отправить файл"))
                }
            }
            b.show()
        }
        recBtn.text = recLabel()
    }

    private fun showNavDump() {
        val text = BridgeListenerService.lastNavDump
        val pad = (16 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle("Последнее уведомление навигатора")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Копировать") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("navigator", text))
                toast("Скопировано")
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    /** Рисует тестовую стрелку полосы 32x32: 0 прямо, 1 налево, 2 направо, 3 прямо и направо. */
    private fun laneBits(kind: Int): ByteArray {
        val px = Array(32) { BooleanArray(32) }
        fun rect(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0..y1) for (x in x0..x1) if (x in 0..31 && y in 0..31) px[y][x] = true
        }
        val up = kind == 0 || kind == 3
        val left = kind == 1
        val right = kind == 2 || kind == 3
        rect(14, if (up) 8 else 12, 17, 31)
        if (up) for (y in 2..9) { val w = y - 1; rect(16 - w, y, 15 + w, y) }
        if (left) {
            rect(4, 12, 17, 15)
            for (x in 2..9) { val h = x - 1; rect(x, 14 - h, x, 13 + h) }
        }
        if (right) {
            rect(14, 12, 27, 15)
            for (x in 22..29) { val h = 30 - x; rect(x, 14 - h, x, 13 + h) }
        }
        val out = ByteArray(128)
        for (y in 0 until 32) for (x in 0 until 32) if (px[y][x]) {
            out[y * 4 + x / 8] = (out[y * 4 + x / 8].toInt() or (0x80 shr (x % 8))).toByte()
        }
        return out
    }

    /** Проверка полос без Яндекса: включает навигацию, шлёт 4 полосы (подсвечены 2-я и 3-я) и 18 секунд «пульс». */
    private fun testLanes() {
        send(ChronosPackets.navigationText(NavInfo(title = "300 м", duration = "10 мин", distance = "5 км", eta = "12:00", directions = "Поверните направо")))
        var t = 600L
        val kinds = intArrayOf(1, 0, 3, 2)
        for (i in kinds.indices) {
            ui.postDelayed({ send(ChronosPackets.laneGlyph(i, 4, laneBits(kinds[i]))) }, t)
            t += 300L
        }
        for (n in 0 until 7) {
            ui.postDelayed({ send(ChronosPackets.laneState(4, 0b0110)) }, t + n * 3000L)
        }
        toast("Полосы отправлены: смотрите на плату около 18 секунд")
    }

    private fun sendMapDemo() {
        if (!BridgeConn.isReady()) {
            toast("Сначала подключитесь к плате")
            return
        }
        val snap = dev.chronosbridge.map.MapRenderer.demoSnapshot()
        var step = 0
        val r = object : Runnable {
            override fun run() {
                if (!BridgeConn.isReady()) return
                val c = BridgeConn.client(this@MainActivity)
                // карта медленно вращается, как при повороте автомобиля
                for (p in dev.chronosbridge.map.MapRenderer.render(snap, snap.lat, snap.lon, step * 15f, 0.9f, step and 0xFF)) c.send(p)
                step++
                if (step < 12) ui.postDelayed(this, 1000)
            }
        }
        ui.post(r)
    }

    private fun mapPermsOk() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun setMap(on: Boolean) {
        getSharedPreferences("bridge", MODE_PRIVATE).edit().putBoolean("map_on", on).apply()
        if (!on) {
            MapService.stop(this)
            return
        }
        if (mapPermsOk()) {
            MapService.start(this)
        } else {
            val need = arrayListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(need.toTypedArray(), 3)
        }
    }

    override fun onDestroy() {
        BridgeConn.uiListener = null
        super.onDestroy()    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    private fun listenerEnabled(): Boolean {
        val s = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return s.contains(packageName)
    }

    private val callPerms = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS
    )

    private fun missingCallPerms() = callPerms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private fun callPermsText(): String {
        val m = missingCallPerms()
        if (m.isEmpty()) return "разрешены"
        val names = m.joinToString(", ") {
            when (it) {
                Manifest.permission.READ_PHONE_STATE -> "телефон"
                Manifest.permission.READ_CALL_LOG -> "журнал вызовов"
                else -> "контакты"
            }
        }
        return "НЕТ ($names)"
    }

    private fun diagText(): String =
        "Запись навигатора: " + (if (NavRecorder.active) "идёт, записей " + NavRecorder.entryCount else "выключена") +
            (if (NavRecorder.lastError.isNotEmpty()) " (ошибка: " + NavRecorder.lastError + ")" else "") + "\n" +
        "Карта: " + MapService.status + "\n" +
        "Офлайн-карта: " + OfflineRoads.info + "\n" +
        "Звонки и контакты: " + callPermsText() + "\n" +
        "Доступ к уведомлениям: " + (if (listenerEnabled()) "включён" else "ВЫКЛЮЧЕН") + "\n" +
        "Служба: " + (if (BridgeListenerService.listenerConnected) "работает" else "не запущена") + "\n" +
        "Плата: " + (if (BridgeConn.isReady()) "готова" else "нет связи") + "\n" +
        "Последнее событие: " + BridgeListenerService.lastEvent + "\n" +
        BridgeListenerService.latency + "\nBluetooth: " + BridgeConn.client(applicationContext).stats()

    /** Шлёт 10 коротких пакетов времени с подтверждением и показывает, сколько ушло: так видна задержка самой связи. */
    private fun probeLink() {
        if (!BridgeConn.isReady()) { toast("Нет связи с платой"); return }
        val c = BridgeConn.client(applicationContext)
        val oldMode = c.writeNoResponse
        c.writeNoResponse = false // с подтверждением время записи равно времени доставки
        val t0 = android.os.SystemClock.elapsedRealtime()
        repeat(10) { c.send(ChronosPackets.time()) }
        val check = object : Runnable {
            override fun run() {
                val dt = android.os.SystemClock.elapsedRealtime() - t0
                if (c.pendingWrites() == 0 || dt > 20_000) {
                    c.writeNoResponse = oldMode
                    toast("10 записей за $dt мс, в среднем ${dt / 10} мс на запись. Норма: до 50-100 мс.")
                } else {
                    ui.postDelayed(this, 50)
                }
            }
        }
        ui.postDelayed(check, 50)
    }

    private fun pickOfflineMap() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(i, 40)
        } catch (t: Throwable) {
            toast("Не удалось открыть выбор файла: ${t.javaClass.simpleName}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 40 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {}
        Thread {
            try {
                OfflineRoads.choose(this, uri)
                runOnUiThread { toast("Офлайн-карта подключена: " + OfflineRoads.info) }
            } catch (t: Throwable) {
                runOnUiThread { toast("Файл не подошёл: " + (t.message ?: t.javaClass.simpleName)) }
            }
        }.start()
    }

    private fun send(packet: ByteArray) {
        if (!BridgeConn.isReady()) {
            toast("Сначала подключитесь к устройству")
            return
        }
        BridgeConn.client(this).send(packet)
    }

    private var askedOptional = false

    private fun connect() {
        // Bluetooth обязателен; телефон/журнал/контакты нужны только для звонков, их отказ не мешает подключению
        if (!BridgeConn.hasPermissions(this)) {
            requestBlePermissions()
            return
        }
        if (!hasBlePermissions() && !askedOptional) {
            askedOptional = true
            requestBlePermissions()
        }
        BridgeConn.saveName(this, namePrefix.text.toString().trim())
        if (!BridgeConn.connect(this, force = true)) {
            status.text = "Включите Bluetooth"
            return
        }
        status.text = "Поиск устройства…"
    }

    private fun neededPermissions(): Array<String> =
        (if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)) +
            arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS)

    private fun hasBlePermissions() = neededPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestBlePermissions() = requestPermissions(neededPermissions(), 1)

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3) {
            if (mapPermsOk()) MapService.start(this) else toast("Без разрешения на геолокацию карта не работает")
            return
        }
        if (requestCode == 2) {
            if (missingCallPerms().isEmpty()) {
                toast("Разрешения выданы")
            } else {
                // система больше не показывает запрос - включаем вручную в настройках приложения
                toast("Включите «Телефон», «Журнал вызовов» и «Контакты» в настройках приложения")
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            }
            return
        }
        if (BridgeConn.hasPermissions(this)) toast("Разрешения выданы, нажмите «Найти и подключиться» ещё раз")
        else toast("Без разрешений Bluetooth подключение невозможно")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
