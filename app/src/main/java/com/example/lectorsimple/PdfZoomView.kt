package com.example.lectorsimple

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import kotlin.math.max
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/** Page preview plus reusable tiles. All bitmap/cache ownership stays on the UI thread. */
class PdfZoomView(context: Context, private val requestFrame: (PdfViewport) -> Unit) : View(context) {
    fun setDarkMode(enabled: Boolean) {
        setBackgroundColor(if (enabled) Color.rgb(18, 20, 24) else Color.rgb(220, 217, 209))
        paint.colorFilter = if (enabled) ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
            -0.714f, 0f, 0f, 0f, 220f,
            0f, -0.671f, 0f, 0f, 205f,
            0f, 0f, -0.561f, 0f, 174f,
            0f, 0f, 0f, 1f, 0f
        ))) else null
        invalidate()
    }
    var onPageChanged: ((Int) -> Unit)? = null
    private var sizes: List<Pair<Int, Int>> = emptyList()
    private var tops = FloatArray(0)
    private var heights = FloatArray(0)
    private var docHeight = 0f
    private var currentPage = -1
    private var startPage = -1
    private var zoom = 1f
    private var x = 0f
    private var y = 0f
    private val previews = LinkedHashMap<Int, PdfFrame>(8, 0.75f, true)
    private val tiles = LinkedHashMap<PdfTileKey, PdfFrame>(24, 0.75f, true)
    private var tileBytes = 0L
    private val pageRect = RectF()
    private var wanted = emptySet<PdfTileKey>()
    private var wantedLevel: Int? = null
    private var restore: Bundle? = null
    private val gap = 12 * resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(40, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f }
    private val scroller = OverScroller(context)
    private var renderPosted = false
    private val render = Runnable {
        renderPosted = false
        viewport()?.let(requestFrame)
    }
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scroller.forceFinished(true)
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            changeZoom(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
        override fun onScaleEnd(detector: ScaleGestureDetector) { scheduleRender() }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }
        override fun onScroll(first: MotionEvent?, event: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (!scaleDetector.isInProgress && event.pointerCount == 1) {
                x -= distanceX
                y -= distanceY
                constrain()
                invalidate()
                scheduleRender()
            }
            return true
        }
        override fun onDoubleTap(event: MotionEvent): Boolean {
            changeZoom(if (zoom > 1.05f) 1f else 2.5f, event.x, event.y)
            return true
        }
        override fun onSingleTapConfirmed(event: MotionEvent): Boolean { performClick(); return true }
        override fun onFling(first: MotionEvent?, event: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (scaleDetector.isInProgress || sizes.isEmpty()) return false
            val scaledW = width * zoom
            val scaledH = docHeight * zoom
            val minX = if (scaledW > width) (width - scaledW).toInt() else x.toInt()
            val maxX = if (scaledW > width) 0 else x.toInt()
            val minY = if (scaledH > height) (height - scaledH).toInt() else y.toInt()
            val maxY = if (scaledH > height) 0 else y.toInt()
            scroller.fling(x.toInt(), y.toInt(), velocityX.toInt(), velocityY.toInt(), minX, maxX, minY, maxY)
            postInvalidateOnAnimation()
            return true
        }
    })

    init {
        setBackgroundColor(Color.BLACK)
        contentDescription = "Página PDF. Pellizca para ampliar y desliza para desplazarte."
        isFocusable = true
    }

    fun showDocument(pageSizes: List<Pair<Int, Int>>, start: Int, state: Bundle? = null) {
        releaseFrame()
        scroller.forceFinished(true)
        sizes = pageSizes
        currentPage = -1
        startPage = start.coerceIn(0, (pageSizes.size - 1).coerceAtLeast(0))
        zoom = 1f
        x = 0f
        y = 0f
        restore = state
        layoutPages()
        constrain()
        invalidate()
        scheduleRender()
    }

    private fun layoutPages() {
        if (width <= 0 || sizes.isEmpty()) return
        tops = FloatArray(sizes.size)
        heights = FloatArray(sizes.size)
        var running = 0f
        for (i in sizes.indices) {
            tops[i] = running
            heights[i] = sizes[i].second.toFloat() * width / sizes[i].first
            running += heights[i] + gap
        }
        docHeight = running - gap
        restore?.let {
            zoom = it.getFloat("zoom", 1f).coerceIn(1f, 6f)
            x = it.getFloat("x", 0f) * width
            y = it.getFloat("y", 0f) * width
            restore = null
            startPage = -1
        }
        if (startPage >= 0) {
            y = -tops[startPage] * zoom
            startPage = -1
        }
    }

    fun savePosition(): Bundle = restore ?: Bundle().apply {
        putFloat("zoom", zoom)
        putFloat("x", x / max(1, width))
        putFloat("y", y / max(1, width))
    }

    fun scrollToPage(index: Int) {
        if (index !in sizes.indices || tops.size != sizes.size) return
        scroller.forceFinished(true)
        y = -tops[index] * zoom
        constrain()
        invalidate()
        scheduleRender()
    }

    private fun pageAt(doc: Float): Int {
        var lo = 0
        var hi = sizes.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (tops[mid] <= doc) lo = mid else hi = mid - 1
        }
        return lo
    }

    private fun updateCurrentPage() {
        if (sizes.isEmpty() || tops.size != sizes.size) return
        val atEnd = y <= height - docHeight * zoom + 1f
        val index = if (atEnd) sizes.size - 1 else pageAt((height / 2f - y) / zoom)
        if (index != currentPage) { currentPage = index; onPageChanged?.invoke(index) }
    }

    private fun viewport(): PdfViewport? {
        if (width <= 0 || height <= 0 || sizes.isEmpty() || tops.size != sizes.size) return null
        val first = pageAt(-y / zoom)
        val last = pageAt((height - y) / zoom)
        if (scaleDetector.isInProgress && (first..last).all { previews[it] != null }) return null
        // Discrete resolution levels let tiles survive pans and small zoom changes.
        // Cap visible detail at 2 million pixels on exceptionally large screens.
        val factor = minOf(1.0, sqrt(2_000_000.0 / (width.toDouble() * height))).toFloat()
        val level = floor(ln((zoom * factor).toDouble()) / ln(2.0) * 2).toInt()
        val levelFactor = 2.0.pow(level / 2.0).toFloat()
        val requests = ArrayList<PdfPageRequest>()
        val allKeys = HashSet<PdfTileKey>()
        val center = (first + last) / 2f
        for (p in (first - 1).coerceAtLeast(0)..(last + 1).coerceAtMost(sizes.size - 1)) {
            val needPreview = previews[p] == null
            if (p !in first..last) {
                if (needPreview) requests.add(PdfPageRequest(p, 1f, emptyList(), true))
                continue
            }
            val baseScale = width.toFloat() / sizes[p].first
            val displayScale = baseScale * zoom
            val scale = baseScale * levelFactor
            val pw = sizes[p].first
            val ph = sizes[p].second
            val columns = ceil(pw * scale / PDF_TILE_SIZE).toInt().coerceAtLeast(1)
            val rows = ceil(ph * scale / PDF_TILE_SIZE).toInt().coerceAtLeast(1)
            val pageY = y + tops[p] * zoom
            val left = floor(-x / displayScale * scale / PDF_TILE_SIZE).toInt().coerceIn(0, columns - 1)
            val right = floor((width - x) / displayScale * scale / PDF_TILE_SIZE).toInt().coerceIn(0, columns - 1)
            val top = floor(-pageY / displayScale * scale / PDF_TILE_SIZE).toInt().coerceIn(0, rows - 1)
            val bottom = floor((height - pageY) / displayScale * scale / PDF_TILE_SIZE).toInt().coerceIn(0, rows - 1)
            val keys = ArrayList<PdfTileKey>()
            for (row in top..bottom) for (column in left..right) keys.add(PdfTileKey(p, level, column, row, width))
            allKeys.addAll(keys)
            val missing = keys.filter { tiles[it] == null }.sortedBy {
                val dx = it.column - (left + right) / 2f
                val dy = it.row - (top + bottom) / 2f
                dx * dx + dy * dy
            }
            if (missing.isNotEmpty() || needPreview) requests.add(PdfPageRequest(p, scale, missing, needPreview))
        }
        wanted = allKeys
        wantedLevel = level
        if (requests.isEmpty()) return null
        // Pages nearest the middle of the screen first; prefetch pages last.
        requests.sortBy { kotlin.math.abs(it.page - center) }
        return PdfViewport(requests)
    }

    fun displayFrame(value: PdfFrame) {
        if (!isAttachedToWindow || value.page !in sizes.indices) { value.bitmap.recycle(); return }
        val key = value.key
        if (key != null && key.viewWidth != width) { value.bitmap.recycle(); return }
        if (key == null) {
            if (previews[value.page] == null) {
                previews[value.page] = value
                while (previews.size > 6) {
                    val victim = previews.keys.firstOrNull { it != currentPage } ?: break
                    previews.remove(victim)?.bitmap?.recycle()
                }
            } else value.bitmap.recycle()
        } else {
            tiles.put(key, value)?.let { tileBytes -= it.bitmap.allocationByteCount; it.bitmap.recycle() }
            tileBytes += value.bitmap.allocationByteCount
            while (tileBytes > 24L * 1024 * 1024 && tiles.size > 1) {
                // Evict old/offscreen detail before currently visible tiles.
                val evictedKey = tiles.keys.firstOrNull { it !in wanted } ?: tiles.keys.first()
                val evicted = tiles.remove(evictedKey)!!
                tileBytes -= evicted.bitmap.allocationByteCount
                evicted.bitmap.recycle()
            }
        }
        invalidate()
    }

    private fun changeZoom(value: Float, focusX: Float, focusY: Float) {
        val next = value.coerceIn(1f, 6f)
        val ratio = next / zoom
        x = focusX - (focusX - x) * ratio
        y = focusY - (focusY - y) * ratio
        zoom = next
        constrain()
        invalidate()
        scheduleRender()
    }

    private fun constrain() {
        if (sizes.isEmpty() || width <= 0 || tops.size != sizes.size) return
        val scaledWidth = width * zoom
        val scaledHeight = docHeight * zoom
        x = if (scaledWidth <= width) (width - scaledWidth) / 2 else x.coerceIn(width - scaledWidth, 0f)
        y = if (scaledHeight <= height) 0f else y.coerceIn(height - scaledHeight, 0f)
        updateCurrentPage()
    }

    private fun scheduleRender() {
        if (!renderPosted) { renderPosted = true; postDelayed(render, 32) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Tile levels depend on the view width; page previews are reusable.
        tiles.values.forEach { it.bitmap.recycle() }
        tiles.clear()
        tileBytes = 0
        if (oldw > 0) { x *= w.toFloat() / oldw; y *= w.toFloat() / oldw }
        layoutPages()
        constrain()
        scheduleRender()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (sizes.isEmpty() || width <= 0 || tops.size != sizes.size) return
        val first = pageAt(-y / zoom)
        val last = pageAt((height - y) / zoom)
        for (p in first..last) {
            val scale = width.toFloat() / sizes[p].first * zoom
            val pageY = y + tops[p] * zoom
            canvas.save()
            canvas.translate(x, pageY)
            canvas.scale(scale, scale)
            pageRect.set(0f, 0f, sizes[p].first.toFloat(), sizes[p].second.toFloat())
            canvas.clipRect(pageRect)
            paint.color = Color.WHITE
            canvas.drawRect(pageRect, paint)
            previews[p]?.let { canvas.drawBitmap(it.bitmap, null, pageRect, paint) }
            // Draw older levels first so current detail covers them without holes.
            for ((key, image) in tiles) if (key.page == p && key.level != wantedLevel && visible(image.bounds, scale, pageY)) {
                canvas.drawBitmap(image.bitmap, null, image.bounds, paint)
            }
            for ((key, image) in tiles) if (key.page == p && key.level == wantedLevel && visible(image.bounds, scale, pageY)) {
                canvas.drawBitmap(image.bitmap, null, image.bounds, paint)
            }
            canvas.restore()
            canvas.drawRect(x, pageY, x + width * zoom, pageY + heights[p] * zoom, borderPaint)
        }
    }

    private fun visible(bounds: RectF, scale: Float, pageY: Float) =
        bounds.right * scale + x > 0 && bounds.left * scale + x < width &&
            bounds.bottom * scale + pageY > 0 && bounds.top * scale + pageY < height

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) scheduleRender()
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            x = scroller.currX.toFloat()
            y = scroller.currY.toFloat()
            constrain()
            scheduleRender()
            postInvalidateOnAnimation()
        }
    }

    private fun releaseFrame() {
        previews.values.forEach { it.bitmap.recycle() }
        previews.clear()
        tiles.values.forEach { it.bitmap.recycle() }
        tiles.clear()
        tileBytes = 0
        wanted = emptySet()
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(render)
        renderPosted = false
        scroller.forceFinished(true)
        releaseFrame()
        super.onDetachedFromWindow()
    }
}
