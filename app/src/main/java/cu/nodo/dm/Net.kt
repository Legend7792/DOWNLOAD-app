package cu.nodo.dm

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.*

class HttpResp(
    val code: Int,
    val headers: Map<String, String>,
    private val sock: SSLSocket,
    private val raw: InputStream
) : AutoCloseable {
    val length: Long = headers["content-length"]?.toLongOrNull() ?: -1L
    private val chunked = headers["transfer-encoding"]?.contains("chunked", true) == true
    val body: InputStream = if (chunked) Chunked(raw) else raw
    override fun close() { try { sock.close() } catch (_: Exception) {} }
}

private class Chunked(private val src: InputStream) : InputStream() {
    private var remaining = 0L
    private var started = false
    private var eof = false

    private fun line(): String {
        val sb = StringBuilder()
        while (true) {
            val c = src.read()
            if (c == -1) throw EOFException("fin leyendo tamaño de bloque")
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun next() {
        if (eof) return
        if (!started) { line(); started = true }
        val l = line().substringBefore(';').trim()
        val n = java.lang.Long.parseLong(l, 16)
        if (n == 0L) { line(); eof = true; remaining = 0 } else remaining = n
    }

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (eof) return -1
        if (remaining == 0L) {
            if (started) { line() }
            next()
            if (eof) return -1
        }
        val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n == -1) throw EOFException("corte en bloque")
        remaining -= n
        if (remaining == 0L) { line() }
        return n
    }
}

object Net {
    const val HOST = "status.todus.cu"
    private const val UA = "Wget/1.21.3"

    private fun trustAll(): Array<TrustManager> = arrayOf(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    })

    private fun open(path: String, range: String?, ip: String, insecure: Boolean): HttpResp {
        val plain = Socket()
        plain.tcpNoDelay = true
        plain.keepAlive = true
        plain.connect(InetSocketAddress(ip, 443), 20000)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, if (insecure) trustAll() else null, SecureRandom())
        val s = ctx.socketFactory.createSocket(plain, HOST, 443, true) as SSLSocket
        s.soTimeout = 60000
        val p = SSLParameters()
        p.serverNames = listOf(SNIHostName(HOST))
        p.endpointIdentificationAlgorithm = if (insecure) null else "HTTPS"
        s.sslParameters = p
        s.startHandshake()
        if (!insecure) {
            HttpsURLConnection.getDefaultHostnameVerifier().verify(HOST, s.session)
        }

        val sb = StringBuilder("GET $path HTTP/1.1\r\n")
        sb.append("Host: ").append(HOST).append("\r\n")
        sb.append("User-Agent: ").append(UA).append("\r\n")
        sb.append("Accept: */*\r\n")
        sb.append("Accept-Language: es-ES,es;q=0.9,en;q=0.8\r\n")
        sb.append("Accept-Encoding: identity\r\n")
        sb.append("Connection: close\r\n")
        if (range != null) sb.append("Range: ").append(range).append("\r\n")
        sb.append("\r\n")
        s.outputStream.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        s.outputStream.flush()

        val input = BufferedInputStream(s.getInputStream(), 64 * 1024)
        val status = readLine(input) ?: throw IOException("sin respuesta del nodo")
        val parts = status.split(" ")
        val code = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val h = LinkedHashMap<String, String>()
        while (true) {
            val l = readLine(input) ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        return HttpResp(code, h, s, input)
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    fun probe(url: String, ip: String, insecure: Boolean): Probe {
        val u = URI(url)
        val path = u.rawPath + (if (u.rawQuery != null) "?" + u.rawQuery else "")
        open(path, "bytes=0-0", ip, insecure).use { r ->
            val cr = r.headers["content-range"] ?: ""
            val total = if (cr.contains("/")) cr.substringAfterLast('/').toLongOrNull() ?: 0L
                        else r.headers["content-length"]?.toLongOrNull() ?: 0L
            return Probe(
                r.code, total,
                r.headers["content-type"] ?: "",
                (r.headers["etag"] ?: "").trim('"'),
                r.code == 206 && (r.headers["accept-ranges"] ?: "").equals("bytes", true),
                r.headers["content-disposition"] ?: ""
            )
        }
    }

    /** Descarga [from..to] y lo AÑADE al archivo. Devuelve los bytes escritos. */
    fun range(url: String, from: Long, to: Long, out: java.io.File, ip: String,
              insecure: Boolean, capBps: Long, job: Job): Long {
        val u = URI(url)
        val path = u.rawPath + (if (u.rawQuery != null) "?" + u.rawQuery else "")
        open(path, "bytes=$from-$to", ip, insecure).use { r ->
            if (r.code != 206 && r.code != 200) throw IOException("HTTP ${r.code}")
            var written = 0L
            java.io.RandomAccessFile(out, "rw").use { raf ->
                raf.seek(out.length())
                val buf = ByteArray(64 * 1024)
                val t0 = System.nanoTime()
                while (true) {
                    if (job.cancel.get() || job.pause.get()) break
                    val n = r.body.read(buf)
                    if (n == -1) break
                    raf.write(buf, 0, n)
                    written += n
                    if (capBps > 0) {
                        val expect = written.toDouble() / capBps
                        val real = (System.nanoTime() - t0) / 1e9
                        if (expect > real) {
                            val ms = ((expect - real) * 1000).toLong()
                            if (ms > 0) Thread.sleep(minOf(ms, 500))
                        }
                    }
                }
            }
            return written
        }
    }

    /** Descarga completa (sin rangos) desde el principio. */
    fun full(url: String, out: java.io.File, ip: String, insecure: Boolean,
             capBps: Long, job: Job, onBytes: (Long) -> Unit): Long {
        val u = URI(url)
        val path = u.rawPath + (if (u.rawQuery != null) "?" + u.rawQuery else "")
        open(path, null, ip, insecure).use { r ->
            if (r.code != 200) throw IOException("HTTP ${r.code}")
            var written = 0L
            java.io.FileOutputStream(out).use { fo ->
                val buf = ByteArray(64 * 1024)
                val t0 = System.nanoTime()
                while (true) {
                    if (job.cancel.get() || job.pause.get()) break
                    val n = r.body.read(buf)
                    if (n == -1) break
                    fo.write(buf, 0, n)
                    written += n
                    onBytes(written)
                    if (capBps > 0) {
                        val expect = written.toDouble() / capBps
                        val real = (System.nanoTime() - t0) / 1e9
                        if (expect > real) {
                            val ms = ((expect - real) * 1000).toLong()
                            if (ms > 0) Thread.sleep(minOf(ms, 500))
                        }
                    }
                }
            }
            return written
        }
    }
}
