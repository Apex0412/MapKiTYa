package com.municipal.routing.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.municipal.routing.R
import com.municipal.routing.util.TractorColors

/**
 * RecyclerView adapter showing tractor legend and handling interactions.
 */
class LegendAdapter(
    private val onToggle: (LegendItem) -> Unit,
    private val onColorPick: (LegendItem) -> Unit
) : RecyclerView.Adapter<LegendAdapter.LegendViewHolder>() {

    private val items = mutableListOf<LegendItem>()

    fun submitList(data: List<LegendItem>) {
        items.clear()
        items.addAll(data)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LegendViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_legend, parent, false)
        return LegendViewHolder(view)
    }

    override fun onBindViewHolder(holder: LegendViewHolder, position: Int) {
        val item = items[position]
        holder.bind(item)
        holder.itemView.setOnClickListener {
            onToggle(item)
        }
        holder.itemView.setOnLongClickListener {
            onColorPick(item)
            true
        }
    }

    override fun getItemCount(): Int = items.size

    class LegendViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val colorView: View = itemView.findViewById(R.id.colorSwatch)
        private val title: TextView = itemView.findViewById(R.id.titleText)
        private val subtitle: TextView = itemView.findViewById(R.id.subtitleText)

        fun bind(item: LegendItem) {
            colorView.setBackgroundColor(TractorColors.parse(item.color))
            title.text = "🚜${item.id} Трактор ${item.id}"
            val visibleMark = if (item.visible) "показан" else "скрыт"
            subtitle.text = String.format("%.1f км — %d линий — %s", item.distance, item.lines, visibleMark)
            colorView.alpha = if (item.visible) 1f else 0.3f
            itemView.alpha = if (item.visible) 1f else 0.5f
        }
    }
}

/** Represents a single legend row. */
data class LegendItem(
    val id: Int,
    var color: String,
    var distance: Double,
    var lines: Int,
    var visible: Boolean = true
)
