package dev.mtnaviogon

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as Sys
import android.widget.*

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var ip: EditText
    private lateinit var status: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val p = getSharedPreferences("m", MODE_PRIVATE)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        ip = EditText(this).apply { hint = "IP платы (показан на её экране)"; setText(p.getString("ip", "")); setSingleLine() }
        root.addView(ip)
        root.addView(Button(this).apply {
            text = "Старт: транслировать экран"
            setOnClickListener {
                Link.host = ip.text.toString().trim(); p.edit().putString("ip", Link.host).apply()
                val mpm = getSystemService(MediaProjectionManager::class.java)
                startActivityForResult(mpm.createScreenCaptureIntent(), 1)
            }
        })
        root.addView(Button(this).apply {
            text = "Стоп"
            setOnClickListener { stopService(Intent(this@MainActivity, ScreenShareService::class.java)) }
        })
        root.addView(Button(this).apply {
            text = "Только уведомления: включить доступ"
            setOnClickListener {
                Link.host = ip.text.toString().trim(); p.edit().putString("ip", Link.host).apply()
                startActivity(Intent(Sys.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        })
        root.addView(TextView(this).apply { text = "Область (доли экрана 0..1): x, y, ширина, высота" })
        val row = LinearLayout(this)
        val fields = listOf(Settings.cropX, Settings.cropY, Settings.cropW, Settings.cropH).map { v ->
            EditText(this).apply { setText(v.toString()); setSingleLine(); layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        }
        fields.forEach { row.addView(it) }
        root.addView(row)
        root.addView(Button(this).apply {
            text = "Применить область"
            setOnClickListener {
                val v = fields.map { it.text.toString().toFloatOrNull() ?: 0f }
                Settings.cropX = v[0].coerceIn(0f, 0.95f); Settings.cropY = v[1].coerceIn(0f, 0.95f)
                Settings.cropW = v[2].coerceIn(0.05f, 1f); Settings.cropH = v[3].coerceIn(0.05f, 1f)
            }
        })
        status = TextView(this); root.addView(status)
        setContentView(ScrollView(this).apply { addView(root) })
        ui.post(object : Runnable { override fun run() { status.text = Link.stats; ui.postDelayed(this, 1000) } })
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (req == 1 && res == RESULT_OK && data != null) {
            startForegroundService(Intent(this, ScreenShareService::class.java).putExtra("code", res).putExtra("data", data))
        }
    }
}
