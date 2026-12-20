package com.dhiye.paperfiles.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.dhiye.paperfiles.R

/**
 * Opened from the page indicator: First / −10 / +10 / Last, a page number field and, when the
 * list is sorted by name, a grid of the initials that occur in the folder.
 *
 * Built on AlertDialog like every other dialog (Boox restyles those). Nothing scrolls: if there
 * are more initials than cells, the last cell pages the grid. Tapping anything closes the
 * dialog first and then turns the list, so the screen refreshes once.
 */
object JumpDialog {

    private const val COLUMNS = 6
    private const val MAX_ROWS = 5
    private const val STEP = 10

    /**
     * [page] is 0-based; [initials] is null when the list is not sorted by name.
     * [onPage] gets the 0-based target page, already clamped.
     */
    fun show(
        context: Context,
        page: Int,
        pageCount: Int,
        rowsPerPage: Int,
        initials: List<JumpIndex.Entry>?,
        onPage: (Int) -> Unit,
    ) {
        val dp = context.resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(pad, pad / 2, pad, 0)
        }
        lateinit var dialog: AlertDialog
        val go = { target: Int ->
            dialog.dismiss()
            onPage(target.coerceIn(0, pageCount - 1))
        }

        val quick = row(context)
        quick.addView(cell(context, context.getString(R.string.jump_first)) { go(0) })
        if (pageCount > STEP) {
            quick.addView(cell(context, context.getString(R.string.jump_back, STEP)) { go(page - STEP) })
            quick.addView(cell(context, context.getString(R.string.jump_forward, STEP)) { go(page + STEP) })
        }
        quick.addView(cell(context, context.getString(R.string.jump_last)) { go(pageCount - 1) })
        root.addView(quick)

        val input = EditText(context).apply {
            setSingleLine(true)
            textSize = 18f
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_GO
            hint = context.getString(R.string.jump_hint, 1, pageCount)
        }
        val typed = { JumpIndex.parsePage(input.text.toString(), pageCount)?.let(go) }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) typed()
            action == EditorInfo.IME_ACTION_GO
        }
        val wide = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        root.addView(input, wide.apply { topMargin = (8 * dp).toInt() })

        if (initials != null && initials.size > 1) {
            addGrid(context, root, initials) { index -> go(JumpIndex.pageOf(index, rowsPerPage)) }
        }

        dialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.jump_title, page + 1, pageCount))
            .setView(root)
            .setPositiveButton(R.string.jump_go) { _, _ -> typed() }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        // The keyboard would cover the grid; it opens when the number field is tapped.
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog.show()
    }

    /** The initials grid. Rows fit the screen height; extra initials are paged by the last cell. */
    private fun addGrid(
        context: Context,
        root: LinearLayout,
        initials: List<JumpIndex.Entry>,
        onIndex: (Int) -> Unit,
    ) {
        // Room left for the grid after title, quick row, number field and buttons (about 340dp).
        val fit = ((context.resources.configuration.screenHeightDp - 340) / 52).coerceIn(2, MAX_ROWS)
        val capacity = COLUMNS * fit
        val perPage = if (initials.size <= capacity) capacity else capacity - 1
        val gridPages = (initials.size + perPage - 1) / perPage
        val rows = minOf(fit, (initials.size + COLUMNS - 1) / COLUMNS)
        val cells = ArrayList<TextView>()
        repeat(rows) {
            val r = row(context)
            repeat(COLUMNS) { cells += cell(context, "") {}.also { r.addView(it) } }
            root.addView(r)
        }
        lateinit var fill: (Int) -> Unit
        fill = { gridPage ->
            val from = gridPage * perPage
            for ((i, c) in cells.withIndex()) {
                val entry = if (i < perPage) initials.getOrNull(from + i) else null
                when {
                    entry != null -> {
                        c.text = entry.label
                        c.setOnClickListener { onIndex(entry.index) }
                        c.visibility = View.VISIBLE
                    }
                    gridPages > 1 && i == cells.size - 1 -> {
                        c.text = context.getString(R.string.jump_more_initials)
                        c.setOnClickListener { fill((gridPage + 1) % gridPages) }
                        c.visibility = View.VISIBLE
                    }
                    // INVISIBLE keeps the grid's size, so paging redraws only the cells.
                    else -> c.visibility = View.INVISIBLE
                }
            }
        }
        fill(0)
    }

    private fun row(context: Context) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        val m = (4 * context.resources.displayMetrics.density).toInt()
        setPaddingRelative(0, m, 0, 0)
    }

    /** A flat ink-framed button at least 48dp high; no ripple, no pressed state. */
    private fun cell(context: Context, text: String, onClick: () -> Unit): TextView {
        val dp = context.resources.displayMetrics.density
        return TextView(context).apply {
            this.text = text
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.getColor(R.color.ink))
            setBackgroundResource(R.drawable.button_frame)
            gravity = Gravity.CENTER
            minHeight = (48 * dp).toInt()
            maxLines = 1
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (2 * dp).toInt()
                marginEnd = (2 * dp).toInt()
            }
        }
    }
}
