package com.dhiye.paperfiles.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.dhiye.paperfiles.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * One page of Calibre books, painted straight onto the canvas like [UsageListView]: a book icon,
 * the title, and "authors · formats · size" below it; a check mark at the end for books already
 * downloaded in this session. With [showCovers] the icon slot is wider and holds the book's cover
 * from [coverAt] when there is one (the plain book icon otherwise).
 *
 * The view knows only how many books there are. Rows come from [rowAt], which returns null for a
 * book whose details are not loaded yet. Page turns are requested from the activity
 * ([Listener.onTurnRequest]) so it can load the next page first and the screen redraws once.
 */
class BookListView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    class Row(val title: String, val detail: String, val done: Boolean)

    interface Listener {
        fun onRowClick(index: Int)
        fun onRowLongClick(index: Int)
        /** A fling asked for the next (+1) or previous (-1) page. */
        fun onTurnRequest(delta: Int)
        /** Called whenever page, pageCount or rowsPerPage changes. */
        fun onPageChanged(page: Int, pageCount: Int)
    }

    var listener: Listener? = null
    var rowAt: (Int) -> Row? = { null }
    /** A memory lookup only: called while drawing. */
    var coverAt: (Int) -> Bitmap? = { null }

    /** Covers take a wider slot, so turning them on or off re-lays out the text. */
    var showCovers = false
        set(value) {
            if (field == value) return
            field = value
            cacheValid = false
            coversValid = false
            invalidate()
        }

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
    var count = 0
        private set
    var rowsPerPage = 1
        private set
    val pageCount: Int
        get() = max(1, ceil(count / rowsPerPage.toDouble()).toInt())

    private var laidOut = false
    private var rowHeight = 0f

    private val ink = context.getColor(R.color.ink)
    private val paper = context.getColor(R.color.paper)
    private val density = resources.displayMetrics.density
    private val rowPadding = resources.getDimension(R.dimen.row_padding)
    private val iconSize = resources.getDimensionPixelSize(R.dimen.icon_size)
    private val thumbSize = resources.getDimensionPixelSize(R.dimen.thumb_size)
    private val checkSize = (24 * density).toInt()
    private val ruleHeight = max(1f, resources.getDimension(R.dimen.row_rule))
    private val minRow = 64 * density
    private val vPad = 8 * density
    private val lineGap = 4 * density

    // Pre-allocated: onDraw must not allocate on a slow CPU.
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint()
    private val fm = Paint.FontMetrics()
    private var titleAscent = 0f
    private var titleLine = 0f
    private var detailAscent = 0f
    private var detailLine = 0f
    private val bookIcon: Drawable = context.getDrawable(R.drawable.ic_file_book)!!.mutate()
    private val checkIcon: Drawable = context.getDrawable(R.drawable.ic_check)!!.mutate()
    private var emptyLayout: StaticLayout? = null

    // Text is ellipsized once per page, not on every redraw.
    private var cacheValid = false
    private var cachedTitles = arrayOfNulls<String>(0)
    private var cachedDetails = arrayOfNulls<String>(0)
    private var cachedDone = BooleanArray(0)
    private var coversValid = false
    private var cachedCovers = arrayOfNulls<Bitmap>(0)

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

        override fun onLongPress(e: MotionEvent) {
            val index = indexAt(e.y)
            if (index >= 0) listener?.onRowLongClick(index)
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val forward = if (abs(velocityX) > abs(velocityY)) {
                if (layoutDirection == LAYOUT_DIRECTION_RTL) velocityX > 0 else velocityX < 0
            } else {
                velocityY < 0
            }
            listener?.onTurnRequest(if (forward) 1 else -1)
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
        titlePaint.color = ink
        titlePaint.isFakeBoldText = true
        detailPaint.color = ink
        bookIcon.setTint(ink)
        checkIcon.setTint(ink)
        applyTextSizes()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    /** A new list of [count] books, shown from [page]. One redraw. */
    fun setCount(count: Int, page: Int = 0) {
        this.count = count
        this.page = if (laidOut) page.coerceIn(0, pageCount - 1) else page
        cacheValid = false
        coversValid = false
        emptyLayout = null
        if (laidOut) listener?.onPageChanged(this.page, pageCount)
        invalidate()
    }

    /** Shows [target] (clamped). False when that is already the page on screen. */
    fun goToPage(target: Int): Boolean {
        val p = target.coerceIn(0, pageCount - 1)
        if (p == page) return false
        page = p
        cacheValid = false
        coversValid = false
        listener?.onPageChanged(page, pageCount)
        invalidate()
        return true
    }

    /** Redraw after rows were loaded or a book was downloaded. */
    fun refresh() {
        cacheValid = false
        coversValid = false
        invalidate()
    }

    /** After a batch of covers arrived: redraws only if this page gained one (one e-ink refresh). */
    fun refreshCovers() {
        if (!showCovers) return
        if (!coversValid) return invalidate() // not drawn yet with the old covers; the next draw resolves them
        val changed = (0 until rowsPerPage).any { row ->
            val index = page * rowsPerPage + row
            index < count && cachedCovers.getOrNull(row) !== coverAt(index)
        }
        if (changed) {
            coversValid = false
            invalidate()
        }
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
        titlePaint.textSize = sp(18f) * scale
        detailPaint.textSize = sp(15f) * scale
        titlePaint.getFontMetrics(fm)
        titleAscent = fm.ascent
        titleLine = fm.descent - fm.ascent
        detailPaint.getFontMetrics(fm)
        detailAscent = fm.ascent
        detailLine = fm.descent - fm.ascent
        emptyLayout = null
        cacheValid = false
    }

    /** Recomputes rows per page, keeping the first row of the current page on screen. */
    private fun relayout() {
        if (height <= 0) return
        val first = page * rowsPerPage
        rowsPerPage = max(1, (height / max(minRow, titleLine + lineGap + detailLine + 2 * vPad)).toInt())
        rowHeight = height.toFloat() / rowsPerPage // stretch rows so there is never a half row
        // Before the first layout rowsPerPage is 1, so "first" is just 0 for a fresh list.
        page = (if (laidOut) first / rowsPerPage else 0).coerceIn(0, pageCount - 1)
        laidOut = true
        cacheValid = false
        coversValid = false
        listener?.onPageChanged(page, pageCount)
        invalidate()
    }

    private fun indexAt(y: Float): Int {
        if (!laidOut || y < 0) return -1
        val row = (y / rowHeight).toInt()
        if (row >= rowsPerPage) return -1
        val index = page * rowsPerPage + row
        return if (index < count) index else -1
    }

    private val slotSize get() = if (showCovers) thumbSize else iconSize
    private val textStart get() = rowPadding + slotSize + rowPadding
    private val textWidth get() = max(0f, width - textStart - rowPadding - checkSize - rowPadding)

    private fun buildCache() {
        if (cachedTitles.size != rowsPerPage) {
            cachedTitles = arrayOfNulls(rowsPerPage)
            cachedDetails = arrayOfNulls(rowsPerPage)
            cachedDone = BooleanArray(rowsPerPage)
        }
        val avail = textWidth
        for (i in 0 until rowsPerPage) {
            val index = page * rowsPerPage + i
            val row = if (index < count) rowAt(index) else null
            cachedTitles[i] = row?.let { TextUtils.ellipsize(it.title, titlePaint, avail, TextUtils.TruncateAt.END).toString() }
            cachedDetails[i] = row?.let { TextUtils.ellipsize(it.detail, detailPaint, avail, TextUtils.TruncateAt.END).toString() }
            cachedDone[i] = row?.done == true
        }
        cacheValid = true
    }

    private fun resolveCovers() {
        if (cachedCovers.size != rowsPerPage) cachedCovers = arrayOfNulls(rowsPerPage)
        for (i in 0 until rowsPerPage) {
            val index = page * rowsPerPage + i
            cachedCovers[i] = if (showCovers && index < count) coverAt(index) else null
        }
        coversValid = true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(paper)
        if (!laidOut) return
        if (count == 0) return drawEmpty(canvas)
        if (!cacheValid) buildCache()
        if (!coversValid) resolveCovers()
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val w = width.toFloat()
        titlePaint.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        detailPaint.textAlign = titlePaint.textAlign
        val startX = if (rtl) w - textStart else textStart
        val blockTop = (rowHeight - (titleLine + lineGap + detailLine)) / 2f

        for (i in 0 until rowsPerPage) {
            val index = page * rowsPerPage + i
            if (index >= count) break
            val top = i * rowHeight
            val title = cachedTitles[i]
            if (title != null) {
                val cover = cachedCovers[i]
                if (cover != null) drawCover(canvas, cover, top, rtl)
                else drawIcon(canvas, bookIcon, iconSize, (top + (rowHeight - iconSize) / 2f).toInt(), rtl, atEnd = false)
                val base = top + blockTop - titleAscent
                canvas.drawText(title, startX, base, titlePaint)
                cachedDetails[i]?.let { canvas.drawText(it, startX, base + titlePaint.descent() + lineGap - detailAscent, detailPaint) }
                if (cachedDone[i]) drawIcon(canvas, checkIcon, checkSize, (top + (rowHeight - checkSize) / 2f).toInt(), rtl, atEnd = true)
            }
            if (i < rowsPerPage - 1) canvas.drawRect(0f, top + rowHeight - ruleHeight, w, top + rowHeight, fillPaint)
        }
    }

    /** Centred in the start slot with a 1px ink frame so a white cover stays visible, as in the file list. */
    private fun drawCover(canvas: Canvas, bmp: Bitmap, top: Float, rtl: Boolean) {
        val slotLeft = if (rtl) width - rowPadding - slotSize else rowPadding
        val left = (slotLeft + (slotSize - bmp.width) / 2f).toInt().toFloat()
        val t = (top + (rowHeight - bmp.height) / 2f).toInt().toFloat()
        canvas.drawRect(left - 1f, t - 1f, left + bmp.width + 1f, t + bmp.height + 1f, fillPaint)
        canvas.drawBitmap(bmp, left, t, null)
    }

    private fun drawIcon(canvas: Canvas, d: Drawable, size: Int, top: Int, rtl: Boolean, atEnd: Boolean) {
        val slot = if (atEnd) size else slotSize // the book icon sits centred in the (maybe wider) cover slot
        val fromStart = rowPadding.toInt() + (slot - size) / 2
        val left = when {
            !atEnd && !rtl -> fromStart
            !atEnd && rtl -> width - fromStart - size
            atEnd && !rtl -> width - fromStart - size
            else -> fromStart
        }
        d.setBounds(left, top, left + size, top + size)
        d.draw(canvas)
    }

    private fun drawEmpty(canvas: Canvas) {
        val message = emptyMessage ?: return
        val avail = (width - 2 * rowPadding).toInt()
        if (avail <= 0) return
        titlePaint.textAlign = Paint.Align.LEFT // StaticLayout does its own alignment
        val layout = emptyLayout ?: StaticLayout.Builder.obtain(message, 0, message.length, titlePaint, avail)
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
