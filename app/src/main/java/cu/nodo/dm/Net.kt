/** Descarga [from..to] y lo AÑADE al archivo. */
    fun range(url: String, from: Long, to: Long, out: java.io.File, ip: String,
              insecure: Boolean, job: Job, brake: (Int) -> Unit): Long {
        val u = URI(url)
        val path = u.rawPath + (if (u.rawQuery != null) "?" + u.rawQuery else "")
        open(path, "bytes=$from-$to", ip, insecure).use { r ->
            if (r.code != 206 && r.code != 200) throw IOException("HTTP ${r.code}")
            var written = 0L
            java.io.RandomAccessFile(out, "rw").use { raf ->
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

    /** Descarga completa (sin rangos). */
    fun full(url: String, out: java.io.File, ip: String, insecure: Boolean,
             job: Job, brake: (Int) -> Unit): Long {
        val u = URI(url)
        val path = u.rawPath + (if (u.rawQuery != null) "?" + u.rawQuery else "")
        open(path, null, ip, insecure).use { r ->
            if (r.code != 200) throw IOException("HTTP ${r.code}")
            var written = 0L
            java.io.FileOutputStream(out).use { fo ->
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
