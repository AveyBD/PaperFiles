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
import android.text.format.Formatter
import android.util.AttributeSet
import android.util.SparseArray
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.dhiye.paperfiles.R
import com.dhiye.paperfiles.fs.FileItem
import com.dhiye.paperfiles.fs.FileTypes
import com.dhiye.paperfiles.fs.Thumbnails
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * One page of file rows painted straight onto the canvas.
 *
 * No child views, no scrolling, no pressed state: on a slow e-ink device every extra view or
 * redraw is a visible cost, so a page turn is exactly one invalidate and one onDraw.
 * The public API is the contract in docs/ARCHITECTURE.md.
 */
class PagedListView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    interface Listener {
        fun onItemClick(index: Int)
        fun onItemLongClick(index: Int)
        fun onPageChanged(page: Int, pageCount: Int)
    }

    var listener: Listener? = null

    var selectionMode = false
        set(value) {
            if (field == value) return
            field = value
            invalidateCache() // the check box takes text width away
            invalidate()
        }

    var isItemSelected: (FileItem) -> Boolean = { false }

    var textSizeLevel = 0
        set(value) {
            val v = value.coerceIn(0, 2)
            if (field == v) return
            field = v
            applyTextSizes()
            relayout()
        }

    /**
     * Cover thumbnails, or null for plain type icons. Thumbnails take a wider slot, so rows are
     * laid out again (keeping the first visible item on screen). A replaced instance is shut down.
     */
    var thumbnails: Thumbnails? = null
        set(value) {
            if (field === value) return
            field?.shutdown()
            field = value
            relayout() // the slot width changes the text start and may change the row height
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
        get() = max(1, ceil(items.size / rowsPerPage.toDouble()).toInt())
    var rowsPerPage = 1
        private set

    private var items: List<FileItem> = emptyList()
    private var hasRows = false          // true once we have a real height to page against
    private var mustNotify = false       // setItems before first layout: fire after onSizeChanged
    private var notifiedPage = -1
    private var notifiedCount = -1
    private var rowHeight = 0f

    private val ink = context.getColor(R.color.ink)
    private val paper = context.getColor(R.color.paper)
    private val density = resources.displayMetrics.density
    private val rowPadding = resources.getDimension(R.dimen.row_padding)
    private val iconSize = resources.getDimensionPixelSize(R.dimen.icon_size)
    private val thumbSize = resources.getDimensionPixelSize(R.dimen.thumb_size)
    private val ruleHeight = max(1f, resources.getDimension(R.dimen.row_rule))
    private val minRow = 56 * density // the 48dp touch target plus breathing room
    private val vPad = 8 * density
    private val lineGap = 2 * density

    // Pre-allocated drawing objects: onDraw must not allocate on a slow CPU.
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val emptyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint()
    private val fm = Paint.FontMetrics()
    private var nameAscent = 0f
    private var nameLine = 0f
    private var detailAscent = 0f
    private var detailLine = 0f
    private val icons = SparseArray<Drawable>()
    private var emptyLayout: StaticLayout? = null

    // Per-page text cache. FileItem.size/modified are lazy stat() calls and ellipsizing measures
    // text, so both are done once per page instead of on every redraw (selection taps redraw).
    private var cacheValid = false
    private var cachedNames = arrayOfNulls<String>(0)
    private var cachedDetails = arrayOfNulls<String>(0)
    private var thumbsValid = false
    private var cachedThumbs = arrayOfNulls<Bitmap>(0)
    private val date = Date()
    private val dateFormat: DateFormat =
        DateFormat.getDateInstance(DateFormat.MEDIUM, resources.configuration.locales[0])

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        // onSingleTapUp, not onSingleTapConfirmed: no double-tap delay before the response.
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val index = indexAt(e.y)
            if (index >= 0) {
                performClick()
                listener?.onItemClick(index)
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val index = indexAt(e.y)
            if (index >= 0) listener?.onItemLongClick(index)
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (abs(velocityX) > abs(velocityY)) {
                // Swiping towards the start edge brings the next page in, like turning a book page.
                val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
                val towardsStart = if (rtl) velocityX > 0 else velocityX < 0
                if (towardsStart) nextPage() else prevPage()
            } else {
                if (velocityY < 0) nextPage() else prevPage()
            }
            return true
        }
    })

    init {
        // Focusable so hardware page keys reach the activity; we never consume key events here.
        isFocusable = true
        // Hold focus from the start. Otherwise Android swallows the first page-key press just
        // to leave touch mode and hand focus to some view, and the first page turn is lost.
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false // a focus tint would be a grey smear on e-ink
        fillPaint.style = Paint.Style.FILL
        namePaint.color = ink
        detailPaint.color = ink
        emptyPaint.color = ink
        applyTextSizes()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    fun setItems(items: List<FileItem>, page: Int = 0) {
        this.items = items
        this.page = page
        invalidateCache()
        emptyLayout = null
        if (hasRows) {
            this.page = page.coerceIn(0, pageCount - 1)
            notifyPage(force = true)
            requestThumbs()
        } else {
            mustNotify = true
        }
        invalidate()
    }

    fun nextPage(): Boolean {
        if (page >= pageCount - 1) return false
        goToPage(page + 1)
        return true
    }

    fun prevPage(): Boolean {
        if (page <= 0) return false
        goToPage(page - 1)
        return true
    }

    fun goToPage(page: Int) {
        val p = page.coerceIn(0, pageCount - 1)
        if (p == this.page) return
        this.page = p
        invalidateCache()
        notifyPage(force = false)
        requestThumbs()
        invalidate()
    }

    /** Redraw after the selection changed; the cached text stays valid. */
    fun refresh() = invalidate()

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
        detailPaint.textSize = sp(14f) * scale
        emptyPaint.textSize = sp(18f) * scale
        namePaint.getFontMetrics(fm)
        nameAscent = fm.ascent
        nameLine = fm.descent - fm.ascent
        detailPaint.getFontMetrics(fm)
        detailAscent = fm.ascent
        detailLine = fm.descent - fm.ascent
        emptyLayout = null
    }

    /** Recomputes rows per page, keeping the first item of the current page on screen. */
    private fun relayout() {
        if (height <= 0) {
            hasRows = false
            invalidate()
            return
        }
        val first = if (hasRows) page * rowsPerPage else -1
        val minRowHeight = max(max(minRow, nameLine + lineGap + detailLine + 2 * vPad), slotSize() + vPad)
        rowsPerPage = max(1, (height / minRowHeight).toInt())
        rowHeight = height.toFloat() / rowsPerPage // stretch rows so there is never a half row
        page = if (first >= 0) first / rowsPerPage else page
        page = page.coerceIn(0, pageCount - 1)
        hasRows = true
        invalidateCache()
        notifyPage(force = mustNotify)
        mustNotify = false
        requestThumbs()
        invalidate()
    }

    private fun notifyPage(force: Boolean) {
        val count = pageCount
        if (!force && page == notifiedPage && count == notifiedCount) return
        notifiedPage = page
        notifiedCount = count
        listener?.onPageChanged(page, count)
    }

    private fun invalidateCache() {
        cacheValid = false
        thumbsValid = false
    }

    /** Width of the file icon slot: the thumbnail size while thumbnails are on. */
    private fun slotSize(): Int = if (thumbnails != null) thumbSize else iconSize

    /**
     * Asks for the current page's thumbnails, but only if some are missing. The callback redraws
     * once for the whole page (never per thumbnail): at most one extra e-ink refresh per page.
     */
    private fun requestThumbs() {
        val t = thumbnails ?: return
        if (!hasRows) return
        val size = slotSize()
        val from = page * rowsPerPage
        val to = minOf(items.size, from + rowsPerPage)
        if (from >= to) return
        val pageItems = items.subList(from, to)
        if (pageItems.none { t.needsLoad(it, size) }) return
        t.load(pageItems.filter { t.supports(it) }, size) {
            if (thumbnails !== t) return@load
            // Redraw only if this page actually gained a thumbnail (a batch of broken files does not).
            val changed = !thumbsValid || (0 until rowsPerPage).any { row ->
                val item = items.getOrNull(page * rowsPerPage + row)
                item != null && cachedThumbs.getOrNull(row) == null && t.cached(item, slotSize()) != null
            }
            if (changed) {
                thumbsValid = false
                invalidate()
            }
        }
    }

    private fun resolveThumbs() {
        if (cachedThumbs.size != rowsPerPage) cachedThumbs = arrayOfNulls(rowsPerPage)
        val t = thumbnails
        val size = slotSize()
        for (row in 0 until rowsPerPage) {
            val item = items.getOrNull(page * rowsPerPage + row)
            cachedThumbs[row] = if (t == null || item == null) null else t.cached(item, size)
        }
        thumbsValid = true
    }

    private fun indexAt(y: Float): Int {
        if (!hasRows || y < 0) return -1
        val row = (y / rowHeight).toInt()
        if (row >= rowsPerPage) return -1
        val index = page * rowsPerPage + row
        return if (index < items.size) index else -1 // empty space below the last row
    }

    private fun textStart(): Float {
        var x = rowPadding + slotSize() + rowPadding
        if (selectionMode) x += iconSize + rowPadding
        return x
    }

    private fun buildCache() {
        if (cachedNames.size != rowsPerPage) {
            cachedNames = arrayOfNulls(rowsPerPage)
            cachedDetails = arrayOfNulls(rowsPerPage)
        }
        val avail = max(0f, width - textStart() - rowPadding)
        for (row in 0 until rowsPerPage) {
            val item = items.getOrNull(page * rowsPerPage + row)
            if (item == null) {
                cachedNames[row] = null
                cachedDetails[row] = null
                continue
            }
            // MIDDLE keeps the extension visible: "Very long book ti…tle.epub".
            cachedNames[row] = TextUtils.ellipsize(item.name, namePaint, avail, TextUtils.TruncateAt.MIDDLE).toString()
            date.time = item.modified
            val dateText = dateFormat.format(date)
            val detail = if (item.isDir) dateText else
                context.getString(R.string.file_details, Formatter.formatShortFileSize(context, item.size), dateText)
            cachedDetails[row] = TextUtils.ellipsize(detail, detailPaint, avail, TextUtils.TruncateAt.END).toString()
        }
        cacheValid = true
    }

    private fun icon(id: Int): Drawable =
        icons[id] ?: context.getDrawable(id)!!.mutate().also { icons.put(id, it) }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(paper)
        if (!hasRows) return
        if (items.isEmpty()) {
            drawEmpty(canvas)
            return
        }
        if (!cacheValid) buildCache()
        if (!thumbsValid) resolveThumbs()
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val w = width.toFloat()
        val align = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        namePaint.textAlign = align
        detailPaint.textAlign = align
        val textX = if (rtl) w - textStart() else textStart()
        val textTop = (rowHeight - (nameLine + lineGap + detailLine)) / 2f

        for (row in 0 until rowsPerPage) {
            val index = page * rowsPerPage + row
            if (index >= items.size) break
            val item = items[index]
            val top = row * rowHeight
            val selected = isItemSelected(item)
            val fg = if (selected) paper else ink
            if (selected) {
                fillPaint.color = ink
                canvas.drawRect(0f, top, w, top + rowHeight, fillPaint)
            }

            var x = rowPadding
            val iconTop = (top + (rowHeight - iconSize) / 2f).toInt()
            if (selectionMode) {
                drawIcon(canvas, if (selected) R.drawable.ic_box_checked else R.drawable.ic_box, x, iconTop, fg, rtl)
                x += iconSize + rowPadding
            }
            val slot = slotSize()
            val thumb = cachedThumbs[row]
            if (thumb != null) {
                drawThumb(canvas, thumb, x, slot, top, if (selected) paper else ink, rtl)
            } else {
                drawIcon(canvas, FileTypes.iconFor(item), x + (slot - iconSize) / 2f, iconTop, fg, rtl)
            }

            namePaint.color = fg
            detailPaint.color = fg
            val nameBase = top + textTop - nameAscent
            canvas.drawText(cachedNames[row] ?: item.name, textX, nameBase, namePaint)
            val detailBase = top + textTop + nameLine + lineGap - detailAscent
            cachedDetails[row]?.let { canvas.drawText(it, textX, detailBase, detailPaint) }

            // The last row sits on the bar's own rule; a second line there would look doubled.
            if (row < rowsPerPage - 1) {
                fillPaint.color = ink
                canvas.drawRect(0f, top + rowHeight - ruleHeight, w, top + rowHeight, fillPaint)
            }
        }
    }

    /** [start] is measured from the start edge; RTL mirrors it to the right side. */
    private fun drawIcon(canvas: Canvas, id: Int, start: Float, top: Int, color: Int, rtl: Boolean) {
        val d = icon(id)
        val left = if (rtl) (width - start - iconSize).toInt() else start.toInt()
        d.setBounds(left, top, left + iconSize, top + iconSize)
        d.setTint(color)
        d.draw(canvas)
    }

    /**
     * Thumbnail centred in the slot that starts at [start] (from the start edge), with a 1px
     * [frame] so a white cover stays visible on the white page. Never inverted.
     */
    private fun drawThumb(canvas: Canvas, bmp: Bitmap, start: Float, slot: Int, top: Float, frame: Int, rtl: Boolean) {
        val slotLeft = if (rtl) width - start - slot else start
        val left = (slotLeft + (slot - bmp.width) / 2f).toInt().toFloat()
        val t = (top + (rowHeight - bmp.height) / 2f).toInt().toFloat()
        fillPaint.color = frame
        canvas.drawRect(left - 1f, t - 1f, left + bmp.width + 1f, t + bmp.height + 1f, fillPaint)
        canvas.drawBitmap(bmp, left, t, null)
    }

    private fun drawEmpty(canvas: Canvas) {
        val message = emptyMessage ?: return
        val avail = (width - 2 * rowPadding).toInt()
        if (avail <= 0) return
        val layout = emptyLayout ?: StaticLayout.Builder.obtain(message, 0, message.length, emptyPaint, avail)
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
