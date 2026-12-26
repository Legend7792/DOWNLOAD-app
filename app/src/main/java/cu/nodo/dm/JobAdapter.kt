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
        b.tvIcon.text = when (Util.mime(j.name).substringBefore('/')) {
            "video" -> "🎬"; "audio" -> "🎵"; "image" -> "🖼"; else -> "📄"
        }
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
                menu.add("Borrar").setOnMenuItemClickListener { onDelete(j); true }
                show()
            }
        }
        b.root.setOnClickListener { onDetail(j) }
    }
}
