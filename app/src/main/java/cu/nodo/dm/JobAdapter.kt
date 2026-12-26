package cu.nodo.dm

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import cu.nodo.dm.databinding.ItemJobBinding

class JobAdapter(
    private val onPause: (Job) -> Unit,
    private val onResume: (Job) -> Unit,
    private val onDelete: (Job) -> Unit,
    private val onDetail: (Job) -> Unit,
    private val onOpen: (Job) -> Unit
) : RecyclerView.Adapter<JobAdapter.VH>() {

    var items: List<Job> = emptyList()
    var headers: Map<String, String> = emptyMap()
    val selected = HashSet<String>()
    var onSelect: () -> Unit = {}
    var onNewLink: (Job) -> Unit = {}

    private fun toggle(id: String) { if (!selected.remove(id)) selected.add(id); onSelect() }
    inner class VH(val b: ItemJobBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(p: ViewGroup, t: Int) =
        VH(ItemJobBinding.inflate(LayoutInflater.from(p.context), p, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, pos: Int) {
        val j = items[pos]; val b = h.b; val p = Theme.cur()
        b.root.background = Theme.card(b.root, p)
        b.tvName.setTextColor(p.text)
        b.tvName.text = j.name
        b.tvIcon.background = Theme.bar(b.tvIcon, p.line, 12f)
        val icon = when (Util.mime(j.name).substringBefore('/')) {
            "video" -> R.drawable.ic_play; "audio" -> R.drawable.ic_music
            "image" -> R.drawable.ic_image; else -> R.drawable.ic_file
        }
        b.tvIcon.text = ""
        b.tvIcon.foreground = androidx.core.content.ContextCompat.getDrawable(b.root.context, icon)
        b.tvIcon.foregroundGravity = android.view.Gravity.CENTER
        b.tvIcon.foregroundTintList = android.content.res.ColorStateList.valueOf(p.accent)
        b.tvSerie.visibility = if (headers[j.id] == null) View.GONE else View.VISIBLE
        b.tvSerie.text = headers[j.id] ?: ""
        b.tvSerie.setTextColor(p.accent)
        b.root.foreground = if (j.id in selected)
            android.graphics.drawable.ColorDrawable((p.accent and 0x00FFFFFF) or 0x40000000) else null
        b.tvSize.setTextColor(p.muted); b.tvMeta.setTextColor(p.muted)
        b.track.background = Theme.bar(b.track, p.line)
        b.tvState.text = when (j.state) {
            State.QUEUED -> "EN COLA"; State.PROBE -> "SONDEANDO"; State.DOWNLOAD -> "BAJANDO"
            State.PAUSED -> "EN PAUSA"; State.DONE -> "LISTO"; State.ERROR -> "ERROR"; State.CANCELLED -> "CANCELADO"
        }
        b.tvState.setTextColor(when (j.state) {
            State.DONE -> p.ok; State.ERROR -> p.err; State.PAUSED -> p.warn; else -> p.accent
        })
        b.tvSize.text = Util.size(j.done) + " / " + Util.size(j.total)
        val color = when (j.state) { State.ERROR -> p.err; State.DONE -> p.ok; State.PAUSED -> p.warn; else -> p.accent }
        b.bar.background = Theme.bar(b.bar, color)
        b.track.post {
            val w = b.track.width
            val lp = b.bar.layoutParams as FrameLayout.LayoutParams
            lp.width = (w * j.pct / 1000f).toInt().coerceAtLeast(if (j.pct > 0) 2 else 0)
            b.bar.layoutParams = lp
        }
        b.tvMeta.text = when {
            j.state == State.ERROR -> j.error
            j.state == State.DONE -> j.savedPath.ifEmpty { "Guardado" }
            j.active -> "${j.pct / 10}% · ${Util.speed(j.speed)} · ETA ${Util.dur(j.eta)} · ${j.threads} hilos"
            else -> "${j.pct / 10}% · ${j.node}"
        }
        when {
            j.active || j.state == State.QUEUED -> { b.btnA.text = "Pausar"; b.btnA.setOnClickListener { onPause(j) } }
            j.state == State.DONE -> { b.btnA.text = "Abrir"; b.btnA.setOnClickListener { onOpen(j) } }
            else -> { b.btnA.text = "Reanudar"; b.btnA.setOnClickListener { onResume(j) } }
        }
        Theme.tint(b.btnA, p.accent); Theme.tint(b.btnB, p.err); Theme.tint(b.btnC, p.muted)
        b.btnB.setOnClickListener { onDelete(j) }
        b.btnB.visibility = View.GONE
        b.btnC.text = "⋮"
        b.btnC.textSize = 20f
        b.btnC.setOnClickListener { v ->
            android.widget.PopupMenu(v.context, v).apply {
                menu.add("Detalle y compartir").setOnMenuItemClickListener { onDetail(j); true }
                if (j.state != State.DONE && !j.active) menu.add("Poner primero").setOnMenuItemClickListener { Manager.first(j.id); true }
                if (j.state != State.DONE && !j.active) menu.add("Cambiar enlace").setOnMenuItemClickListener { onNewLink(j); true }
                menu.add("Borrar").setOnMenuItemClickListener { onDelete(j); true }
                show()
            }
        }
        b.root.setOnClickListener { if (selected.isEmpty()) onDetail(j) else toggle(j.id) }
        b.root.setOnLongClickListener { toggle(j.id); true }
    }
}
