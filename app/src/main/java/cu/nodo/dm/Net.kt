package cu.nodo.dm

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Respuesta HTTP cruda. El cuerpo se lee de body; close() cierra el socket. */
class HttpResp(
    val code: Int,
    val headers: Map<String, String>,
    private val sock: SSLSocket,
    raw: InputStream
) : Closeable {
    private val chunked =
        headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
    val body: InputStream = if (chunked) Chunked(raw) else raw
    override fun close() { try { sock.close() } catch (_: Exception) {} }
}

/** Lector de Transfer-Encoding: chunked (por si el servidor no manda Content-Length). */
private class Chunked(private val src: InputStream) : InputStream() {
    private var remaining = 0L
    private var eof = false

    private fun line(): String {
        val sb = StringBuilder()
        while (true) {
            val c = src.read()
            if (c == -1) throw EOFException("fin leyendo una linea del cuerpo")
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun nextChunk() {
        val n = line().substringBefore(';').trim().toLong(16)
        if (n == 0L) { line(); eof = true; remaining = 0 } else remaining = n
    }

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (eof) return -1
        if (len == 0) return 0
        if (remaining == 0L) {
            nextChunk()
            if (eof) return -1
        }
        val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n == -1) throw EOFException("corte dentro de un bloque")
        remaining -= n
        if (remaining == 0L) line()   // CRLF que sigue a los datos del bloque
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

    /**
     * Abre el socket a la IP indicada pero hace el TLS con el nombre real:
     * createSocket(plain, HOST, 443, true) usa HOST como peer host, asi que el SNI
     * sigue siendo status.todus.cu y el certificado se valida contra ese nombre.
     */
    private fun open(path: String, range: String?, ip: String, insecure: Boolean): HttpResp {
        val plain = Socket()
        plain.tcpNoDelay = true
        plain.keepAlive = true
        plain.connect(InetSocketAddress(ip, 443), 20000)

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, if (insecure) trustAll() else null, SecureRandom())
        val s = ctx.socketFactory.createSocket(plain, HOST, 443, true) as SSLSocket
        s.soTimeout = 60000
        s.startHandshake()

        if (!insecure && !HttpsURLConnection.getDefaultHostnameVerifier().verify(HOST, s.session)) {
            try { s.close() } catch (_: Exception) {}
            throw IOException("El certificado no corresponde a $HOST")
        }

        val sb = StringBuilder()
        sb.append("GET ").append(path).append(" HTTP/1.1\r\n")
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
        val status = readHeaderLine(input) ?: throw IOException("sin respuesta del nodo")
        val code = status.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
        val h = LinkedHashMap<String, String>()
        while (true) {
            val l = readHeaderLine(input) ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        return HttpResp(code, h, s, input)
    }

    private fun readHeaderLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun pathOf(url: String): String {
        val u = URI(url)
        return u.rawPath + (if (u.rawQuery != null) "?" + u.rawQuery else "")
    }

    /** Pide 1 byte para saber tamaño, tipo, ETag y si admite rangos. */
    fun probe(url: String, ip: String, insecure: Boolean): Probe {
        open(pathOf(url), "bytes=0-0", ip, insecure).use { r ->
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

    /** Baja el rango from..to y lo AÑADE al archivo. Devuelve los bytes escritos. */
    fun range(url: String, from: Long, to: Long, out: File, ip: String,
              insecure: Boolean, job: Job, brake: (Int) -> Unit): Long {
        open(pathOf(url), "bytes=$from-$to", ip, insecure).use { r ->
            if (r.code != 206 && r.code != 200) throw IOException("HTTP ${r.code}")
            var written = 0L
            RandomAccessFile(out, "rw").use { raf ->
                raf.seek(out.length())
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (job.cancel.get() || job.pause.get()) break
                    val n = r.body.read(buf)
                    if (n == -1) break
                    raf.write(buf, 0, n)
                    written += n
                    brake(n)
                }
            }
            return written
        }
    }

    /** Baja el archivo entero (cuando el servidor no admite rangos). */
    fun full(url: String, out: File, ip: String, insecure: Boolean,
             job: Job, brake: (Int) -> Unit): Long {
        open(pathOf(url), null, ip, insecure).use { r ->
            if (r.code != 200) throw IOException("HTTP ${r.code}")
            var written = 0L
            FileOutputStream(out).use { fo ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (job.cancel.get() || job.pause.get()) break
                    val n = r.body.read(buf)
                    if (n == -1) break
                    fo.write(buf, 0, n)
                    written += n
                    brake(n)
                }
            }
            return written
        }
    }
}
