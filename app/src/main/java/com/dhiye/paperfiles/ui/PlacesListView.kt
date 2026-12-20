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
import kotlin.math.max

/**
 * The Places list, painted straight onto the canvas like [UsageListView]: section headers
 * ("Bookmarks", "Recent"), two-line entries (name, then the parent folder shortened from the
 * start so its end stays visible) and plain note rows. No child views, no scrolling: a page turn
 * is one invalidate and one onDraw.
 *
 * Pages are not all the same length: a header is never left alone at the bottom of a page, it
 * moves to the next page with its first entry.
 */
class PlacesListView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    enum class Kind { HEADER, ENTRY, NOTE }

    /** [missing] entries are drawn struck out; [detail] is the second line of an entry. */
    class Row(val kind: Kind, val title: String, val detail: String?, val icon: Int, val missing: Boolean = false)

    interface Listener {
        fun onRowClick(index: Int)
        fun onRowLongClick(index: Int)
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
    val pageCount: Int get() = starts.size
    private var rowsPerPage = 1
    private var starts = intArrayOf(0) // index of the first row of each page

    private var rows: List<Row> = emptyList()
    private var hasRows = false
    private var rowHeight = 0f

    private val ink = context.getColor(R.color.ink)
    private val paper = context.getColor(R.color.paper)
    private val density = resources.displayMetrics.density
    private val rowPadding = resources.getDimension(R.dimen.row_padding)
    private val iconSize = resources.getDimensionPixelSize(R.dimen.icon_size)
    private val ruleHeight = max(1f, resources.getDimension(R.dimen.row_rule))
    private val headerRule = max(1f, resources.getDimension(R.dimen.rule))
    private val minRow = 64 * density
    private val vPad = 8 * density
    private val lineGap = 2 * density

    // Pre-allocated: onDraw must not allocate on a slow CPU.
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val missingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.STRIKE_THRU_TEXT_FLAG)
    private val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint()
    private val fm = Paint.FontMetrics()
    private var nameAscent = 0f
    private var nameLine = 0f
    private var detailAscent = 0f
    private var detailLine = 0f
    private var headerAscent = 0f
    private var headerLine = 0f
    private val icons = SparseArray<Drawable>()
    private var emptyLayout: StaticLayout? = null

    // Text is measured and ellipsized once per page, not on every redraw.
    private var cacheValid = false
    private var cachedTitles = arrayOfNulls<String>(0)
    private var cachedDetails = arrayOfNulls<String>(0)

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val index = indexAt(e.y)
            if (index >= 0 && rows[index].kind == Kind.ENTRY) {
                performClick()
                listener?.onRowClick(index)
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val index = indexAt(e.y)
            if (index >= 0 && rows[index].kind == Kind.ENTRY) listener?.onRowLongClick(index)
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
        missingPaint.color = ink
        headerPaint.color = ink
        headerPaint.isFakeBoldText = true
        detailPaint.color = ink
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
            starts = pageStarts(rows, rowsPerPage)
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
        missingPaint.textSize = namePaint.textSize
        headerPaint.textSize = namePaint.textSize
        detailPaint.textSize = sp(16f) * scale
        namePaint.getFontMetrics(fm)
        nameAscent = fm.ascent
        nameLine = fm.descent - fm.ascent
        headerAscent = nameAscent
        headerLine = nameLine
        detailPaint.getFontMetrics(fm)
        detailAscent = fm.ascent
        detailLine = fm.descent - fm.ascent
        emptyLayout = null
        cacheValid = false
    }

    /** Recomputes rows per page, keeping the first row of the current page on screen. */
    private fun relayout() {
        if (height <= 0) return
        val first = if (hasRows) starts.getOrElse(page) { 0 } else 0
        rowsPerPage = max(1, (height / max(minRow, nameLine + lineGap + detailLine + 2 * vPad)).toInt())
        rowHeight = height.toFloat() / rowsPerPage // stretch rows so there is never a half row
        starts = pageStarts(rows, rowsPerPage)
        page = placesPageOf(starts, first)
        hasRows = true
        cacheValid = false
        listener?.onPageChanged(page, pageCount)
        invalidate()
    }

    private fun rowsOnPage(): Int {
        val start = starts[page]
        val end = if (page + 1 < starts.size) starts[page + 1] else rows.size
        return end - start
    }

    private fun indexAt(y: Float): Int {
        if (!hasRows || y < 0) return -1
        val row = (y / rowHeight).toInt()
        if (row >= rowsOnPage()) return -1
        return starts[page] + row
    }

    private val textStart get() = rowPadding + iconSize + rowPadding
    private val textWidth get() = max(0f, width - textStart - rowPadding)

    private fun buildCache() {
        if (cachedTitles.size != rowsPerPage) {
            cachedTitles = arrayOfNulls(rowsPerPage)
            cachedDetails = arrayOfNulls(rowsPerPage)
        }
        val count = rowsOnPage()
        for (i in 0 until rowsPerPage) {
            val row = if (i < count) rows[starts[page] + i] else null
            val paint = when {
                row == null -> namePaint
                row.kind == Kind.HEADER -> headerPaint
                row.missing -> missingPaint
                else -> namePaint
            }
            cachedTitles[i] = row?.let {
                TextUtils.ellipsize(it.title, paint, textWidth, TextUtils.TruncateAt.MIDDLE).toString()
            }
            // The end of a path names the folder; the start ("/storage/…") says least.
            cachedDetails[i] = row?.detail?.let {
                TextUtils.ellipsize(it, detailPaint, textWidth, TextUtils.TruncateAt.START).toString()
            }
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
        val align = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        namePaint.textAlign = align
        missingPaint.textAlign = align
        headerPaint.textAlign = align
        detailPaint.textAlign = align
        val startX = if (rtl) w - textStart else textStart
        val count = rowsOnPage()

        for (i in 0 until count) {
            val row = rows[starts[page] + i]
            val top = i * rowHeight
            drawIcon(canvas, row.icon, (top + (rowHeight - iconSize) / 2f).toInt(), rtl)
            val title = cachedTitles[i] ?: row.title
            val detail = cachedDetails[i]
            when {
                row.kind == Kind.HEADER -> {
                    canvas.drawText(title, startX, top + (rowHeight - headerLine) / 2f - headerAscent, headerPaint)
                }
                detail != null -> {
                    val blockTop = top + (rowHeight - (nameLine + lineGap + detailLine)) / 2f
                    canvas.drawText(title, startX, blockTop - nameAscent, if (row.missing) missingPaint else namePaint)
                    canvas.drawText(detail, startX, blockTop + nameLine + lineGap - detailAscent, detailPaint)
                }
                else -> {
                    val paint = if (row.missing) missingPaint else namePaint
                    canvas.drawText(title, startX, top + (rowHeight - nameLine) / 2f - nameAscent, paint)
                }
            }
            // A header gets a heavier rule so the sections read apart; the last row needs none.
            if (row.kind == Kind.HEADER) {
                canvas.drawRect(0f, top + rowHeight - headerRule, w, top + rowHeight, fillPaint)
            } else if (i < rowsPerPage - 1) {
                canvas.drawRect(0f, top + rowHeight - ruleHeight, w, top + rowHeight, fillPaint)
            }
        }
    }

    private fun drawIcon(canvas: Canvas, id: Int, top: Int, rtl: Boolean) {
        if (id == 0) return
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

    private fun pageStarts(rows: List<Row>, perPage: Int): IntArray =
        placesPageStarts(BooleanArray(rows.size) { rows[it].kind == Kind.HEADER }, perPage)
}

/**
 * First row index of each page when [perPage] rows fit. A header that would be the last row of
 * a page moves to the next page with its entries. Pure, so it is tested on a desktop JVM.
 */
internal fun placesPageStarts(isHeader: BooleanArray, perPage: Int): IntArray {
    val n = isHeader.size
    val per = max(1, perPage)
    val out = ArrayList<Int>()
    var i = 0
    out += 0
    while (true) {
        var end = minOf(i + per, n)
        if (end < n && end - 1 > i && isHeader[end - 1]) end -= 1
        if (end >= n) break
        out += end
        i = end
    }
    return out.toIntArray()
}

/** The page that shows row [index]. */
internal fun placesPageOf(starts: IntArray, index: Int): Int {
    var p = 0
    while (p + 1 < starts.size && starts[p + 1] <= index) p++
    return p
}
