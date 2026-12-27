package cu.nodo.dm

import android.Manifest
import android.content.ClipData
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
import androidx.activity.result.contract.ActivityResultContracts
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
    private var shown = emptyList<String>()
    private var query = ""
    private var settingsBinding: DialogSettingsBinding? = null

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            Prefs.folderUri = uri.toString()
            settingsBinding?.tvFolder?.text = uri.lastPathSegment ?: uri.toString()
            toast("Carpeta guardada")
        }
    }
    private val pickTxt = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            try {
                val all = uris.joinToString("\n") { u ->
                    contentResolver.openInputStream(u)?.bufferedReader()?.use { it.readText() } ?: ""
                }
                toast(Manager.importText(all))
            } catch (e: Exception) { toast("No pude leer el archivo: ${e.message}") }
        }
    }

    private val tick = object : Runnable { override fun run() { refresh(); h.postDelayed(this, 1000) } }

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
            onOpen = { open(it) })
        b.rv.layoutManager = LinearLayoutManager(this)
        b.rv.adapter = adapter
        Manager.onChange = { refresh() }

        b.btnNew.setOnClickListener {
            if (adapter.selected.isNotEmpty()) { clearSelection(); return@setOnClickListener }
            val show = b.adder.visibility != View.VISIBLE
            b.adder.visibility = if (show) View.VISIBLE else View.GONE
            b.btnNew.text = if (show) "Cerrar" else "Nueva"
        }
        b.btnAdd.setOnClickListener {
            val raw = b.etUrl.text.toString()
            val lines = raw.split('\n').filter { it.isNotBlank() }
            if (lines.size > 1) {
                toast(Manager.importText(raw))
            } else {
                val err = Manager.add(raw, b.etName.text.toString())
                if (err != null) { toast(err); return@setOnClickListener }
            }
            b.etUrl.setText(""); b.etName.setText("")
            b.adder.visibility = View.GONE; b.btnNew.text = "Nueva"
        }
        b.btnPaste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (t.isEmpty()) toast("Portapapeles vacío") else b.etUrl.setText(t)
        }
        b.btnImport.setOnClickListener { pickTxt.launch(arrayOf("*/*")) }
        b.btnSettings.setOnClickListener { v ->
            android.widget.PopupMenu(this, v).apply {
                menu.add("Seleccionar todo").setOnMenuItemClickListener {
                    adapter.selected.addAll(adapter.items.map { it.id }); paintSelection(); true
                }
                if (adapter.selected.isNotEmpty()) menu.add("Poner selección primero").setOnMenuItemClickListener {
                    Manager.all().filter { it.id in adapter.selected && it.state != State.DONE }
                        .sortedByDescending { it.createdAt }.forEach { Manager.first(it.id) }
                    Prefs.sort = 1; clearSelection(); true
                }
                menu.add("Ordenar cola por capítulos").setOnMenuItemClickListener {
                    Manager.orderByName(); Prefs.sort = 1; refresh(); toast("Se descargará en ese orden"); true
                }
                menu.add("Abrir Descargas").setOnMenuItemClickListener {
                    try { startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                    catch (e: Exception) { toast("No pude abrir Descargas") }
                    true
                }
                menu.add("Ajustes").setOnMenuItemClickListener { settings(); true }
                menu.add("Exportar lista").setOnMenuItemClickListener { exportDoc.launch("nodo-lista.txt"); true }
                show()
            }
        }
        adapter.onSelect = { paintSelection() }
        adapter.onNewLink = { j ->
            val input = android.widget.EditText(this).apply { hint = "Pega el enlace nuevo" }
            dlg().setTitle("Cambiar enlace").setView(input)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Cambiar") { _, _ -> toast(Manager.changeUrl(j.id, input.text.toString())) }
                .show()
        }
        // Atrás cancela primero la selección
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (adapter.selected.isNotEmpty()) clearSelection()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
        b.btnSort.setOnClickListener { Prefs.sort = (Prefs.sort + 1) % 4; refresh(); toast(sortName()) }
        b.chipAll.setOnClickListener { filter = 0; refresh() }
        b.chipActive.setOnClickListener { filter = 1; refresh() }
        b.chipQueue.setOnClickListener { filter = 3; refresh() }
        b.chipDone.setOnClickListener { filter = 2; refresh() }
        b.btnPauseAll.setOnClickListener {
            if (adapter.selected.isEmpty()) { Manager.pauseAll(); toast("Todo en pausa") }
            else {
                Manager.all().filter { it.id in adapter.selected && (it.active || it.state == State.QUEUED) }.forEach { Manager.pause(it.id) }
                clearSelection()
            }
        }
        b.btnResumeAll.setOnClickListener {
            if (adapter.selected.isEmpty()) { Manager.resumeAll(); toast("Reanudado") }
            else {
                Manager.all().filter { it.id in adapter.selected && !it.active && it.state != State.DONE }.forEach { Manager.resume(it.id) }
                clearSelection()
            }
        }
        b.btnClear.setOnClickListener {
            if (adapter.selected.isEmpty()) { Manager.clearDone(); toast("Lista de completadas limpiada") }
            else dlg().setTitle("Quitar ${adapter.selected.size} de la lista")
                .setMessage("Los archivos terminados no se borran. Lo descargado a medias sí.")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Quitar") { _, _ -> adapter.selected.toList().forEach { Manager.delete(it) }; clearSelection() }
                .show()
        }
        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) { query = s?.toString() ?: ""; refresh() }
            override fun afterTextChanged(s: Editable?) {}
        })

        if (Manager.activeCount() + Manager.queuedCount() > 0) DownloadService.start(this)
        if (s == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) handleIntent(intent)
        askPermissions(); applyTheme(); refresh()
    }

    override fun onNewIntent(i: Intent?) { super.onNewIntent(i); handleIntent(i) }
    private fun handleIntent(i: Intent?) {
        val file = if (i?.action == Intent.ACTION_VIEW) i.data else null
        if (file != null) {
            try {
                val text = contentResolver.openInputStream(file)?.bufferedReader()?.use { it.readText() } ?: ""
                toast(Manager.importText(text))
            } catch (e: Exception) { toast("No pude leer el archivo") }
            i?.data = null
        }
        @Suppress("DEPRECATION")
        val shared: List<Uri> = if (i == null) emptyList() else when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
        if (shared.isNotEmpty()) {
            try {
                val all = shared.joinToString("\n") { u ->
                    contentResolver.openInputStream(u)?.bufferedReader()?.use { it.readText() } ?: ""
                }
                toast(Manager.importText(all))
            } catch (e: Exception) { toast("No pude leer los archivos") }
            i?.removeExtra(Intent.EXTRA_STREAM)
            return
        }
        if (i?.action == Intent.ACTION_SEND && i.type == "text/plain")
            {
            b.etUrl.setText(i.getStringExtra(Intent.EXTRA_TEXT) ?: "")
            b.adder.visibility = View.VISIBLE; b.btnNew.text = "Cerrar"
        }
    }

    private fun sortName() = arrayOf("Más recientes", "Más antiguas", "Serie y capítulo", "Tamaño")[Prefs.sort]

    private fun applyTheme() {
        val p = Theme.cur()
        window.statusBarColor = p.bg; window.navigationBarColor = p.bg
        b.root.setBackgroundColor(p.bg)
        androidx.core.view.WindowCompat.getInsetsController(window, b.root).apply {
            isAppearanceLightStatusBars = Prefs.theme == 4
            isAppearanceLightNavigationBars = Prefs.theme == 4
        }
        b.header.setBackgroundColor(p.surface)
        b.tvTitle.setTextColor(p.text); b.tvNode.setTextColor(p.ok)
        b.tvAddTitle.setTextColor(p.text)
        b.adder.background = Theme.card(b.adder, p)
        listOf(b.etUrl, b.etName, b.etSearch).forEach {
            it.background = Theme.input(it, p); it.setTextColor(p.text); it.setHintTextColor(p.muted)
        }
        listOf(b.tvActive, b.tvSpeed, b.tvDone).forEach { it.background = Theme.card(it, p, 10f); it.setTextColor(p.text) }
        b.tvEmpty.setTextColor(p.muted)
        listOf(b.btnAdd, b.btnNew).forEach {
            it.backgroundTintList = android.content.res.ColorStateList.valueOf(p.accent); it.setTextColor(0xFFFFFFFF.toInt())
        }
        Theme.tint(b.btnPaste, p.accent); Theme.tint(b.btnSettings, p.text); Theme.tint(b.btnImport, p.text)
        paintTabs(p)
        Theme.tint(b.btnSort, p.text)
        Theme.tint(b.btnPauseAll, p.warn); Theme.tint(b.btnResumeAll, p.ok); Theme.tint(b.btnClear, p.muted)
        fun tint(c: Int) = android.content.res.ColorStateList.valueOf(c)
        b.btnImport.iconTint = tint(p.text); b.btnSettings.iconTint = tint(p.text)
        b.btnPauseAll.iconTint = tint(p.warn); b.btnResumeAll.iconTint = tint(p.ok)
        b.btnClear.iconTint = tint(p.muted); b.btnNew.iconTint = tint(0xFFFFFFFF.toInt())
        adapter.notifyDataSetChanged()
    }

    private fun paintTabs(p: Pal) {
        listOf(b.chipAll to 0, b.chipActive to 1, b.chipQueue to 3, b.chipDone to 2).forEach { (v, f) ->
            v.setTextColor(if (filter == f) p.accent else p.muted)
            v.backgroundTintList = android.content.res.ColorStateList.valueOf(
                if (filter == f) (p.accent and 0x00FFFFFF) or 0x26000000 else 0)
        }
    }

    private fun askPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 28 && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (need.isNotEmpty()) ActivityCompat.requestPermissions(this, need.toTypedArray(), 7)
    }

    override fun onResume() { super.onResume(); h.post(tick) }
    override fun onPause() { super.onPause(); h.removeCallbacks(tick) }

    private fun refresh() {
        var list = Manager.all()
        if (filter == 1) list = list.filter { it.active }
        if (filter == 2) list = list.filter { it.state == State.DONE }
        if (filter == 3) list = list.filter { !it.active && it.state != State.DONE }
        if (query.isNotBlank()) list = list.filter { it.name.contains(query, true) || it.url.contains(query, true) }
        list = when (Prefs.sort) {
            1 -> list.sortedBy { it.createdAt }
            2 -> Util.chapterOrder(list.sortedBy { it.createdAt }) { it.name }
            3 -> list.sortedByDescending { it.total }
            else -> list
        }
        adapter.items = list
        val heads = HashMap<String, String>()
        if (Prefs.sort == 2) {
            val eps = Manager.all().mapNotNull { j -> Util.serie(j.name)?.let { it to Util.episode(j.name) } }
                .groupBy({ it.first }, { it.second })
            var last: String? = null
            list.forEach { j ->
                val serie = Util.serie(j.name)
                if (serie != null && serie != last) {
                    val found = eps[serie].orEmpty().filterNotNull().distinct().sorted()
                    val miss = if (found.size > 1 && found.last() - found.first() < 500)
                        (found.first()..found.last()).filter { it !in found } else emptyList()
                    heads[j.id] = "$serie · ${eps[serie]?.size ?: 0} en lista" +
                        if (miss.isEmpty()) "" else " · faltan ${miss.take(8).joinToString()}" + if (miss.size > 8) "…" else ""
                }
                last = serie
            }
        }
        adapter.headers = heads
        val now = list.map { "${it.id}|${it.state}|${it.done}|${it.speed}|${it.name}|${it.error}|${it.savedPath}|${heads[it.id]}|${it.id in adapter.selected}" }
        if (now.map { it.substringBefore('|') } == shown.map { it.substringBefore('|') })
            now.indices.filter { now[it] != shown[it] }.forEach { adapter.notifyItemChanged(it, 0) }
        else adapter.notifyDataSetChanged()
        shown = now
        b.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        b.tvNode.text = "${Prefs.ip}\nHoy: ${Util.size(Prefs.usedToday())}"
        b.tvActive.text = "${Manager.activeCount()} activas"
        b.tvSpeed.text = Util.speed(Manager.totalSpeed())
        b.tvDone.text = "${Manager.all().count { it.state == State.DONE }} listas"
        val p = Theme.cur()
        paintTabs(p)
    }

    private fun confirmDelete(j: Job) {
        dlg().setTitle("Quitar de la lista").setMessage(
            j.name + if (j.state == State.DONE) "\n\nEl archivo descargado NO se borra del teléfono."
                     else "\n\nSe perderá lo descargado a medias.")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Borrar") { _, _ -> Manager.delete(j.id) }.show()
    }

    private fun detail(j: Job) {
        val msg = buildString {
            appendLine("Estado: ${j.state}")
            appendLine("Progreso: ${j.pct / 10}%")
            appendLine("Tamaño: ${Util.size(j.done)} / ${Util.size(j.total)}")
            appendLine("Velocidad: ${Util.speed(j.speed)}")
            appendLine("Nodo: ${j.node} · ${j.threads} conexiones")
            appendLine("Reintentos: ${j.attempts}/${Prefs.retries}")
            if (j.savedPath.isNotEmpty()) appendLine("Guardado: ${j.savedPath}")
            if (j.error.isNotEmpty()) appendLine("Error: ${j.error}")
            appendLine(); appendLine(j.url)
        }
        dlg().setTitle(j.name).setMessage(msg)
            .setPositiveButton("Cerrar", null)
            .setNegativeButton("Compartir") { _, _ -> share(j) }
            .setNeutralButton("Copiar enlace") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("url", j.url)); toast("Enlace copiado")
            }.show()
    }

    private fun share(j: Job) {
        if (j.savedUri.isEmpty()) { toast("Aún no está guardado"); return }
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = Util.mime(j.name)
                putExtra(Intent.EXTRA_STREAM, Uri.parse(j.savedUri))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Compartir"))
        } catch (e: Exception) { toast("No se pudo compartir") }
    }

    private fun open(j: Job) {
        if (j.savedUri.isEmpty()) { toast("Aún no está guardado"); return }
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(j.savedUri), Util.mime(j.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) { toast("No hay app para abrir ese archivo") }
    }

    private fun settings() {
        val v = DialogSettingsBinding.inflate(
            if (Prefs.theme == 4) layoutInflater.cloneInContext(android.view.ContextThemeWrapper(this, R.style.DlgClaro)) else layoutInflater)
        settingsBinding = v
        v.spTheme.adapter = ArrayAdapter(v.root.context, android.R.layout.simple_spinner_dropdown_item, Theme.ALL.map { it.name })
        v.spTheme.setSelection(Prefs.theme.coerceIn(0, Theme.ALL.size - 1))
        v.tvFolder.text = if (Prefs.folderUri.isEmpty()) "Descargas (por defecto)" else Uri.parse(Prefs.folderUri).lastPathSegment ?: "Carpeta elegida"
        v.btnFolder.setOnClickListener { pickFolder.launch(null) }
        v.btnFolderReset.setOnClickListener { Prefs.folderUri = ""; v.tvFolder.text = "Descargas (por defecto)" }
        v.etIp.setText(Prefs.ip)
        v.etCap.setText(Prefs.capKb.toString())
        v.spThreads.adapter = ArrayAdapter(v.root.context, android.R.layout.simple_spinner_dropdown_item, (1..16).map { "$it" })
        v.spThreads.setSelection(Prefs.threads - 1)
        v.spActive.adapter = ArrayAdapter(v.root.context, android.R.layout.simple_spinner_dropdown_item, (1..6).map { "$it" })
        v.spActive.setSelection(Prefs.maxActive - 1)
        v.spRetry.adapter = ArrayAdapter(v.root.context, android.R.layout.simple_spinner_dropdown_item, (0..10).map { "$it" })
        v.spRetry.setSelection(Prefs.retries)
        v.swMd5.isChecked = Prefs.md5; v.swNotif.isChecked = Prefs.notif; v.swInsecure.isChecked = Prefs.insecure
        dlg().setTitle("Ajustes").setView(v.root)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                Prefs.theme = v.spTheme.selectedItemPosition
                val ip = v.etIp.text.toString().trim()
                if (ip.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) Prefs.ip = ip else toast("IP no válida")
                Prefs.threads = v.spThreads.selectedItemPosition + 1
                Prefs.maxActive = v.spActive.selectedItemPosition + 1
                Prefs.retries = v.spRetry.selectedItemPosition
                Prefs.capKb = v.etCap.text.toString().toIntOrNull() ?: 0
                Prefs.md5 = v.swMd5.isChecked; Prefs.notif = v.swNotif.isChecked; Prefs.insecure = v.swInsecure.isChecked
                settingsBinding = null
                applyTheme(); refresh(); toast("Guardado")
            }.show().window?.setLayout(-1, -1)
    }

    private val exportDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { u ->
        if (u != null) try {
            contentResolver.openOutputStream(u)?.use { it.write(Manager.exportText().toByteArray()) }
            toast("Lista exportada")
        } catch (e: Exception) { toast("No pude exportar") }
    }

    private fun dlg() = if (Prefs.theme == 4) MaterialAlertDialogBuilder(this, R.style.DlgClaro)
                        else MaterialAlertDialogBuilder(this)

    private fun clearSelection() { adapter.selected.clear(); paintSelection() }

    private fun paintSelection() {
        val n = adapter.selected.size
        b.btnPauseAll.text = if (n == 0) "Todo" else "($n)"
        b.btnResumeAll.text = if (n == 0) "Todo" else "($n)"
        b.btnClear.text = if (n == 0) "Limpiar" else "Quitar"
        b.btnNew.text = if (n > 0) "Cancelar" else if (b.adder.visibility == View.VISIBLE) "Cerrar" else "Nueva"
        refresh()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
