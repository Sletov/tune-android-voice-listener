package net.sletov.tunevoicelistener

import android.content.Context
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * A settings label row: the title text on the left and a small "?" help icon
 * on the right. Tapping the icon opens a dialog with the help text.
 *
 * This replaces the old always-visible hint paragraphs that used to sit below
 * each field: the screen stays compact, and the explanation is one tap away.
 *
 * XML usage:
 * {{{
 *     <net.sletov.tunevoicelistener.HelpLabel
 *         android:layout_width="match_parent"
 *         android:layout_height="wrap_content"
 *         app:labelText="Stop callback port"
 *         app:labelBold="true"
 *         app:helpText="Port on which ..." />
 * }}}
 */
class HelpLabel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val labelView: TextView
    private val helpBtn: ImageButton
    private var helpText: String = ""
    private var helpTitle: String = ""

    init {
        orientation = HORIZONTAL
        LayoutInflater.from(context).inflate(R.layout.view_help_label, this, true)
        labelView = findViewById(R.id.helpLabelText)
        helpBtn = findViewById(R.id.helpLabelBtn)

        val a = context.obtainStyledAttributes(attrs, R.styleable.HelpLabel)
        val labelText = a.getString(R.styleable.HelpLabel_labelText) ?: ""
        helpText = a.getString(R.styleable.HelpLabel_helpText) ?: ""
        helpTitle = a.getString(R.styleable.HelpLabel_helpTitle) ?: labelText
        val bold = a.getBoolean(R.styleable.HelpLabel_labelBold, false)
        a.recycle()

        labelView.text = labelText
        if (bold) labelView.setTypeface(labelView.typeface, Typeface.BOLD)

        helpBtn.setOnClickListener { showHelp() }
        // No help text configured: hide the icon entirely.
        helpBtn.visibility = if (helpText.isBlank()) GONE else VISIBLE
    }

    /** Shows the help text in a dialog (title = field/section name). */
    private fun showHelp() {
        AlertDialog.Builder(context)
            .setTitle(helpTitle)
            .setMessage(helpText)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Updates the label title at runtime. */
    fun setLabelText(text: CharSequence) {
        labelView.text = text
    }

    /** Updates the help text (and re-shows the icon if it was hidden). */
    fun setHelpText(text: CharSequence) {
        helpText = text.toString()
        helpTitle = labelView.text.toString()
        helpBtn.visibility = if (helpText.isBlank()) GONE else VISIBLE
    }
}
