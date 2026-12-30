package net.sletov.tunevoicelistener

import android.content.Context
import android.graphics.Paint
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
 * When [onToggle] is provided (audio sources only), the row also shows a
 * power icon: tapping it calls [onToggle] with the row position to
 * activate / deactivate the entry without removing it. [isItemEnabled] tells
 * whether an entry is active; deactivated entries are rendered faded with a
 * strikethrough. Without [onToggle] (text servers) the power icon stays
 * hidden and every entry is treated as active.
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
    private val onDelete: (Int) -> Unit,
    private val onToggle: ((Int) -> Unit)? = null,
    private val isItemEnabled: (T) -> Boolean = { true }
) : BaseAdapter() {

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): T = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val view = convertView
            ?: LayoutInflater.from(context).inflate(R.layout.item_config, parent, false)
        val text = view.findViewById<TextView>(R.id.itemText)
        val toggleBtn = view.findViewById<ImageButton>(R.id.itemToggleBtn)
        val deleteBtn = view.findViewById<ImageButton>(R.id.itemDeleteBtn)
        val item = items[position]
        text.text = toDisplay(item)
        // Deactivated entries are rendered faded + struck through so they are
        // visibly distinct from the active ones at a glance.
        val enabled = isItemEnabled(item)
        text.alpha = if (enabled) 1f else 0.4f
        text.paintFlags = if (enabled) {
            text.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        } else {
            text.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        }
        // Power icon only for lists that support deactivation (audio
        // sources); hidden for the plain lists (text servers).
        if (onToggle == null) {
            toggleBtn.visibility = View.GONE
        } else {
            toggleBtn.visibility = View.VISIBLE
            toggleBtn.alpha = if (enabled) 1f else 0.4f
            toggleBtn.contentDescription = context.getString(
                if (enabled) R.string.deactivate_item else R.string.activate_item
            )
            toggleBtn.setOnClickListener { onToggle(position) }
        }
        // Re-bound on every getView so recycled rows capture the current
        // position in their listeners.
        view.setOnClickListener { onRowClick(position) }
        deleteBtn.setOnClickListener { onDelete(position) }
        return view
    }
}
