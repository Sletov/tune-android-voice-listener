package net.sletov.gigaamvoicerelay

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.TextView

/**
 * Adapter for the configured-sources / configured-servers lists in Settings.
 * Each row shows the entry text and a trash icon: tapping the row calls
 * [onRowClick] (edit), tapping the trash icon calls [onDelete] with the row
 * position (remove).
 *
 * The click handling lives on the row view itself (set in [getView]) instead
 * of a ListView item-click listener: a ListView does not deliver item clicks
 * for rows that contain a clickable child (the trash button), so the row root
 * is made clickable here.
 *
 * [items] is held by reference, so the adapter sees additions/removals made to
 * the underlying list; callers must invoke [notifyDataSetChanged] after any
 * structural change so every recycled row re-binds its listeners to the
 * current position.
 */
class ConfigItemAdapter<T>(
    private val context: Context,
    private val items: List<T>,
    private val toDisplay: (T) -> String,
    private val onRowClick: (Int) -> Unit,
    private val onDelete: (Int) -> Unit
) : BaseAdapter() {

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): T = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val view = convertView
            ?: LayoutInflater.from(context).inflate(R.layout.item_config, parent, false)
        val text = view.findViewById<TextView>(R.id.itemText)
        val deleteBtn = view.findViewById<ImageButton>(R.id.itemDeleteBtn)
        text.text = toDisplay(items[position])
        // Re-bound on every getView so recycled rows capture the current
        // position in their listeners.
        view.setOnClickListener { onRowClick(position) }
        deleteBtn.setOnClickListener { onDelete(position) }
        return view
    }
}
