package com.dhiye.paperfiles.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.SparseArray
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.dhiye.paperfiles.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * One page of search results, painted straight onto the canvas like [UsageListView]: the name on
 * the first line and the folder it is in on the second, because many books share a name.
 * No child views and no scrolling, so a page turn is one invalidate and one onDraw.
 */
class SearchListView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    class Row(val name: String, val folder: String, val icon: Int)

    interface Listener {
        fun onRowClick(index: Int)
        fun onPageChanged(page: Int, pageCount: Int)
    }

    var listener: Listener? = null

    var textSizeLevel = 0
        set(value) {
            field = value.coerceIn(0, 2)
            applyTextSizes()
            relayout()
        }

    var emptyMessage: CharSequence? = null
        set(value) {
            field = value
            emptyLayout = null
            invalidate()
        }

    var page = 0
        private set
    val pageCount: Int
        get() = max(1, ceil(rows.size / rowsPerPage.toDouble()).toInt())
    private var rowsPerPage = 1

    private var rows: List<Row> = emptyList()
    private var hasRows = false
    private var rowHeight = 0f

    private val ink = context.getColor(R.color.ink)
    private val paper = context.getColor(R.color.paper)
    private val density = resources.displayMetrics.density
    private val rowPadding = resources.getDimension(R.dimen.row_padding)
    private val iconSize = resources.getDimensionPixelSize(R.dimen.icon_size)
    private val ruleHeight = max(1f, resources.getDimension(R.dimen.row_rule))
    private val minRow = 64 * density
    private val vPad = 8 * density
    private val lineGap = 4 * density

    // Pre-allocated: onDraw must not allocate on a slow CPU.
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val folderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint()
    private val fm = Paint.FontMetrics()
    private var nameAscent = 0f
    private var nameLine = 0f
    private var folderAscent = 0f
    private var folderLine = 0f
    private val icons = SparseArray<Drawable>()
    private var emptyLayout: StaticLayout? = null

    // Text is ellipsized once per page, not on every redraw.
    private var cacheValid = false
    private var cachedNames = arrayOfNulls<String>(0)
    private var cachedFolders = arrayOfNulls<String>(0)

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val index = indexAt(e.y)
            if (index >= 0) {
                performClick()
                listener?.onRowClick(index)
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val forward = if (abs(velocityX) > abs(velocityY)) {
                if (layoutDirection == LAYOUT_DIRECTION_RTL) velocityX > 0 else velocityX < 0
            } else {
                velocityY < 0
            }
            if (forward) nextPage() else prevPage()
            return true
        }
    })

    init {
        isFocusable = true // hardware page keys reach the activity
        // Hold focus from the start. Otherwise Android swallows the first page-key press just
        // to leave touch mode and hand focus to some view, and the first page turn is lost.
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false // a focus tint would be a grey smear on e-ink
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = ink
        namePaint.color = ink
        folderPaint.color = ink
        applyTextSizes()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    fun setRows(rows: List<Row>, page: Int = 0) {
        this.rows = rows
        this.page = page
        cacheValid = false
        emptyLayout = null
        if (hasRows) {
            this.page = page.coerceIn(0, pageCount - 1)
            listener?.onPageChanged(this.page, pageCount)
        }
        invalidate()
    }

    fun nextPage() = goToPage(page + 1)

    fun prevPage() = goToPage(page - 1)

    private fun goToPage(target: Int) {
        val p = target.coerceIn(0, pageCount - 1)
        if (p == page) return
        page = p
        cacheValid = false
        listener?.onPageChanged(page, pageCount)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        emptyLayout = null
        relayout()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event) || super.onTouchEvent(event)

    override fun performClick(): Boolean = super.performClick()

    private fun applyTextSizes() {
        val scale = when (textSizeLevel) { 1 -> 1.2f; 2 -> 1.4f; else -> 1f }
        namePaint.textSize = sp(18f) * scale
        folderPaint.textSize = sp(16f) * scale
        namePaint.getFontMetrics(fm)
        nameAscent = fm.ascent
        nameLine = fm.descent - fm.ascent
        folderPaint.getFontMetrics(fm)
        folderAscent = fm.ascent
        folderLine = fm.descent - fm.ascent
        emptyLayout = null
        cacheValid = false
    }

    /** Recomputes rows per page, keeping the first row of the current page on screen. */
    private fun relayout() {
        if (height <= 0) return
        val first = if (hasRows) page * rowsPerPage else 0
        rowsPerPage = max(1, (height / max(minRow, nameLine + lineGap + folderLine + 2 * vPad)).toInt())
        rowHeight = height.toFloat() / rowsPerPage // stretch rows so there is never a half row
        page = (first / rowsPerPage).coerceIn(0, pageCount - 1)
        hasRows = true
        cacheValid = false
        listener?.onPageChanged(page, pageCount)
        invalidate()
    }

    private fun indexAt(y: Float): Int {
        if (!hasRows || y < 0) return -1
        val row = (y / rowHeight).toInt()
        if (row >= rowsPerPage) return -1
        val index = page * rowsPerPage + row
        return if (index < rows.size) index else -1
    }

    private val textStart get() = rowPadding + iconSize + rowPadding
    private val textWidth get() = max(0f, width - textStart - rowPadding)

    private fun buildCache() {
        if (cachedNames.size != rowsPerPage) {
            cachedNames = arrayOfNulls(rowsPerPage)
            cachedFolders = arrayOfNulls(rowsPerPage)
        }
        val w = textWidth
        for (i in 0 until rowsPerPage) {
            val row = rows.getOrNull(page * rowsPerPage + i)
            // Middle keeps the extension visible; for the folder the nearest part matters most.
            cachedNames[i] = row?.let { TextUtils.ellipsize(it.name, namePaint, w, TextUtils.TruncateAt.MIDDLE).toString() }
            cachedFolders[i] = row?.let { TextUtils.ellipsize(it.folder, folderPaint, w, TextUtils.TruncateAt.START).toString() }
        }
        cacheValid = true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(paper)
        if (!hasRows) return
        if (rows.isEmpty()) return drawEmpty(canvas)
        if (!cacheValid) buildCache()
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val w = width.toFloat()
        namePaint.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        folderPaint.textAlign = namePaint.textAlign
        val startX = if (rtl) w - textStart else textStart
        val blockTop = (rowHeight - (nameLine + lineGap + folderLine)) / 2f

        for (i in 0 until rowsPerPage) {
            val index = page * rowsPerPage + i
            if (index >= rows.size) break
            val row = rows[index]
            val top = i * rowHeight
            drawIcon(canvas, row.icon, (top + (rowHeight - iconSize) / 2f).toInt(), rtl)
            canvas.drawText(cachedNames[i] ?: row.name, startX, top + blockTop - nameAscent, namePaint)
            val folderBase = top + blockTop + nameLine + lineGap - folderAscent
            canvas.drawText(cachedFolders[i] ?: row.folder, startX, folderBase, folderPaint)
            if (i < rowsPerPage - 1) canvas.drawRect(0f, top + rowHeight - ruleHeight, w, top + rowHeight, fillPaint)
        }
    }

    private fun drawIcon(canvas: Canvas, id: Int, top: Int, rtl: Boolean) {
        val d = icons[id] ?: context.getDrawable(id)!!.mutate().also { icons.put(id, it) }
        val left = if (rtl) (width - rowPadding - iconSize).toInt() else rowPadding.toInt()
        d.setBounds(left, top, left + iconSize, top + iconSize)
        d.setTint(ink)
        d.draw(canvas)
    }

    private fun drawEmpty(canvas: Canvas) {
        val message = emptyMessage ?: return
        val avail = (width - 2 * rowPadding).toInt()
        if (avail <= 0) return
        namePaint.textAlign = Paint.Align.LEFT // StaticLayout does its own alignment
        val layout = emptyLayout ?: StaticLayout.Builder.obtain(message, 0, message.length, namePaint, avail)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
            .also { emptyLayout = it }
        canvas.save()
        canvas.translate(rowPadding, (height - layout.height) / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun sp(value: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}
