package cu.nodo.dm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object Manager {
    const val CHANNEL = "nodo_dl"
    const val NOTIF_ID = 1001

    private lateinit var ctx: Context
    private val jobs = ConcurrentHashMap<String, Job>()
    private val pool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    var onChange: (() -> Unit)? = null
    private var lastTick = 0L
    private var lastBytes = 0L
    private var lastPersist = 0L

    fun init(c: Context) {
        ctx = c.applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Descargas", NotificationManager.IMPORTANCE_LOW)
            )
        }
        load()
    }

    fun all(): List<Job> = jobs.values.sortedByDescending { it.createdAt }
    fun get(id: String): Job? = jobs[id]
    fun activeCount(): Int = all().count { it.active }
    fun totalSpeed(): Double = all().filter { it.active }.sumOf { it.speed }

    private fun dir(): File = File(ctx.filesDir, "downloads").apply { mkdirs() }
    fun partOf(j: Job) = File(dir(), j.id + ".part")
    fun segOf(j: Job, i: Int) = File(dir(), j.id + ".part.$i")
    fun finalOf(j: Job) = File(dir(), j.id + ".bin")

    fun bytesOf(j: Job): Long {
        var n = partOf(j).let { if (it.exists()) it.length() else 0L }
        for (i in 0 until j.threads) {
            val f = segOf(j, i); if (f.exists()) n += f.length()
        }
        return n
    }

    fun add(rawUrl: String, rawName: String): String? {
        val url = Util.extract(rawUrl)
        if (url.isEmpty()) return "No reconozco un enlace de toDus ahí."
        if (all().any { it.url == url && it.state != State.ERROR && it.state != State.CANCELLED })
            return "Ese enlace ya está en la lista."
        val j = Job(url, Util.sanitize(rawName))
        j.threads = Prefs.threads
        j.node = Prefs.ip
        jobs[j.id] = j
        start(j)
        DownloadService.start(ctx)
        notifyNow()
        fire()
        return null
    }

    fun resume(id: String) {
        val j = jobs[id] ?: return
        if (j.active) return
        j.cancel.set(false); j.pause.set(false)
        j.error = ""; j.state = State.PROBE
        start(j); DownloadService.start(ctx); fire()
    }

    fun pause(id: String) { jobs[id]?.pause?.set(true) }
    fun cancel(id: String) { jobs[id]?.cancel?.set(true) }

    fun delete(id: String) {
        val j = jobs[id] ?: return
        j.cancel.set(true)
        partOf(j).delete(); finalOf(j).delete()
        for (i in 0 until 16) segOf(j, i).delete()
        jobs.remove(id); persist(); fire()
        if (activeCount() == 0) DownloadService.stop(ctx)
    }

    private fun start(j: Job) {
        pool.submit {
            try { worker(j) }
            catch (e: Exception) {
                j.state = State.ERROR
                j.error = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(160)
            } finally {
                j.speed = 0.0
                persist(); fire(); notifyNow()
                if (activeCount() == 0) DownloadService.stop(ctx)
            }
        }
    }

    private fun worker(j: Job) {
        val ip = Prefs.ip; val ins = Prefs.insecure
        j.node = ip
        val p = Net.probe(j.url, ip, ins)
        if (p.code >= 400) { j.state = State.ERROR; j.error = "HTTP ${p.code} (enlace caducado o nodo mal)"; return }
        j.total = p.total; j.ctype = p.ctype; j.etag = p.etag; j.ranges = p.ranges
        j.ext = Util.extFor(p.ctype)
        if (j.name.isBlank() || j.name == "archivo") {
            val cd = Regex("filename\\*?=\"?([^\";]+)", RegexOption.IGNORE_CASE).find(p.disposition)?.groupValues?.get(1)
            j.name = Util.sanitize(cd ?: ("todus_" + j.url.substringAfterLast('/').takeLast(9) + j.ext))
        }
        if (!j.name.contains('.') && j.ext.isNotEmpty()) j.name += j.ext

        val fin = finalOf(j)
        if (j.total > 0 && fin.exists() && fin.length() == j.total) { finish(j, fin); return }

        j.state = State.DOWNLOAD
        val multi = j.ranges && j.total > 4L * 1024 * 1024 && j.threads > 1
        if (multi) {
            val n = j.threads; val seg = j.total / n
            val threads = ArrayList<Thread>()
            for (i in 0 until n) {
                val s = i * seg
                val e = if (i == n - 1) j.total - 1 else s + seg - 1
                val t = Thread {
                    val f = segOf(j, i)
                    for (att in 1..4) {
                        if (j.cancel.get() || j.pause.get()) return@Thread
                        val have = if (f.exists()) f.length() else 0L
                        if (have >= e - s + 1) return@Thread
                        try {
                            Net.range(j.url, s + have, e, f, ip, ins, 0, j)
                            if (f.length() == e - s + 1) return@Thread
                        } catch (_: Exception) { Thread.sleep(1500) }
                    }
                }
                t.start(); threads.add(t)
            }
            val tick = Thread {
                while (threads.any { it.isAlive }) {
                    tickProgress(j); Thread.sleep(500)
                }
            }
            tick.start()
            threads.forEach { it.join() }
            tick.join()
            if (j.cancel.get()) { j.state = State.CANCELLED; return }
            if (j.pause.get()) { j.state = State.PAUSED; return }
            for (i in 0 until n) {
                val s = i * seg; val e = if (i == n - 1) j.total - 1 else s + seg - 1
                val f = segOf(j, i)
                if (!f.exists() || f.length() != e - s + 1) {
                    j.state = State.ERROR; j.error = "Segmentos incompletos. Reanuda para continuar."; return
                }
            }
            FileOutputStream(fin).use { out ->
                for (i in 0 until n) FileInputStream(segOf(j, i)).use { it.copyTo(out, 1 shl 20) }
            }
            for (i in 0 until n) segOf(j, i).delete()
        } else {
            val part = partOf(j)
            val have = if (part.exists()) part.length() else 0L
            if (j.ranges && have > 0 && j.total > have) {
                val t = Thread { tickLoop(j) }; t.start()
                Net.range(j.url, have, j.total - 1, part, ip, ins, Prefs.capKb * 1024L, j)
                t.join()
            } else {
                if (have > 0) part.delete()
                val t = Thread { tickLoop(j) }; t.start()
                Net.full(j.url, part, ip, ins, Prefs.capKb * 1024L, j) { }
                t.join()
            }
            if (j.cancel.get()) { j.state = State.CANCELLED; return }
            if (j.pause.get()) { j.state = State.PAUSED; return }
            part.renameTo(fin)
        }

        if (j.total > 0 && fin.length() != j.total) {
            j.state = State.ERROR; j.error = "Incompleto ${fin.length()}/${j.total}. Reanuda."; return
        }
        if (Prefs.md5 && j.etag.matches(Regex("[0-9a-f]{32}"))) {
            val md = MessageDigest.getInstance("MD5")
            FileInputStream(fin).use { ins2 ->
                val b = ByteArray(1 shl 20)
                while (true) { val n = ins2.read(b); if (n == -1) break; md.update(b, 0, n) }
            }
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            if (hex != j.etag) { j.state = State.ERROR; j.error = "MD5 no coincide (corrupción)"; return }
        }
        finish(j, fin)
    }

    private fun tickLoop(j: Job) {
        while (j.active && !j.cancel.get() && !j.pause.get()) {
            tickProgress(j); Thread.sleep(500)
        }
    }

    private fun tickProgress(j: Job) {
        j.done = bytesOf(j)
        val now = System.currentTimeMillis()
        if (lastTick == 0L) { lastTick = now; lastBytes = j.done }
        val dt = (now - lastTick) / 1000.0
        if (dt >= 0.5) {
            j.speed = maxOf(0.0, (j.done - lastBytes) / dt)
            lastTick = now; lastBytes = j.done
        }
        if (now - lastPersist > 8000) { persist(); lastPersist = now }
        fire(); notifyNow()
    }

    private fun finish(j: Job, fin: File) {
        j.done = fin.length()
        val out = export(fin, j.name)
        j.savedPath = out.first; j.savedUri = out.second
        j.state = State.DONE
        fin.delete(); partOf(j).delete()
        for (i in 0 until 16) segOf(j, i).delete()
        persist()
    }

    private fun export(src: File, name: String): Pair<String, String> {
        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, Util.mime(name))
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("no se pudo crear en Descargas")
            cr.openOutputStream(uri)?.use { out -> FileInputStream(src).use { it.copyTo(out, 1 shl 20) } }
            cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0)
            cr.update(uri, cv, null, null)
            return Pair("Descargas/$name", uri.toString())
        }
        @Suppress("DEPRECATION")
        val d = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        d.mkdirs()
        var f = File(d, name); var i = 1
        while (f.exists()) {
            val b = name.substringBeforeLast('.', name); val e = name.substringAfterLast('.', "")
            f = File(d, if (e.isEmpty()) "${b}_$i" else "${b}_$i.$e"); i++
        }
        FileInputStream(src).use { ins -> FileOutputStream(f).use { ins.copyTo(it, 1 shl 20) } }
        val u = FileProvider.getUriForFile(ctx, ctx.packageName + ".fp", f)
        return Pair(f.absolutePath, u.toString())
    }

    fun fire() { main.post { onChange?.invoke() } }

    fun notification(): android.app.Notification {
        val act = all().filter { it.active }
        val done = all().count { it.state == State.DONE }
        val text = if (act.isEmpty()) "Sin descargas activas · $done listas"
        else act.joinToString(" · ") { "${it.name.take(22)} ${it.pct / 10}%" }
        val pi = android.app.PendingIntent.getActivity(
            ctx, 0, android.content.Intent(ctx, MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Nodo DM · nodo " + Prefs.ip)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(act.isNotEmpty())
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (act.isNotEmpty()) {
            val p = act.sumOf { it.pct } / act.size
            b.setProgress(100, p / 10, false)
        }
        return b.build()
    }

    fun notifyNow() {
        if (!Prefs.notif) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        try { nm.notify(NOTIF_ID, notification()) } catch (_: Exception) {}
    }

    fun persist() {
        val arr = JSONArray()
        all().take(200).forEach { j ->
            arr.put(JSONObject().apply {
                put("id", j.id); put("url", j.url); put("name", j.name)
                put("total", j.total); put("state", j.state.name); put("error", j.error)
                put("etag", j.etag); put("ctype", j.ctype); put("ext", j.ext)
                put("ranges", j.ranges); put("threads", j.threads); put("node", j.node)
                put("savedPath", j.savedPath); put("savedUri", j.savedUri); put("at", j.createdAt)
            })
        }
        ctx.getSharedPreferences("nodo", Context.MODE_PRIVATE).edit().putString("jobs", arr.toString()).apply()
    }

    private fun load() {
        val raw = ctx.getSharedPreferences("nodo", Context.MODE_PRIVATE).getString("jobs", "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val j = Job(o.getString("url"), o.getString("name"))
                val idField = Job::class.java.getDeclaredField("id"); idField.isAccessible = true
                idField.set(j, o.getString("id"))
                j.total = o.optLong("total"); j.error = o.optString("error")
                j.etag = o.optString("etag"); j.ctype = o.optString("ctype"); j.ext = o.optString("ext")
                j.ranges = o.optBoolean("ranges"); j.threads = o.optInt("threads", 4)
                j.node = o.optString("node"); j.savedPath = o.optString("savedPath")
                j.savedUri = o.optString("savedUri"); j.createdAt = o.optLong("at", System.currentTimeMillis())
                j.state = runCatching { State.valueOf(o.getString("state")) }.getOrDefault(State.PAUSED)
                if (j.state == State.PROBE || j.state == State.DOWNLOAD) j.state = State.PAUSED
                j.done = bytesOf(j)
                jobs[j.id] = j
            }
        } catch (_: Exception) {}
    }
}
