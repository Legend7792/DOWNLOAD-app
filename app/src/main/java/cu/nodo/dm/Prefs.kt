package cu.nodo.dm

import android.content.Context

object Prefs {
    private const val FILE = "nodo"
    lateinit var app: Context
    fun init(c: Context) { app = c.applicationContext }
    private fun sp() = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var ip: String
        get() = sp().getString("ip", "152.207.206.86") ?: "152.207.206.86"
        set(v) { sp().edit().putString("ip", v.trim()).apply() }

    var threads: Int
        get() = sp().getInt("threads", 4).coerceIn(1, 16)
        set(v) { sp().edit().putInt("threads", v.coerceIn(1, 16)).apply() }

    var maxActive: Int
        get() = sp().getInt("maxActive", 2).coerceIn(1, 6)
        set(v) { sp().edit().putInt("maxActive", v.coerceIn(1, 6)).apply() }

    var capKb: Int
        get() = sp().getInt("cap", 0)
        set(v) { sp().edit().putInt("cap", v.coerceAtLeast(0)).apply() }

    var retries: Int
        get() = sp().getInt("retries", 3).coerceIn(0, 10)
        set(v) { sp().edit().putInt("retries", v.coerceIn(0, 10)).apply() }

    var md5: Boolean
        get() = sp().getBoolean("md5", true)
        set(v) { sp().edit().putBoolean("md5", v).apply() }

    var notif: Boolean
        get() = sp().getBoolean("notif", true)
        set(v) { sp().edit().putBoolean("notif", v).apply() }

    var insecure: Boolean
        get() = sp().getBoolean("insecure", false)
        set(v) { sp().edit().putBoolean("insecure", v).apply() }

    var theme: Int
        get() = sp().getInt("theme", 0)
        set(v) { sp().edit().putInt("theme", v).apply() }

    var folderUri: String
        get() = sp().getString("folder", "") ?: ""
        set(v) { sp().edit().putString("folder", v).apply() }

    private fun today() = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

    fun usedToday(): Long = if (sp().getString("day", "") == today()) sp().getLong("used", 0) else 0

    @Synchronized fun addUsed(n: Long) {
        if (n <= 0) return
        val total = usedToday() + n
        sp().edit().putString("day", today()).putLong("used", total).apply()
    }

    /** hash -> dirección del archivo guardado. */
    fun saved(): Map<String, String> = (sp().getStringSet("files", emptySet()) ?: emptySet())
        .associate { it.substringBefore('|') to it.substringAfter('|') }

    @Synchronized fun remember(hash: String, uri: String) {
        if (uri.isEmpty()) return
        val m = HashMap(saved()); m[hash] = uri
        sp().edit().putStringSet("files", m.map { "${it.key}|${it.value}" }.toSet()).apply()
    }

    var sort: Int
        get() = sp().getInt("sort", 0)
        set(v) { sp().edit().putInt("sort", v).apply() }
}
