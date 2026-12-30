package net.sletov.tunevoicelistener

import android.content.Context
import android.util.AttributeSet
import android.widget.ListView

/**
 * ListView that expands to the full height of all its items when measured
 * with an UNSPECIFIED height — the mode a ScrollView passes to a
 * wrap_content child. The platform ListView only measures a single row in
 * that mode, so inside a ScrollView the rest of the list is clipped and
 * unreachable. Re-measuring with AT_MOST and a huge size makes the list
 * measure every row, so its height equals the height of its content.
 */
class WrapContentListView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ListView(context, attrs, defStyleAttr) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val heightSpec =
            if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(Integer.MAX_VALUE shr 2, MeasureSpec.AT_MOST)
            } else {
                heightMeasureSpec
            }
        super.onMeasure(widthMeasureSpec, heightSpec)
    }
}
