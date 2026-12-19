package com.dhiye.paperfiles.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.Formatter
import android.util.AttributeSet
import android.util.SparseArray
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.dhiye.paperfiles.R
import java.text.NumberFormat
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * One page of "what takes the space" rows, painted straight onto the canvas like
 * [PagedListView]: name, size and share of the parent on one line, a proportional bar below.
 *
 * The bar is a black outline with a black fill, never a grey: greys dither badly on e-ink.
 * No child views and no scrolling, so a page turn is one invalidate and one onDraw.
 */
class UsageListView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    /** [tappable] rows (folders) report clicks; files and summary rows do not. */
    class Row(val label: String, val bytes: Long, val icon: Int, val tappable: Boolean)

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
    private var total = 0L // what 100% means: the parent folder's size
    private var hasRows = false
    private var rowHeight = 0f

    private val ink = context.getColor(R.color.ink)
    private val paper = context.getColor(R.color.paper)
    private val density = resources.displayMetrics.density
    private val rowPadding = resources.getDimension(R.dimen.row_padding)
    private val iconSize = resources.getDimensionPixelSize(R.dimen.icon_size)
    private val ruleHeight = max(1f, resources.getDimension(R.dimen.row_rule))
    private val minRow = 56 * density
    private val vPad = 8 * density
    private val barGap = 6 * density
    private val barHeight = 8 * density
    private val barLine = max(1f, density) // outline thickness

    // Pre-allocated: onDraw must not allocate on a slow CPU.
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val sizePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint()
    private val fm = Paint.FontMetrics()
    private var nameAscent = 0f
    private var nameLine = 0f
    private val icons = SparseArray<Drawable>()
    private var emptyLayout: StaticLayout? = null
    private val percent = NumberFormat.getPercentInstance(resources.configuration.locales[0])

    // Text is measured and ellipsized once per page, not on every redraw.
    private var cacheValid = false
    private var cachedNames = arrayOfNulls<String>(0)
    private var cachedSizes = arrayOfNulls<String>(0)

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val index = indexAt(e.y)
            if (index >= 0 && rows[index].tappable) {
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
        namePaint.color = ink
        sizePaint.color = ink
        sizePaint.isFakeBoldText = true
        percent.maximumFractionDigits = 0
        applyTextSizes()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    fun setRows(rows: List<Row>, total: Long, page: Int = 0) {
        this.rows = rows
        this.total = total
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
        sizePaint.textSize = sp(16f) * scale
        namePaint.getFontMetrics(fm)
        nameAscent = fm.ascent
        nameLine = fm.descent - fm.ascent
        emptyLayout = null
        cacheValid = false
    }

    /** Recomputes rows per page, keeping the first row of the current page on screen. */
    private fun relayout() {
        if (height <= 0) return
        val first = if (hasRows) page * rowsPerPage else 0
        rowsPerPage = max(1, (height / max(minRow, nameLine + barGap + barHeight + 2 * vPad)).toInt())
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

    private fun share(bytes: Long): String {
        if (total <= 0) return percent.format(0)
        val f = bytes.toDouble() / total
        // "<1%" rather than a misleading "0%" for a file that does take some space.
        return if (f > 0 && f < 0.005) context.getString(R.string.storage_less_than, percent.format(0.01))
        else percent.format(f)
    }

    private fun buildCache() {
        if (cachedNames.size != rowsPerPage) {
            cachedNames = arrayOfNulls(rowsPerPage)
            cachedSizes = arrayOfNulls(rowsPerPage)
        }
        for (i in 0 until rowsPerPage) {
            val row = rows.getOrNull(page * rowsPerPage + i)
            val size = row?.let {
                context.getString(R.string.storage_row_size, Formatter.formatShortFileSize(context, it.bytes), share(it.bytes))
            }
            cachedSizes[i] = size
            cachedNames[i] = row?.let {
                val avail = max(0f, textWidth - sizePaint.measureText(size) - rowPadding)
                TextUtils.ellipsize(it.label, namePaint, avail, TextUtils.TruncateAt.MIDDLE).toString()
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
        namePaint.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        sizePaint.textAlign = if (rtl) Paint.Align.LEFT else Paint.Align.RIGHT
        val startX = if (rtl) w - textStart else textStart
        val endX = if (rtl) rowPadding else w - rowPadding
        val barLeft = if (rtl) rowPadding else textStart
        val barRight = barLeft + textWidth
        val blockTop = (rowHeight - (nameLine + barGap + barHeight)) / 2f
        fillPaint.color = ink

        for (i in 0 until rowsPerPage) {
            val index = page * rowsPerPage + i
            if (index >= rows.size) break
            val row = rows[index]
            val top = i * rowHeight
            drawIcon(canvas, row.icon, (top + (rowHeight - iconSize) / 2f).toInt(), rtl)

            val base = top + blockTop - nameAscent
            canvas.drawText(cachedNames[i] ?: row.label, startX, base, namePaint)
            cachedSizes[i]?.let { canvas.drawText(it, endX, base, sizePaint) }

            // Outline: ink box, paper inside, then the used part in ink from the start edge.
            val barTop = top + blockTop + nameLine + barGap
            val barBottom = barTop + barHeight
            fillPaint.color = ink
            canvas.drawRect(barLeft, barTop, barRight, barBottom, fillPaint)
            fillPaint.color = paper
            canvas.drawRect(barLeft + barLine, barTop + barLine, barRight - barLine, barBottom - barLine, fillPaint)
            val fraction = if (total > 0) (row.bytes.toDouble() / total).coerceIn(0.0, 1.0).toFloat() else 0f
            if (row.bytes > 0) {
                val fill = max(barLine, (barRight - barLeft) * fraction) // a sliver stays visible
                fillPaint.color = ink
                if (rtl) canvas.drawRect(barRight - fill, barTop, barRight, barBottom, fillPaint)
                else canvas.drawRect(barLeft, barTop, barLeft + fill, barBottom, fillPaint)
            }

            // The last row sits on the bar's own rule; a second line there would look doubled.
            if (i < rowsPerPage - 1) {
                fillPaint.color = ink
                canvas.drawRect(0f, top + rowHeight - ruleHeight, w, top + rowHeight, fillPaint)
            }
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
