package dev.chronosbridge

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/** Выбор приложений, уведомления которых пересылаются на плату. Изменения сохраняются сразу. */
class AppFilterActivity : Activity() {

    private class Item(val pkg: String, val label: String, val icon: Drawable?)
    private class Holder(val icon: ImageView, val name: TextView, val check: CheckBox)

    private val all = ArrayList<Item>()
    private val shown = ArrayList<Item>()
    private var allowed: MutableSet<String> = HashSet()
    private var query = ""
    private lateinit var adapter: BaseAdapter
    private lateinit var empty: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        allowed = HashSet(AppFilter.allowed(this))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val enable = CheckBox(this).apply {
            text = "Показывать уведомления только от выбранных приложений"
            isChecked = AppFilter.enabled(this@AppFilterActivity)
            setOnCheckedChangeListener { _, v ->
                AppFilter.setEnabled(this@AppFilterActivity, v)
                if (v && allowed.isEmpty()) {
                    Toast.makeText(this@AppFilterActivity, "Отметьте приложения, иначе уведомления приходить не будут", Toast.LENGTH_LONG).show()
                }
            }
        }
        val hintText = TextView(this).apply {
            text = "Выключено - пересылаются уведомления от всех приложений."
            textSize = 12f
        }

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun small(title: String, action: () -> Unit) = Button(this).apply {
            text = title
            setOnClickListener { action() }
        }
        buttons.addView(small("Выбрать все") {
            allowed.addAll(shown.map { it.pkg }); save()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        buttons.addView(small("Снять все") {
            allowed.removeAll(shown.map { it.pkg }.toSet()); save()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val search = EditText(this).apply {
            hint = "Поиск по названию"
            setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim().orEmpty()
                    refresh()
                }
            })
        }

        empty = TextView(this).apply { text = "Загрузка списка приложений…"; gravity = Gravity.CENTER }

        val list = ListView(this)
        adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(position: Int) = shown[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row: View
                val h: Holder
                if (convertView == null) {
                    val icon = ImageView(this@AppFilterActivity)
                    val name = TextView(this@AppFilterActivity).apply { textSize = 16f }
                    val check = CheckBox(this@AppFilterActivity).apply { isClickable = false; isFocusable = false }
                    row = LinearLayout(this@AppFilterActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                        addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))
                        addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
                        addView(check, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    }
                    h = Holder(icon, name, check)
                    row.tag = h
                } else {
                    row = convertView
                    h = row.tag as Holder
                }
                val item = shown[position]
                h.icon.setImageDrawable(item.icon)
                h.name.text = item.label
                h.check.isChecked = item.pkg in allowed
                return row
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            val pkg = shown[position].pkg
            if (!allowed.add(pkg)) allowed.remove(pkg)
            save()
        }

        root.addView(enable)
        root.addView(hintText)
        root.addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(empty, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)

        loadApps()
    }

    private fun save() {
        AppFilter.setAllowed(this, allowed)
        adapter.notifyDataSetChanged()
    }

    private fun loadApps() {
        Thread {
            val items = try {
                val pm = packageManager
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(intent, 0)
                    .filter { it.activityInfo.packageName != packageName }
                    .distinctBy { it.activityInfo.packageName }
                    .map { Item(it.activityInfo.packageName, it.loadLabel(pm).toString(), it.loadIcon(pm)) }
                    .sortedBy { it.label.lowercase() }
            } catch (t: Throwable) {
                emptyList()
            }
            runOnUiThread {
                all.clear()
                all.addAll(items)
                refresh()
            }
        }.start()
    }

    private fun refresh() {
        shown.clear()
        shown.addAll(all.filter {
            query.isEmpty() || it.label.contains(query, ignoreCase = true) || it.pkg.contains(query, ignoreCase = true)
        })
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        if (shown.isEmpty()) empty.text = if (all.isEmpty()) "Загрузка списка приложений…" else "Ничего не найдено"
        adapter.notifyDataSetChanged()
    }
}
