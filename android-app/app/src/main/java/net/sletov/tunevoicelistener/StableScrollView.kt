package net.sletov.tunevoicelistener

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.widget.ScrollView

/**
 * ScrollView that suppresses the framework's "reveal the focused descendant"
 * scrolling for descendants at least as tall as the viewport.
 *
 * The transcript TextView is textIsSelectable, hence focusable. Whenever it
 * holds focus (the user tapped the log, selection, …) ScrollView's
 * requestChildFocus()/onSizeChanged() try to scroll the focused child's full
 * rect into view. For a child taller than the viewport that rect starts at
 * content y=0, so scrollY snaps to 0 — the log jumps while the reader is
 * somewhere in it. MainActivity additionally clears the transcript's
 * revealOnFocusHint; these overrides backstop the paths that ignore the hint
 * (deferred mChildToScrollTo reveal, onSizeChanged). Smaller focused views
 * keep the normal behavior.
 */
class StableScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ScrollView(context, attrs) {

    override fun requestChildFocus(child: View?, focused: View?) {
        // revealOnFocusHint (getter/setter) only exists on API 26+ (minSdk 24);
        // on older releases the reveal-scroll paths it guards do not exist.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            focused != null && focused.revealOnFocusHint && focused.height >= height
        ) {
            // Temporarily clear the hint so super() does its focus
            // bookkeeping without starting a reveal scroll.
            focused.revealOnFocusHint = false
            try {
                super.requestChildFocus(child, focused)
            } finally {
                focused.revealOnFocusHint = true
            }
            return
        }
        super.requestChildFocus(child, focused)
    }

    override fun scrollToDescendant(child: View) {
        // Covers the deferred reveal (mChildToScrollTo consumed in onLayout).
        if (child.height < height) super.scrollToDescendant(child)
    }
}
