package cu.nodo.dm

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cu.nodo.dm.databinding.ActivityMainBinding
import cu.nodo.dm.databinding.DialogSettingsBinding

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private lateinit var adapter: JobAdapter
    private val h = Handler(Looper.getMainLooper())
    private var filter = 0
    private var query = ""
    private val tick = object : Runnable {
        override fun run() { refresh(); h.postDelayed(this, 1000) }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        Prefs.init(this); Manager.init(this)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        adapter = JobAdapter(
            onPause = { Manager.pause(it.id) },
            onResume = { Manager.resume(it.id) },
            onDelete = { confirmDelete(it) },
            onDetail = { detail(it) },
            onOpen = { open(it) }
        )
        b.rv.layoutManager = LinearLayoutManager(this)
        b.rv.adapter = adapter
        Manager.onChange = { refresh() }

        b.btnAdd.setOnClickListener {
            val err = Manager.add(b.etUrl.text.toString(), b.etName.text.toString())
            if (err != null) toast(err)
            else { b.etUrl.setText(""); b.etName.setText("") }
        }
        b.btnPaste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (t.isEmpty()) toast("Portapapeles vacío") else b.etUrl.setText(t)
        }
        b.btnSettings.setOnClickListener { settings() }
        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) { query = s?.toString() ?: ""; refresh() }
            override fun afterTextChanged(s: Editable?) {}
        })
        b.chipAll.setOnClickListener { filter = 0; refresh() }
        b.chipActive.setOnClickListener { filter = 1; refresh() }
        b.chipDone.setOnClickListener { filter = 2; refresh() }

        handleIntent(intent)
        askPermissions()
        refresh()
    }

    override fun onNewIntent(i: Intent?) { super.onNewIntent(i); handleIntent(i) }

    private fun handleIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND && i.type == "text/plain") {
            val t = i.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            b.etUrl.setText(t)
        }
    }

    private fun askPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (need.isNotEmpty()) ActivityCompat.requestPermissions(this, need.toTypedArray(), 7)
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { h.removeCallbacks(tick) }

    private fun refresh() {
        var list = Manager.all()
        if (filter == 1) list = list.filter { it.active }
        if (filter == 2) list = list.filter { it.state == State.DONE }
        if (query.isNotBlank()) list = list.filter { it.name.contains(query, true) || it.url.contains(query, true) }
        adapter.items = list
        adapter.notifyDataSetChanged()
        b.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        b.tvNode.text = Prefs.ip
        b.tvActive.text = "${Manager.activeCount()} activas"
        b.tvSpeed.text = Util.speed(Manager.totalSpeed())
        b.tvDone.text = "${Manager.all().count { it.state == State.DONE }} listas"
        b.chipAll.alpha = if (filter == 0) 1f else 0.5f
        b.chipActive.alpha = if (filter == 1) 1f else 0.5f
        b.chipDone.alpha = if (filter == 2) 1f else 0.5f
    }

    private fun confirmDelete(j: Job) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Borrar")
            .setMessage("Se borra de la lista y los parciales. Lo ya guardado en Descargas no se toca.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ -> Manager.delete(j.id) }
            .show()
    }

    private fun detail(j: Job) {
        val msg = buildString {
            appendLine("Estado: ${j.state}")
            appendLine("Progreso: ${j.pct / 10}%")
            appendLine("Tamaño: ${Util.size(j.done)} / ${Util.size(j.total)}")
            appendLine("Velocidad: ${Util.speed(j.speed)}")
            appendLine("Nodo: ${j.node}")
            appendLine("Conexiones: ${j.threads}")
            appendLine("Tipo: ${j.ctype}")
            if (j.savedPath.isNotEmpty()) appendLine("Guardado: ${j.savedPath}")
            if (j.error.isNotEmpty()) appendLine("Error: ${j.error}")
            appendLine()
            appendLine(j.url)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(j.name)
            .setMessage(msg)
            .setPositiveButton("Cerrar", null)
            .setNeutralButton("Copiar enlace") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("url", j.url))
                toast("Enlace copiado")
            }
            .show()
    }

    private fun open(j: Job) {
        if (j.savedUri.isEmpty()) { toast("Aún no está guardado"); return }
        try {
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(j.savedUri), Util.mime(j.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
        } catch (e: Exception) { toast("No hay app para abrir ese archivo") }
    }

    private fun settings() {
        val v = DialogSettingsBinding.inflate(layoutInflater)
        v.etIp.setText(Prefs.ip)
        v.etCap.setText(Prefs.capKb.toString())
        val opts = (1..16).map { "$it" }
        v.spThreads.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, opts)
        v.spThreads.setSelection(Prefs.threads - 1)
        v.swMd5.isChecked = Prefs.md5
        v.swNotif.isChecked = Prefs.notif
        v.swInsecure.isChecked = Prefs.insecure
        MaterialAlertDialogBuilder(this)
            .setTitle("Ajustes del motor")
            .setView(v.root)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                val ip = v.etIp.text.toString().trim()
                if (ip.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) Prefs.ip = ip else toast("IP no válida")
                Prefs.threads = v.spThreads.selectedItemPosition + 1
                Prefs.capKb = v.etCap.text.toString().toIntOrNull() ?: 0
                Prefs.md5 = v.swMd5.isChecked
                Prefs.notif = v.swNotif.isChecked
                Prefs.insecure = v.swInsecure.isChecked
                refresh()
                toast("Guardado")
            }
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
