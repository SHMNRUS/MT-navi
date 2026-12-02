package dev.chronosbridge

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.chronosbridge.map.OfflineRoads
import dev.chronosbridge.map.Region
import dev.chronosbridge.map.RegionState
import dev.chronosbridge.map.RegionStore

/** Карты по регионам: список из вашего regions.json, скачивание, удаление. Скачанные файлы подключаются сами. */
class RegionsActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var urlField: EditText
    private lateinit var info: TextView
    private lateinit var list: LinearLayout
    private var regions: List<Region> = emptyList()
    private var message = ""
    private val selected = HashSet<String>()
    private lateinit var downloadSelected: Button
    private val tick = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 1500)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Карты регионов"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "Ссылка на список регионов (regions.json, https://)"
        })
        urlField = EditText(this).apply {
            setSingleLine()
            hint = "https://example.com/maps/regions.json"
            setText(RegionStore.catalogUrl(this@RegionsActivity))
        }
        root.addView(urlField, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "Обновить список"
            setOnClickListener { refresh() }
        })
        root.addView(CheckBox(this).apply {
            text = "Качать только по Wi-Fi"
            isChecked = RegionStore.wifiOnly(this@RegionsActivity)
            setOnCheckedChangeListener { _, v -> RegionStore.setWifiOnly(this@RegionsActivity, v) }
        })
        info = TextView(this).apply { setPadding(0, dp(8), 0, dp(8)) }
        root.addView(info)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        downloadSelected = Button(this).apply {
            setOnClickListener { confirmDownload() }
        }
        root.addView(downloadSelected)
        root.addView(Button(this).apply {
            text = "Скачать по своей ссылке на .pmtiles"
            setOnClickListener { customDialog() }
        })
        root.addView(TextView(this).apply {
            text = "Данные карты © OpenStreetMap contributors (ODbL)"
            textSize = 12f
            setPadding(0, dp(12), 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(root) })

        regions = RegionStore.cached(this)
        OfflineRoads.restore(this)
        if (regions.isEmpty()) refresh() // первый запуск: сразу тянем список
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
        RegionStore.setCatalogUrl(this, urlField.text.toString())
    }

    private fun refresh() {
        RegionStore.setCatalogUrl(this, urlField.text.toString())
        message = "Загружаю список…"
        render()
        Thread {
            val res = try { RegionStore.fetchCatalog(applicationContext) } catch (t: Throwable) { t }
            runOnUiThread {
                if (res is Throwable) {
                    message = "Список не загружен: " + (res.message ?: res.javaClass.simpleName)
                } else {
                    @Suppress("UNCHECKED_CAST")
                    regions = res as List<Region>
                    message = "Регионов в списке: ${regions.size}"
                }
                render()
            }
        }.start()
    }

    private fun customDialog() {
        val f = EditText(this).apply { setSingleLine(); hint = "https://…/name.pmtiles" }
        AlertDialog.Builder(this)
            .setTitle("Ссылка на файл .pmtiles")
            .setView(f)
            .setPositiveButton("Скачать") { _, _ ->
                val url = f.text.toString().trim()
                if (!url.startsWith("https://")) {
                    Toast.makeText(this, "Ссылка должна начинаться с https://", Toast.LENGTH_LONG).show()
                } else {
                    val name = url.substringAfterLast('/').substringBefore('?').removeSuffix(".pmtiles")
                    val r = Region(RegionStore.safeId(name), name.ifEmpty { "Свой регион" }, url, 0, "")
                    startDownload(r)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun confirmDownload() {
        val chosen = regions.filter { it.id in selected }
        if (chosen.isEmpty()) return
        val mb = chosen.sumOf { it.sizeMb }
        val wifi = if (RegionStore.wifiOnly(this)) "по Wi-Fi" else "по любой сети (может расходовать трафик)"
        AlertDialog.Builder(this)
            .setTitle("Скачать выбранные карты?")
            .setMessage(chosen.joinToString("\n") { "• " + it.name + (if (it.sizeMb > 0) " (${it.sizeMb} МБ)" else "") } +
                (if (mb > 0) "\n\nИтого около $mb МБ, загрузка $wifi." else "\n\nЗагрузка $wifi."))
            .setPositiveButton("Скачать") { _, _ ->
                val errors = ArrayList<String>()
                for (r in chosen) RegionStore.start(this, r)?.let { errors.add(r.name + ": " + it) }
                selected.clear()
                if (errors.isNotEmpty()) Toast.makeText(this, errors.joinToString("\n"), Toast.LENGTH_LONG).show()
                render()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun startDownload(r: Region) {
        val err = RegionStore.start(this, r)
        if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show()
        render()
    }

    private fun render() {
        val known = regions.map { it.id }.toSet()
        // регионы не из списка: уже скачанные, качающиеся и неудавшиеся
        val extra = LinkedHashSet<String>()
        OfflineRoads.regionFiles(this).forEach { extra.add(it.nameWithoutExtension) }
        RegionStore.pendingIds(this).forEach { extra.add(it) }
        extra.removeAll(known)
        val rows = ArrayList<Region>(regions)
        for (id in extra) rows.add(Region(id, id, "", 0, ""))

        list.removeAllViews()
        if (rows.isEmpty()) {
            list.addView(TextView(this).apply { text = "Список пуст. Укажите ссылку и нажмите «Обновить список»." })
        }
        for (r in rows) list.addView(row(r))
        info.text = (if (message.isEmpty()) "" else message + "\n") + "Карты в работе: " + OfflineRoads.info
        // выбранные, которые ещё можно качать
        selected.retainAll(rows.filter { r ->
            r.url.isNotEmpty() && RegionStore.state(this, r.id).kind.let { it == RegionState.NONE || it == RegionState.FAILED }
        }.map { it.id }.toSet())
        val mb = regions.filter { it.id in selected }.sumOf { it.sizeMb }
        downloadSelected.isEnabled = selected.isNotEmpty()
        downloadSelected.text = if (selected.isEmpty()) "Выберите регионы галочками"
            else "Скачать выбранные: ${selected.size}" + (if (mb > 0) " (~$mb МБ)" else "")
    }

    private fun row(r: Region): LinearLayout {
        val st = RegionStore.state(this, r.id)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val size = if (r.sizeMb > 0) " (${r.sizeMb} МБ)" else ""
        box.addView(TextView(this).apply {
            text = r.name + size
            textSize = 16f
        })
        val status = when (st.kind) {
            RegionState.INSTALLED -> "установлен, " + RegionStore.sizeText(st.total)
            RegionState.RUNNING -> {
                val pct = if (st.total > 0) " ${st.done * 100 / st.total}%" else ""
                "качается$pct" + (if (st.text.isEmpty()) "" else " - " + st.text)
            }
            RegionState.FINALIZING -> st.text
            RegionState.FAILED -> "ошибка: " + st.text
            else -> "не скачан"
        }
        box.addView(TextView(this).apply { text = status; textSize = 13f })
        if (st.kind == RegionState.RUNNING && st.total > 0) {
            box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = (st.done * 1000 / st.total).toInt()
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        when (st.kind) {
            RegionState.INSTALLED -> box.addView(Button(this).apply {
                text = "Удалить"
                setOnClickListener { confirmDelete(r) }
            })
            RegionState.RUNNING -> box.addView(Button(this).apply {
                text = "Отменить"
                setOnClickListener { RegionStore.cancel(this@RegionsActivity, r.id); render() }
            })
            RegionState.FINALIZING -> {}
            else -> if (r.url.isNotEmpty()) box.addView(CheckBox(this).apply {
                text = if (st.kind == RegionState.FAILED) "Выбрать для повторной загрузки" else "Выбрать для загрузки"
                isChecked = r.id in selected
                setOnCheckedChangeListener { _, v ->
                    if (v) selected.add(r.id) else selected.remove(r.id)
                    val mb = regions.filter { it.id in selected }.sumOf { it.sizeMb }
                    downloadSelected.isEnabled = selected.isNotEmpty()
                    downloadSelected.text = if (selected.isEmpty()) "Выберите регионы галочками"
                        else "Скачать выбранные: ${selected.size}" + (if (mb > 0) " (~$mb МБ)" else "")
                }
            })
        }
        return box
    }

    private fun confirmDelete(r: Region) {
        AlertDialog.Builder(this)
            .setMessage("Удалить карту «${r.name}»?")
            .setPositiveButton("Удалить") { _, _ ->
                Thread {
                    RegionStore.delete(applicationContext, r.id)
                    runOnUiThread { render() }
                }.start()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
