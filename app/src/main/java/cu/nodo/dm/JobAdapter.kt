package cu.nodo.dm

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemJobBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, pos: Int) {
        val j = items[pos]
        val b = h.b
        b.tvName.text = j.name
        b.tvState.text = when (j.state) {
            State.PROBE -> "SONDEANDO"; State.DOWNLOAD -> "BAJANDO"
            State.PAUSED -> "EN PAUSA"; State.DONE -> "LISTO"
            State.ERROR -> "ERROR"; State.CANCELLED -> "CANCELADO"
        }
        b.tvState.setTextColor(
            when (j.state) {
                State.DONE -> 0xFF22C55E.toInt(); State.ERROR -> 0xFFEF4444.toInt()
                State.PAUSED -> 0xFFF59E0B.toInt(); else -> 0xFF3B82F6.toInt()
            }
        )
        b.tvSize.text = Util.size(j.done) + " / " + Util.size(j.total)
        b.pb.progress = j.pct
        b.tvMeta.text = when {
            j.state == State.ERROR -> j.error
            j.state == State.DONE -> j.savedPath.ifEmpty { "Guardado" }
            j.active -> "${j.pct / 10}% · ${Util.speed(j.speed)} · ETA ${Util.dur(j.eta)} · ${j.threads} hilos · ${j.node}"
            else -> "${j.pct / 10}% · ${j.node}"
        }

        when {
            j.active -> { b.btnA.visibility = View.VISIBLE; b.btnA.text = "Pausar"; b.btnA.setOnClickListener { onPause(j) } }
            j.state == State.PAUSED || j.state == State.ERROR || j.state == State.CANCELLED -> {
                b.btnA.visibility = View.VISIBLE; b.btnA.text = "Reanudar"; b.btnA.setOnClickListener { onResume(j) }
            }
            j.state == State.DONE -> { b.btnA.visibility = View.VISIBLE; b.btnA.text = "Abrir"; b.btnA.setOnClickListener { onOpen(j) } }
        }
        b.btnB.text = "Borrar"
        b.btnB.setOnClickListener { onDelete(j) }
        b.btnC.text = "Detalle"
        b.btnC.setOnClickListener { onDetail(j) }
        b.root.setOnClickListener { onDetail(j) }
    }
}
