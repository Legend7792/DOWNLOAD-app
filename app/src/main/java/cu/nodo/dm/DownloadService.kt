package cu.nodo.dm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private var cpu: android.os.PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate(); Prefs.init(this); Manager.init(this)
        cpu = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "nodo:descarga").apply { acquire() }
    }

    override fun onDestroy() {
        running = false; ready = false
        cpu?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "PAUSE" -> intent.getStringExtra("id")?.let { Manager.pause(it) }
            "CANCEL" -> intent.getStringExtra("id")?.let { Manager.cancel(it) }
        }
        val n = Manager.summary()
        if (Build.VERSION.SDK_INT >= 29) startForeground(Manager.SUMMARY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(Manager.SUMMARY_ID, n)
        running = true
        ready = true
        Manager.stopIfIdle()
        return START_STICKY
    }

    companion object {
        private var running = false
        private var ready = false
        fun start(c: Context) {
            if (running) return
            running = true
            val i = Intent(c, DownloadService::class.java)
            try { if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i) }
            catch (e: Exception) { running = false } // Android no deja arrancarlo en segundo plano
        }
        fun stop(c: Context) {
            if (!running || !ready) return
            running = false; ready = false
            c.stopService(Intent(c, DownloadService::class.java))
        }
    }
}
