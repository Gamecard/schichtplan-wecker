package de.schichtwecker.app

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import de.schichtwecker.app.databinding.ItemAlarmMonthHeaderBinding
import de.schichtwecker.app.databinding.ItemAlarmRowBinding
import de.schichtwecker.app.uniffi.AlarmListItem
import de.schichtwecker.app.uniffi.AlarmMonthGroup

/**
 * Speicherschonender RecyclerView-Adapter für „Alle Wecker“ (nach Monaten gruppiert, auf-/zuklappbar).
 * Merkt sich geöffnete Monate (`expandedMonths`), damit beim Löschen eines Weckers die Ansicht stabil bleibt.
 */
class AllAlarmsAdapter(
    private val onDeleteAlarm: (AlarmListItem) -> Unit,
    private val onOpenDay: (AlarmListItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class Row {
        data class Header(val monthKey: String, val title: String, val count: UInt, val expanded: Boolean) : Row()
        data class Alarm(val item: AlarmListItem, val deleteDesc: String) : Row()
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ALARM = 1
    }

    private var groups: List<AlarmMonthGroup> = emptyList()
    private var deleteContentDesc: String = ""
    private val expandedMonths = LinkedHashSet<String>()
    private var initializedExpansion = false
    private val flatRows = ArrayList<Row>()

    @SuppressLint("NotifyDataSetChanged")
    fun submit(newGroups: List<AlarmMonthGroup>, deleteDesc: String) {
        groups = newGroups
        deleteContentDesc = deleteDesc
        if (!initializedExpansion) {
            expandedMonths.clear()
            newGroups.firstOrNull()?.let { expandedMonths.add(it.monthKey) }
            initializedExpansion = true
        }
        rebuildFlatRows()
        notifyDataSetChanged()
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun toggleMonth(monthKey: String) {
        if (!expandedMonths.remove(monthKey)) {
            expandedMonths.add(monthKey)
        }
        rebuildFlatRows()
        notifyDataSetChanged()
    }

    private fun rebuildFlatRows() {
        flatRows.clear()
        for (g in groups) {
            val isOpen = g.monthKey in expandedMonths
            flatRows.add(Row.Header(g.monthKey, g.monthTitle, g.count, isOpen))
            if (isOpen) {
                for (item in g.items) {
                    flatRows.add(Row.Alarm(item, deleteContentDesc))
                }
            }
        }
    }

    override fun getItemViewType(position: Int): Int = when (flatRows[position]) {
        is Row.Header -> TYPE_HEADER
        is Row.Alarm -> TYPE_ALARM
    }

    override fun getItemCount(): Int = flatRows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderVH(ItemAlarmMonthHeaderBinding.inflate(inflater, parent, false))
        } else {
            AlarmVH(ItemAlarmRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = flatRows[position]) {
            is Row.Header -> (holder as HeaderVH).bind(row)
            is Row.Alarm -> (holder as AlarmVH).bind(row)
        }
    }

    private inner class HeaderVH(
        private val binding: ItemAlarmMonthHeaderBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        @SuppressLint("SetTextI18n")
        fun bind(row: Row.Header) {
            binding.itemMonthTitle.text = "${row.title} · ${row.count}"
            binding.itemMonthChevron.text = if (row.expanded) "▾" else "▸"
            binding.root.setOnClickListener { toggleMonth(row.monthKey) }
        }
    }

    private inner class AlarmVH(
        private val binding: ItemAlarmRowBinding
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: Row.Alarm) {
            val a = row.item
            binding.itemAlarmDay.text = a.dayLabel
            binding.itemAlarmTime.text = a.timeText
            binding.itemAlarmName.text = a.displayName
            binding.btnItemAlarmDelete.contentDescription = row.deleteDesc
            binding.btnItemAlarmDelete.setOnClickListener { onDeleteAlarm(a) }
            binding.root.setOnClickListener { onOpenDay(a) }
        }
    }
}
