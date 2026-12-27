package cu.nodo.dm

import java.util.Locale

object Util {
    private val URL_RE = Regex(
        "(https?://)?[A-Za-z0-9._~:/?#@!$&()*+,;=%-]*(?:status|s3)\\.todus\\.cu(?::\\d+)?/todus/file/[A-Za-z0-9._~:/?#@!$&()*+,;=%-]+",
        RegexOption.IGNORE_CASE
    )

    fun extract(text: String): String {
        val m = URL_RE.find(text) ?: return ""
        var u = m.value.trimEnd(')', '.', ',', ';', '!', '?')
        if (!u.startsWith("http", true)) u = "https://$u"
        return u.replace("://s3.todus.cu", "://status.todus.cu")
    }

    fun hashOf(url: String): String =
        url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')

    /** Separa una línea de shell en palabras, respetando comillas y barras invertidas. */
    private fun words(line: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < line.length) {
            while (i < line.length && line[i].isWhitespace()) i++
            if (i >= line.length || line[i] == '#') break
            val w = StringBuilder()
            while (i < line.length && !line[i].isWhitespace()) {
                val c = line[i++]
                if (c == '\'') {
                    while (i < line.length && line[i] != '\'') w.append(line[i++])
                    i++
                } else if (c == '"') {
                    while (i < line.length && line[i] != '"') {
                        if (line[i] == '\\' && i + 1 < line.length && line[i + 1] in "\"\\$`") i++
                        w.append(line[i++])
                    }
                    i++
                } else if (c == '\\') {
                    if (i < line.length) w.append(line[i++])
                } else w.append(c)
            }
            out.add(w.toString())
        }
        return out
    }

    /** Lee líneas `ren 'hash' 'nombre'` o `mv 'hash' 'nombre'`. Clave = hash sin extensión. */
    fun parseSh(text: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (line in text.lines()) {
            val w = words(line.trim())
            if (w.isEmpty() || (w[0] != "ren" && w[0] != "mv")) continue
            val args = w.drop(1).filter { !it.startsWith("-") }
            if (args.size < 2 || args[0].contains('$') || args[1].isEmpty()) continue
            val key = args[0].substringAfterLast('/').substringBefore('.')
            if (key.isNotEmpty()) map[key] = args[1].substringAfterLast('/')
        }
        return map
    }

    class Chapter(val title: String, val key: String, val season: Int, val episode: Int?)

    private val LEAD = Regex("^(\\d{1,3})[\\s._-]+(?=\\D)")
    private val MARK = Regex(
        "[\\s._-]+(?:(?:[ST](\\d{1,2})[\\s._-]*)?(?:E|Episodio|Cap[ií]tulo|Cap|Ep)[\\s._-]*(\\d{1,4})|(\\d{2,3}))$",
        RegexOption.IGNORE_CASE
    )

    /** Entiende "03 Título - E03", "10 Título [x]", "Título T02E05", "Título - 05". */
    fun chapter(name: String): Chapter {
        var s = name.substringBeforeLast('.').replace(Regex("\\[[^\\]]*\\]|\\([^)]*\\)"), " ").trim()
        var ep: Int? = null
        var season = 0
        LEAD.find(s)?.let { ep = it.groupValues[1].toInt(); s = s.substring(it.range.last + 1) }
        MARK.find(s)?.let {
            season = it.groupValues[1].toIntOrNull() ?: 0
            ep = it.groupValues[2].ifEmpty { it.groupValues[3] }.toInt()
            s = s.substring(0, it.range.first)
        }
        val title = s.trim(' ', '.', '-', '_')
        return Chapter(title, title.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim(), season, ep)
    }

    fun serie(name: String): String? = chapter(name).let { if (it.episode == null || it.title.isEmpty()) null else it.title }

    fun episode(name: String): Int? = chapter(name).episode

    /** Series en el orden en que aparecen; dentro de cada una, por temporada y capítulo. */
    fun <T> chapterOrder(items: List<T>, name: (T) -> String): List<T> {
        val info = items.map { it to chapter(name(it)) }
        val rank = HashMap<String, Int>()
        info.forEach { if (it.second.key !in rank) rank[it.second.key] = rank.size }
        return info.sortedWith(compareBy<Pair<T, Chapter>>({ rank[it.second.key] }, { it.second.season }, { it.second.episode ?: 0 }))
            .map { it.first }
    }

    /** Clave para ordenar "2" antes que "10". */
    /** Errores que se arreglan solos cuando vuelve la red. */
    fun transient(error: String): Boolean =
        listOf("HTTP 4", "MD5", "Sin espacio", "Ese enlace").none { error.startsWith(it) }

    fun natural(s: String): String =
        Regex("\\d+").replace(s.lowercase()) { it.value.padStart(12, '0') }

    fun sanitize(n: String, max: Int = 150): String {
        var s = n.replace(Regex("[\\u0000-\\u001f\\u007f/\\\\:*?\"<>|]"), "-")
            .replace(Regex("\\s+"), " ").trim(' ', '.')
            .replace(Regex("-{2,}"), "-")
        if (s.isEmpty()) return "archivo"
        if (s.length > max) {
            val i = s.lastIndexOf('.')
            val ext = if (i > 0 && s.length - i <= 8) s.substring(i) else ""
            s = s.take(max - ext.length).trimEnd(' ', '.', '-') + ext
        }
        return s.ifEmpty { "archivo" }
    }

    fun size(b: Long): String {
        var v = b.toDouble(); var i = 0
        val u = arrayOf("B", "KB", "MB", "GB", "TB")
        while (v >= 1024 && i < 4) { v /= 1024; i++ }
        return if (i == 0) "${b} B" else String.format(Locale.US, "%.1f %s", v, u[i])
    }

    fun speed(bps: Double): String = if (bps <= 0) "—" else size(bps.toLong()) + "/s"

    fun dur(s: Long): String {
        if (s < 0) return "—"
        val m = s / 60; val sec = s % 60
        return String.format(Locale.US, "%02d:%02d", m, sec)
    }

    fun extFor(ctype: String): String {
        val c = ctype.lowercase(Locale.US)
        return when {
            c.contains("pdf") -> ".pdf"; c.contains("mp4") -> ".mp4"
            c.contains("webm") -> ".webm"; c.contains("matroska") -> ".mkv"
            c.contains("mpeg") || c.contains("mp3") -> ".mp3"
            c.contains("zip") -> ".zip"; c.contains("rar") -> ".rar"
            c.contains("7z") -> ".7z"; c.contains("android.package-archive") -> ".apk"
            c.contains("jpeg") -> ".jpg"; c.contains("png") -> ".png"
            c.contains("gif") -> ".gif"; c.contains("webp") -> ".webp"
            c.contains("plain") -> ".txt"; c.contains("json") -> ".json"
            else -> ".bin"
        }
    }

    fun mime(name: String): String {
        val e = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when (e) {
            "mp4" -> "video/mp4"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"; "pdf" -> "application/pdf"; "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"; "webp" -> "image/webp"; "zip" -> "application/zip"
            "apk" -> "application/vnd.android.package-archive"; "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}
