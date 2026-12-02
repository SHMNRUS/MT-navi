package dev.chronosbridge

import android.content.Context

/** Фильтр уведомлений по приложениям. Пока фильтр выключен, пересылаются уведомления от всех приложений. */
object AppFilter {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("filter_on", false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("filter_on", on).apply()

    fun allowed(ctx: Context): Set<String> = HashSet(prefs(ctx).getStringSet("filter_apps", emptySet()) ?: emptySet())
    fun setAllowed(ctx: Context, set: Set<String>) = prefs(ctx).edit().putStringSet("filter_apps", HashSet(set)).apply()

    fun passes(ctx: Context, pkg: String): Boolean = !enabled(ctx) || pkg in allowed(ctx)
}
