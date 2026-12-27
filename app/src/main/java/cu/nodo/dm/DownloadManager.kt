package cu.nodo.dm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Freno global de velocidad (token bucket). 0 = sin límite. */
object Rate {
    private var tokens = 0.0
    private var last = System.nanoTime()
    @Synchronized fun take(n: Int) {
        val cap = Prefs.capKb * 1024L
        if (cap <= 0) return
        val now = System.nanoTime()
        tokens = minOf(cap * 0.25, tokens + (now - last) / 1e9 * cap)
        last = now
        if (tokens < n) {
            val wait = (n - tokens) / cap
            tokens = 0.0
            try { Thread.sleep((wait * 1000).toLong().coerceIn(1, 400)) } catch (_: InterruptedException) {}
        } else tokens -= n
    }
}

object Manager {
    const val CHANNEL = "nodo_dl"
    const val SUMMARY_ID = 1001

    private lateinit var ctx: Context
    private val jobs = ConcurrentHashMap<String, Job>()
    private val pool = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    var onChange: (() -> Unit)? = null
    private val lastTick = ConcurrentHashMap<String, Pair<Long, Long>>()

    fun init(c: Context) {
        if (::ctx.isInitialized) return
        ctx = c.applicationContext
        if (Build.VERSION.SDK_INT >= 26) {
            c.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Descargas", NotificationManager.IMPORTANCE_LOW))
        }
        load(); revive()
        runCatching {
            c.applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) { main.post { revive() } }
                })
        }
    }

    /** Vuelve a la cola lo que falló por la red. Lo pausado por ti no se toca. */
    fun revive() {
        jobs.values.forEach { j ->
            if (j.state == State.ERROR && !j.busy && Util.transient(j.error)) {
                j.state = State.QUEUED; j.attempts = 0; j.offlineSince = 0
            }
            if (j.state == State.QUEUED) j.notBefore = 0
        }
        if (queuedCount() > 0) runCatching { DownloadService.start(ctx) }
        pump(); fire()
    }

    fun all(): List<Job> = jobs.values.sortedByDescending { it.createdAt }
    fun get(id: String) = jobs[id]
    fun activeCount() = all().count { it.active }
    fun queuedCount() = all().count { it.state == State.QUEUED }
    fun totalSpeed() = all().filter { it.active }.sumOf { it.speed }
    fun totalDone() = all().sumOf { it.done }

    private fun dir() = File(ctx.filesDir, "downloads").apply { mkdirs() }
    fun partOf(j: Job) = File(dir(), j.id + ".part")
    fun segOf(j: Job, i: Int) = File(dir(), j.id + ".part.$i")
    fun finalOf(j: Job) = File(dir(), j.id + ".bin")

    fun bytesOf(j: Job): Long {
        var n = partOf(j).let { if (it.exists()) it.length() else 0L }
        for (i in 0 until j.threads) segOf(j, i).let { if (it.exists()) n += it.length() }
        return n
    }

    // ---- alta y cola -------------------------------------------------------
    fun add(rawUrl: String, rawName: String, flush: Boolean = true, at: Long = System.currentTimeMillis()): String? {
        val url = Util.extract(rawUrl)
        if (url.isEmpty()) return "No reconozco un enlace de toDus ahí."
        jobs.values.filter { it.url == url && it.state == State.DONE && !exists(it.savedUri) }
            .forEach { jobs.remove(it.id) }
        if (jobs.values.any { it.url == url && it.state != State.ERROR && it.state != State.CANCELLED })
            return "Ese enlace ya está en la lista."
        val j = Job(url, Util.sanitize(rawName))
        j.threads = Prefs.threads; j.node = Prefs.ip
        jobs[j.id] = j
        j.createdAt = at
        if (flush) { DownloadService.start(ctx); persist(); pump(); fire() }
        return null
    }

    /** Importa un .txt (o texto pegado): una línea por enlace. Devuelve cuántos añadió. */
    fun addMany(text: String): Int {
        var n = 0
        text.split('\n', '\r').forEach { line ->
            if (Util.extract(line).isNotEmpty() && add(line, "") == null) n++
        }
        return n
    }

    private val shNames = HashMap<String, String>()

    /** Recibe el contenido de .txt y/o .sh: empareja cada enlace con su nombre real. */
    fun importText(text: String): String {
        shNames.putAll(Util.parseSh(text))
        var added = 0
        var named = 0
        var skipped = 0
        val known = Prefs.saved()
        val base = System.currentTimeMillis()
        val links = text.split('\n', '\r').filter { Util.extract(it).isNotEmpty() }
        Util.chapterOrder(links) { val h = Util.hashOf(Util.extract(it)); shNames[h] ?: h }.forEach { line ->
            val url = Util.extract(line)
            if (url.isNotEmpty() && jobs.values.none { it.url == url } && exists(known[Util.hashOf(url)])) skipped++
            else if (url.isNotEmpty() && add(line, shNames[Util.hashOf(url)] ?: "", false, base + added) == null) added++
        }
        all().forEach { j ->
            val n = shNames[Util.hashOf(j.url)]
            if (n != null) {
                if (j.state != State.DONE) j.name = Util.sanitize(n)
                else renameSaved(j, Util.sanitize(n))
                if (j.name.startsWith(Util.sanitize(n))) named++
            }
        }
        if (added > 0 || named > 0) Prefs.sort = 2
        if (added == 0 && named > 0) orderByName()
        if (added > 0) { DownloadService.start(ctx); pump() }
        persist(); fire()
        if (skipped > 0) return "$added añadidos · $skipped omitidos (ya descargados)"
        return if (added == 0 && named == 0) "No encontré enlaces ni nombres que coincidan"
        else "$added añadidos · $named con nombre del .sh"
    }

    /** Renombra un archivo que ya estaba guardado. Si falla, conserva el nombre anterior. */
    private fun renameSaved(j: Job, wanted: String) {
        val name = if (wanted.contains('.') || !j.name.contains('.')) wanted
                   else wanted + "." + j.name.substringAfterLast('.')
        if (name == j.name || j.savedUri.isEmpty()) return
        try {
            val uri = Uri.parse(j.savedUri)
            val cr = ctx.contentResolver
            if (uri.scheme == "file") {
                val old = File(uri.path ?: return)
                val new = File(old.parentFile, name)
                if (new.exists() || !old.renameTo(new)) return
                j.savedUri = Uri.fromFile(new).toString(); j.savedPath = new.absolutePath
            } else if (DocumentsContract.isDocumentUri(ctx, uri)) {
                val new = DocumentsContract.renameDocument(cr, uri, name) ?: return
                j.savedUri = new.toString(); j.savedPath = name
            } else {
                val cv = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
                if (cr.update(uri, cv, null, null) < 1) return
                j.savedPath = j.savedPath.substringBeforeLast('/', "Descargas") + "/$name"
            }
            j.name = name
            Prefs.remember(Util.hashOf(j.url), j.savedUri)
        } catch (_: Exception) { }
    }

    private fun pump() {
        val slots = Prefs.maxActive - activeCount()
        if (slots <= 0) return
        all().filter { it.state == State.QUEUED && !it.busy && it.notBefore <= System.currentTimeMillis() }.sortedBy { it.createdAt }.take(slots).forEach { launch(it) }
    }

    private fun launch(j: Job) {
        j.cancel.set(false); j.pause.set(false)
        j.state = State.PROBE; j.error = ""
        j.busy = true
        j.counted = bytesOf(j)
        pool.submit {
            try { worker(j) }
            catch (e: Exception) {
                j.state = State.ERROR
                j.error = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(160)
                maybeRetry(j)
            } finally {
                if (j.state != State.DONE) count(j)
                j.speed = 0.0
                j.busy = false
                if (j.again) { j.again = false; j.state = State.QUEUED; j.error = "" }
                if (!jobs.containsKey(j.id)) wipe(j)
                persist(); fire(); notifyJob(j)
                main.post { pump() }
                notifyQueueDone()
                if (activeCount() == 0 && queuedCount() == 0) DownloadService.stop(ctx)
            }
        }
    }

    private fun maybeRetry(j: Job) {
        if (j.cancel.get() || j.pause.get()) return
        val done = bytesOf(j)
        if (Util.transient(j.error)) {
            val time = System.currentTimeMillis()
            if (j.offlineSince == 0L || done > j.progressMark) { j.offlineSince = time; j.attempts = 0 }
            j.progressMark = done
            if (time - j.offlineSince > 1_800_000) {
                j.state = State.ERROR; j.error = "Sin conexión: seguirá al volver la red"; return
            }
            j.attempts++
            val pause = minOf(60_000L, 5000L * j.attempts)
            j.state = State.QUEUED; j.error = "Esperando conexión (intento ${j.attempts})"
            j.notBefore = time + pause - 200
            main.postDelayed({ pump() }, pause)
            return
        }
        if (done > j.progressMark) j.attempts = 0
        j.progressMark = done
        if (j.attempts >= Prefs.retries) return
        j.attempts++
        val wait = 3000L * j.attempts
        j.notBefore = System.currentTimeMillis() + wait - 200
        j.state = State.QUEUED
        j.error = "Reintento ${j.attempts}/${Prefs.retries} en ${wait / 1000}s"
        main.postDelayed({ if (j.state == State.QUEUED) pump() }, wait)
    }

    fun stopIfIdle() { if (activeCount() == 0 && queuedCount() == 0) DownloadService.stop(ctx) }

    /** Sustituye un enlace caducado conservando lo ya descargado. */
    fun changeUrl(id: String, raw: String): String {
        val j = jobs[id] ?: return "Esa descarga ya no está"
        val url = Util.extract(raw)
        if (url.isEmpty()) return "No reconozco un enlace de toDus"
        if (j.active || j.busy) return "Páusala primero"
        j.url = url; persist(); resume(id)
        return "Enlace cambiado"
    }

    fun exportText(): String = all().joinToString("\n") {
        it.url + "\nren '" + Util.hashOf(it.url) + "' '" + it.name.replace("'", "'\\''") + "'"
    }

    fun resume(id: String) { jobs[id]?.let { it.again = it.busy; it.state = State.QUEUED; it.error = ""; it.attempts = 0; it.notBefore = 0; it.offlineSince = 0; DownloadService.start(ctx); pump(); fire() } }
    fun pause(id: String) { jobs[id]?.let { it.again = false; it.pause.set(true); if (it.state == State.QUEUED) it.state = State.PAUSED; persist(); fire(); stopIfIdle() } }
    fun cancel(id: String) { jobs[id]?.let { it.cancel.set(true); if (it.state == State.QUEUED) it.state = State.CANCELLED; persist(); fire(); stopIfIdle() } }
    fun pauseAll() { all().forEach { if (it.active || it.state == State.QUEUED) { it.again = false; it.pause.set(true); it.state = State.PAUSED } }; persist(); fire(); stopIfIdle() }
    fun resumeAll() { all().forEach { if (it.state == State.PAUSED || it.state == State.ERROR) { it.again = it.busy; if (!it.busy) it.pause.set(false); it.notBefore = 0; it.state = State.QUEUED } }; if (queuedCount() > 0) DownloadService.start(ctx); pump(); fire() }
    fun clearDone() { all().filter { it.state == State.DONE }.forEach { Prefs.remember(Util.hashOf(it.url), it.savedUri); jobs.remove(it.id) }; persist(); fire() }

    fun delete(id: String) {
        val j = jobs[id] ?: return
        j.cancel.set(true)
        Prefs.remember(Util.hashOf(j.url), j.savedUri)
        wipe(j)
        jobs.remove(id); persist(); fire()
        ctx.getSystemService(NotificationManager::class.java).cancel(id.hashCode())
        if (activeCount() == 0 && queuedCount() == 0) DownloadService.stop(ctx)
    }

    /** Borrada mientras se guardaba: quita también el archivo recién creado. */
    private fun deleteSaved(saved: String) {
        try {
            val uri = Uri.parse(saved)
            if (uri.scheme == "file") File(uri.path ?: return).delete()
            else if (DocumentsContract.isDocumentUri(ctx, uri)) DocumentsContract.deleteDocument(ctx.contentResolver, uri)
            else ctx.contentResolver.delete(uri, null, null)
        } catch (_: Exception) { }
    }

    fun first(id: String) {
        val j = jobs[id] ?: return
        j.createdAt = (jobs.values.minOfOrNull { it.createdAt } ?: 0L) - 1
        persist(); fire()
    }

    private fun exists(saved: String?): Boolean {
        if (saved.isNullOrEmpty()) return false
        return try {
            val uri = Uri.parse(saved)
            if (uri.scheme == "file") File(uri.path ?: "").exists()
            else ctx.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Exception) { false }
    }

    /** La cola se descarga por nombre: capítulo 2 antes que el 10. */
    fun orderByName() {
        val pending = jobs.values.filter { it.state != State.DONE && !it.active }.sortedBy { it.createdAt }.let { l -> Util.chapterOrder(l) { it.name } }
        val base = System.currentTimeMillis() - pending.size
        pending.forEachIndexed { i, j -> j.createdAt = base + i }
        persist(); fire()
    }

    private fun wipe(j: Job) {
        partOf(j).delete(); finalOf(j).delete()
        for (i in 0 until 16) segOf(j, i).delete()
    }

    // ---- trabajo -----------------------------------------------------------
    private fun worker(j: Job) {
        val ip = Prefs.ip; val ins = Prefs.insecure
        j.node = ip
        val p = Net.probe(j.url, ip, ins)
        if (p.code >= 400) { j.state = State.ERROR; j.error = "HTTP ${p.code} (enlace caducado o nodo mal)"; maybeRetry(j); return }
        if (j.total > 0 && p.total != j.total && bytesOf(j) > 0) {
            j.state = State.ERROR; j.error = "Ese enlace es de otro archivo (tamaño distinto)"; return
        }
        j.total = p.total; j.ctype = p.ctype; j.etag = p.etag; j.ranges = p.ranges
        j.ext = Util.extFor(p.ctype)
        if (j.name.isBlank() || j.name == "archivo") {
            val cd = Regex("filename\\*?=\"?([^\";]+)", RegexOption.IGNORE_CASE)
                .find(p.disposition)?.groupValues?.get(1)
            j.name = Util.sanitize(cd ?: ("todus_" + j.url.substringAfterLast('/').takeLast(9) + j.ext))
        }
        if (!j.name.contains('.') && j.ext.isNotEmpty()) j.name += j.ext

        val fin = finalOf(j)
        if (j.total > 0 && fin.exists() && fin.length() == j.total) { if (md5ok(j, fin)) finish(j, fin) else badFile(j, fin); return }

        val need = if (j.total > 0) (j.total - bytesOf(j)).coerceAtLeast(0) + j.total else 0L
        if (need > dir().usableSpace) {
            j.state = State.ERROR; j.error = "Sin espacio: hacen falta ${Util.size(need)}"; return
        }

        j.state = State.DOWNLOAD
        j.counted = bytesOf(j)
        val brake: (Int) -> Unit = { Rate.take(it) }

        if (j.ranges && j.total > 4L * 1024 * 1024 && j.threads > 1) {
            val n = j.threads; val seg = j.total / n
            val hs = ArrayList<Thread>()
            for (i in 0 until n) {
                val s = i * seg; val e = if (i == n - 1) j.total - 1 else s + seg - 1
                hs.add(Thread {
                    val f = segOf(j, i)
                    for (a in 1..4) {
                        if (j.cancel.get() || j.pause.get()) return@Thread
                        val have = if (f.exists()) f.length() else 0L
                        if (have >= e - s + 1) return@Thread
                        try {
                            Net.range(j.url, s + have, e, f, ip, ins, j, brake)
                            if (f.length() == e - s + 1) return@Thread
                        } catch (_: Exception) { Thread.sleep(1500) }
                    }
                }.apply { start() })
            }
            val tick = Thread { while (hs.any { it.isAlive }) { tickProgress(j); Thread.sleep(600) } }.apply { start() }
            hs.forEach { it.join() }; tick.join()
            count(j)
            if (j.cancel.get()) { j.state = State.CANCELLED; return }
            if (j.pause.get()) { j.state = State.PAUSED; return }
            for (i in 0 until n) {
                val s = i * seg; val e = if (i == n - 1) j.total - 1 else s + seg - 1
                val f = segOf(j, i)
                if (!f.exists() || f.length() != e - s + 1) {
                    j.state = State.ERROR; j.error = "Segmentos incompletos"; maybeRetry(j); return
                }
            }
            FileOutputStream(fin).use { out ->
                for (i in 0 until n) {
                    FileInputStream(segOf(j, i)).use { it.copyTo(out, 1 shl 20) }
                }
            }
            for (i in 0 until n) segOf(j, i).delete()
        } else {
            val part = partOf(j)
            val have = if (part.exists()) part.length() else 0L
            val tick = Thread { while (j.active && !j.cancel.get() && !j.pause.get()) { tickProgress(j); Thread.sleep(600) } }.apply { start() }
            if (j.total > 0 && have == j.total) { }
            else if (j.ranges && have > 0 && j.total > have) Net.range(j.url, have, j.total - 1, part, ip, ins, j, brake)
            else { if (have > 0) { part.delete(); j.counted = 0 }; Net.full(j.url, part, ip, ins, j, brake) }
            tick.join()
            count(j)
            if (j.cancel.get()) { j.state = State.CANCELLED; return }
            if (j.pause.get()) { j.state = State.PAUSED; return }
            if (j.total > 0 && part.length() < j.total) {
                j.state = State.ERROR; j.error = "Incompleto ${part.length()}/${j.total}"; maybeRetry(j); return
            }
            part.renameTo(fin)
        }

        if (j.total > 0 && fin.length() != j.total) {
            j.state = State.ERROR; j.error = "Incompleto ${fin.length()}/${j.total}"; maybeRetry(j); return
        }
        if (!md5ok(j, fin)) { badFile(j, fin); return }
        finish(j, fin)
    }

    private fun badFile(j: Job, f: File) {
        f.delete(); j.state = State.ERROR; j.error = "MD5 no coincide"; maybeRetry(j)
    }

    private fun md5ok(j: Job, f: File): Boolean {
        if (!Prefs.md5 || !j.etag.matches(Regex("[0-9a-f]{32}"))) return true
        val md = MessageDigest.getInstance("MD5")
        FileInputStream(f).use { s -> val b = ByteArray(1 shl 20); while (true) { val n = s.read(b); if (n == -1) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) } == j.etag
    }

    @Synchronized private fun count(j: Job) {
        val n = bytesOf(j)
        if (n > j.counted) { Prefs.addUsed(n - j.counted); j.counted = n }
    }

    private fun tickProgress(j: Job) {
        count(j)
        j.done = bytesOf(j)
        val now = System.currentTimeMillis()
        val prev = lastTick[j.id]
        if (prev == null) lastTick[j.id] = now to j.done
        else {
            val dt = (now - prev.first) / 1000.0
            if (dt >= 0.6) { j.speed = maxOf(0.0, (j.done - prev.second) / dt); lastTick[j.id] = now to j.done }
        }
        fire(); notifyJob(j)
        if (j.active && Prefs.notif) notifySummary()
    }

    private fun finish(j: Job, fin: File) {
        j.done = fin.length()
        val out = export(fin, j.name)
        j.savedPath = out.first; j.savedUri = out.second
        j.state = State.DONE
        finished.incrementAndGet()
        if (!jobs.containsKey(j.id)) deleteSaved(out.second)
        else Prefs.remember(Util.hashOf(j.url), out.second)
        fin.delete(); partOf(j).delete()
        for (i in 0 until 16) segOf(j, i).delete()
        persist()
    }

    // ---- guardar en la carpeta elegida -------------------------------------
    private fun export(src: File, name: String): Pair<String, String> {
        val mime = Util.mime(name)
        val tree = Prefs.folderUri
        if (tree.isNotEmpty()) {
            try {
                val cr = ctx.contentResolver
                val parent = DocumentsContract.buildDocumentUriUsingTree(
                    Uri.parse(tree), DocumentsContract.getTreeDocumentId(Uri.parse(tree)))
                val doc = DocumentsContract.createDocument(cr, parent, mime, name)
                if (doc != null) {
                    try {
                        cr.openOutputStream(doc)!!.use { o -> FileInputStream(src).use { it.copyTo(o, 1 shl 20) } }
                        return Pair(name, doc.toString())
                    } catch (e: Exception) {
                        runCatching { DocumentsContract.deleteDocument(cr, doc) }
                        throw e
                    }
                }
            } catch (_: Exception) { }
            main.post { android.widget.Toast.makeText(ctx, "No pude usar tu carpeta: guardo en Descargas", android.widget.Toast.LENGTH_LONG).show() }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
                Util.serie(name)?.let { put(MediaStore.Downloads.RELATIVE_PATH, "Download/$it") }
            }
            val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("no se pudo crear en Descargas")
            try {
                cr.openOutputStream(uri)!!.use { o -> FileInputStream(src).use { it.copyTo(o, 1 shl 20) } }
                cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0); cr.update(uri, cv, null, null)
            } catch (e: Exception) {
                runCatching { cr.delete(uri, null, null) }
                throw e
            }
            return Pair("Descargas/" + (Util.serie(name)?.let { "$it/" } ?: "") + name, uri.toString())
        }
        @Suppress("DEPRECATION")
        val d = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
        var f = File(d, name); var i = 1
        while (f.exists()) {
            val b = name.substringBeforeLast('.', name); val e = name.substringAfterLast('.', "")
            f = File(d, if (e.isEmpty()) "${b}_$i" else "${b}_$i.$e"); i++
        }
        FileInputStream(src).use { s -> FileOutputStream(f).use { s.copyTo(it, 1 shl 20) } }
        return Pair(f.absolutePath, Uri.fromFile(f).toString())
    }

    fun fire() { main.post { onChange?.invoke() } }

    // ---- notificaciones ----------------------------------------------------
    private fun pi(action: String, id: String): PendingIntent {
        val i = Intent(ctx, DownloadService::class.java).setAction(action).putExtra("id", id)
        return PendingIntent.getService(ctx, (action + id).hashCode(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private val finished = java.util.concurrent.atomic.AtomicInteger()

    private fun notifyQueueDone() {
        if (activeCount() > 0 || queuedCount() > 0) return
        val n = finished.getAndSet(0)
        if (n < 2 || !Prefs.notif) return
        ctx.getSystemService(NotificationManager::class.java).notify(7777, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("Cola terminada")
            .setContentText("$n archivos descargados").setAutoCancel(true).build())
    }

    fun notifyJob(j: Job) {
        if (!Prefs.notif) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val nid = j.id.hashCode()
        if (j.state == State.DONE) {
            nm.cancel(nid)
            nm.notify(nid + 1, NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat).setContentTitle("Descarga completa")
                .setContentText(j.name).setAutoCancel(true).build())
            return
        }
        if (!j.active) { nm.cancel(nid); return }
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        nm.notify(nid, NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle(j.name)
            .setContentText("${j.pct / 10}% · ${Util.speed(j.speed)} · ETA ${Util.dur(j.eta)}")
            .setProgress(100, j.pct / 10, j.total <= 0)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open)
            .addAction(0, "Pausar", pi("PAUSE", j.id))
            .addAction(0, "Cancelar", pi("CANCEL", j.id))
            .build())
    }

    fun summary(): android.app.Notification {
        val act = all().filter { it.active }
        val txt = if (act.isEmpty()) "${queuedCount()} en cola · ${all().count { it.state == State.DONE }} listas"
        else "${act.size} descargando · ${Util.speed(totalSpeed())}"
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("Nodo DM · " + Prefs.ip)
            .setContentText(txt).setOngoing(act.isNotEmpty()).setOnlyAlertOnce(true)
            .setContentIntent(open).setPriority(NotificationCompat.PRIORITY_LOW).build()
    }

    fun notifySummary() {
        try { ctx.getSystemService(NotificationManager::class.java).notify(SUMMARY_ID, summary()) } catch (_: Exception) {}
    }

    // ---- persistencia ------------------------------------------------------
    fun persist() {
        val arr = JSONArray()
        all().forEach { j ->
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
                val f = Job::class.java.getDeclaredField("id"); f.isAccessible = true; f.set(j, o.getString("id"))
                j.total = o.optLong("total"); j.error = o.optString("error")
                j.etag = o.optString("etag"); j.ctype = o.optString("ctype"); j.ext = o.optString("ext")
                j.ranges = o.optBoolean("ranges"); j.threads = o.optInt("threads", 4)
                j.node = o.optString("node"); j.savedPath = o.optString("savedPath")
                j.savedUri = o.optString("savedUri"); j.createdAt = o.optLong("at", System.currentTimeMillis())
                j.state = runCatching { State.valueOf(o.getString("state")) }.getOrDefault(State.PAUSED)
                if (j.active) j.state = State.QUEUED
                j.done = if (j.state == State.DONE) j.total else bytesOf(j)
                jobs[j.id] = j
            }
        } catch (_: Exception) {}
    }
}
