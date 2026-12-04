package com.example.lectorsimple

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import kotlin.math.ceil

internal const val PDF_TILE_SIZE = 512
data class PdfTileKey(val page: Int, val level: Int, val column: Int, val row: Int, val viewWidth: Int)
data class PdfPageRequest(val page: Int, val scale: Float, val tiles: List<PdfTileKey>, val preview: Boolean)
data class PdfViewport(val requests: List<PdfPageRequest>)
data class PdfFrame(val page: Int, val key: PdfTileKey?, val bitmap: Bitmap, val bounds: android.graphics.RectF)

/** All access is serialized by MainActivity's worker, including close. */
class PdfSession(internal val file: File) : Closeable {
    private val renderer: PdfRenderer
    val pageCount: Int get() = renderer.pageCount

    init {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            renderer = PdfRenderer(descriptor)
            if (renderer.pageCount == 0) {
                renderer.close()
                throw ReadingException("El PDF no contiene páginas.")
            }
        } catch (failure: Throwable) {
            descriptor.close()
            file.delete()
            throw failure
        }
    }

    fun pageSizes(): List<Pair<Int, Int>> = (0 until renderer.pageCount).map { DocumentReader.checkCancelled(); pageSize(it) }

    fun pageSize(index: Int): Pair<Int, Int> = renderer.openPage(index).use { it.width to it.height }

    /** Extracts PDF text on API 35+, preserving the page and reading order returned by Android. */
    fun extractText(): String {
        if (Build.VERSION.SDK_INT < 35) throw ReadingException("La vista móvil de PDF requiere Android 15 (API 35) o superior.")
        val result = StringBuilder()
        for (index in 0 until renderer.pageCount) {
            DocumentReader.checkCancelled()
            renderer.openPage(index).use { page ->
                for (content in page.textContents) {
                    DocumentReader.checkCancelled()
                    val text = content.text
                    if (text.isNotBlank()) {
                        if (result.isNotEmpty() && result.last() != '\n' && !text.first().isWhitespace()) result.append(' ')
                        result.append(text)
                        if (result.last() != '\n') result.append('\n')
                        if (result.length > DocumentReader.MAX_TEXT) throw ReadingException("El texto extraído del PDF es demasiado grande.")
                    }
                }
            }
            if (result.isNotEmpty() && result.last() != '\n') result.append('\n')
            if (result.isNotEmpty() && result.last() != '\n') result.append('\n')
        }
        return result.toString().trim().also {
            if (it.isBlank()) throw ReadingException("Este PDF no contiene texto extraíble. Si es un escaneo, necesita OCR.")
        }
    }

    fun render(viewport: PdfViewport, deliver: (PdfFrame) -> Unit) {
        for (request in viewport.requests) renderPage(request, deliver)
    }

    private fun renderPage(viewport: PdfPageRequest, deliver: (PdfFrame) -> Unit) {
        DocumentReader.checkCancelled()
        renderer.openPage(viewport.page).use { page ->
            if (viewport.preview) {
                // Match the visual weight of the first detail tiles while limiting memory use.
                val scale = minOf(1.5, kotlin.math.sqrt(786_432.0 / (page.width.toDouble() * page.height))).toFloat()
                val bounds = android.graphics.RectF(0f, 0f, page.width.toFloat(), page.height.toFloat())
                deliver(rasterize(page, null, bounds, scale))
            }
            for (key in viewport.tiles) {
                DocumentReader.checkCancelled()
                val left = key.column * PDF_TILE_SIZE / viewport.scale
                val top = key.row * PDF_TILE_SIZE / viewport.scale
                val right = minOf(page.width.toFloat(), (key.column + 1) * PDF_TILE_SIZE / viewport.scale)
                val bottom = minOf(page.height.toFloat(), (key.row + 1) * PDF_TILE_SIZE / viewport.scale)
                if (right > left && bottom > top) {
                    deliver(rasterize(page, key, android.graphics.RectF(left, top, right, bottom), viewport.scale))
                }
            }
        }
    }

    private fun rasterize(page: PdfRenderer.Page, key: PdfTileKey?, bounds: android.graphics.RectF, scale: Float): PdfFrame {
        DocumentReader.checkCancelled()
        val width = ceil(bounds.width() * scale).toInt().coerceAtLeast(1)
        val height = ceil(bounds.height() * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val matrix = Matrix().apply {
                setValues(floatArrayOf(
                    scale, 0f, -bounds.left * scale,
                    0f, scale, -bounds.top * scale,
                    0f, 0f, 1f
                ))
            }
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val exactBounds = if (key == null) bounds else android.graphics.RectF(
                bounds.left, bounds.top, bounds.left + width / scale, bounds.top + height / scale
            )
            return PdfFrame(page.index, key, bitmap, exactBounds)
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    fun renderPageBitmap(index: Int, scale: Float = 2f): Bitmap {
        DocumentReader.checkCancelled()
        return renderer.openPage(index).use { page ->
            val bounds = android.graphics.RectF(0f, 0f, page.width.toFloat(), page.height.toFloat())
            rasterize(page, null, bounds, scale).bitmap
        }
    }

    override fun close() {
        try { renderer.close() } finally { file.delete() }
    }
}
