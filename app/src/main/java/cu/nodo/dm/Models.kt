package cu.nodo.dm

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class State { QUEUED, PROBE, DOWNLOAD, PAUSED, DONE, ERROR, CANCELLED }

class Job(var url: String, var name: String) {
    val id: String = UUID.randomUUID().toString().substring(0, 8)
    var total: Long = 0
    var done: Long = 0
    var speed: Double = 0.0
    var state: State = State.QUEUED
    var error: String = ""
    var etag: String = ""
    var ctype: String = ""
    var ext: String = ""
    var ranges: Boolean = false
    var threads: Int = 4
    var node: String = ""
    var savedPath: String = ""
    var savedUri: String = ""
    var createdAt: Long = System.currentTimeMillis()
    var attempts: Int = 0
    var notBefore: Long = 0
    var counted: Long = 0
    var offlineSince: Long = 0
    var progressMark: Long = 0
    @Volatile var busy = false
    @Volatile var again = false

    val cancel = AtomicBoolean(false)
    val pause = AtomicBoolean(false)

    val pct: Int get() = if (total > 0) ((done * 1000) / total).toInt().coerceIn(0, 1000) else 0
    val eta: Long get() = if (speed > 1 && total > done) ((total - done) / speed).toLong() else -1
    val active: Boolean get() = state == State.PROBE || state == State.DOWNLOAD
}

data class Probe(
    val code: Int, val total: Long, val ctype: String,
    val etag: String, val ranges: Boolean, val disposition: String
)
