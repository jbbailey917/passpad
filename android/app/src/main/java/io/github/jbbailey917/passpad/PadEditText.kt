package io.github.jbbailey917.passpad

import android.content.Context
import android.text.InputFilter
import android.util.AttributeSet
import android.widget.EditText

class PadEditText(context: Context, attrs: AttributeSet?) : EditText(context, attrs) {
    init {
        // Browsers never keep \r, so neither do we, or positions would stop matching.
        filters = arrayOf(InputFilter { s, a, b, _, _, _ ->
            val t = s.subSequence(a, b)
            if ('\r' in t) t.toString().replace("\r\n", "\n").replace('\r', '\n') else null
        })
    }

    override fun onTextContextMenuItem(id: Int) =
        super.onTextContextMenuItem(if (id == android.R.id.paste) android.R.id.pasteAsPlainText else id)

    /** Apply someone else's edit without moving this phone's cursor off its spot. */
    fun splice(e: Edit) {
        fun move(x: Int) = if (x <= e.p) x else if (x >= e.p + e.d) x + e.i.length - e.d else e.p + e.i.length
        val a = move(selectionStart.coerceAtLeast(0))
        val b = move(selectionEnd.coerceAtLeast(0))
        editableText.replace(e.p, e.p + e.d, e.i)
        setSelection(a.coerceAtMost(length()), b.coerceAtMost(length()))
    }
}
