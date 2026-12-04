package com.example.lectorsimple

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

enum class WordViewMode { HOJA, MOVIL }

class MainActivity : Activity() {
    private lateinit var rootView: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var modeBar: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var chrome: LinearLayout
    private lateinit var btnHoja: Button
    private lateinit var btnMovil: Button
    private lateinit var title: TextView
    private var pageLabel: TextView? = null
    private lateinit var btnDarkMode: ImageButton
    private lateinit var btnOpenIcon: ImageButton
    private lateinit var subtitle: TextView
    private var pagePill: View? = null
    private lateinit var btnOpen: Button
    private lateinit var btnFullscreen: ImageButton
    private var isFullscreenReading = false
    private var homeShown = false
    private val recents by lazy {
        RecentStore(this) { value ->
            try { contentResolver.releasePersistableUriPermission(Uri.parse(value), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: Exception) { /* Grant already gone. */ }
        }
    }
    private var fullscreenChromeVisible = true
    private val fullscreenHandler = Handler(Looper.getMainLooper())
    private val hideFullscreenChrome = Runnable { setFullscreenChromeVisible(false) }
    private var darkMode = false
    private val worker = ReaderWorker.executor
    private val generation = AtomicInteger()
    private var loading: Future<*>? = null
    private var rendering: Future<*>? = null
    private var frameVersion = 0
    // Bound decoded tiles waiting for the UI, independently of the worker speed.
    private val pendingBitmaps = Semaphore(2)
    // The worker exclusively owns the PDF session, including disposal.
    private var session: PdfSession? = null
    private var pdfView: PdfZoomView? = null
    private var wordView: WordZoomView? = null
    private var epubView: EpubReaderView? = null
    private var currentDocument: LocalDocument? = null
    private var currentWordText: String? = null
    private var uri: Uri? = null
    private var page = 0
    private var pageCount = 0
    private var wordMode = WordViewMode.HOJA
    private var savedHojaState: Bundle? = null
    private var savedMovilState: Bundle? = null
    private var pendingState: Bundle? = null
    private var pendingEpubState: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // Android displays the launch theme until the first frame; no extra Activity or delay.
        setTheme(R.style.Theme_LectorSimple)
        super.onCreate(savedInstanceState)
        darkMode = getSharedPreferences("reader_settings", MODE_PRIVATE).getBoolean("dark_mode", false)
        buildScreen()
        val restoredUri = savedInstanceState?.getString("uri")
        if (restoredUri != null) {
            pendingState = savedInstanceState.getBundle("position")
            savedHojaState = savedInstanceState.getBundle("hoja_position")
            savedMovilState = savedInstanceState.getBundle("movil_position")
            pendingEpubState = savedInstanceState.getBundle("epub_position")
            page = savedInstanceState.getInt("page", 0)
            savedInstanceState.getString("word_mode")?.let { modeStr ->
                wordMode = try { WordViewMode.valueOf(modeStr) } catch (_: Exception) { WordViewMode.HOJA }
            }
            openDocument(Uri.parse(restoredUri), restoring = true)
        } else {
            openIncomingDocument(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIncomingDocument(intent)
    }

    private fun openIncomingDocument(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val incoming = intent.data ?: return
        openDocument(incoming)
    }

    private fun buildScreen() {
        rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        rootView.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(safe.left, safe.top + dp(8), safe.right, safe.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop + dp(8),
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        title = TextView(this).apply {
            text = "Lector simple"
            textSize = 22f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitle = TextView(this).apply {
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        btnOpen = Button(this).apply {
            text = "Abrir archivo"
            setIcon(iconDrawable(R.drawable.ic_folder, Color.WHITE), false)
            setOnClickListener { chooseDocument() }
        }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(6), dp(12), dp(10))
        }
        fun iconButton(icon: Int, description: String, onClick: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            contentDescription = description
            scaleType = ImageView.ScaleType.CENTER
            background = null
            setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
        }
        btnOpenIcon = iconButton(R.drawable.ic_folder, "Abrir archivo") { chooseDocument() }.apply { visibility = View.GONE }
        btnDarkMode = iconButton(R.drawable.ic_moon, "Modo oscuro") {
            darkMode = !darkMode
            getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("dark_mode", darkMode).apply()
            epubView?.setDarkMode(darkMode)
            applyAppearance()
            if (homeShown) showHome()
        }
        btnFullscreen = iconButton(R.drawable.ic_fullscreen, "Entrar en pantalla completa") {
            setFullscreenReading(!isFullscreenReading)
        }.apply { isEnabled = false }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(title, LinearLayout.LayoutParams(-2, -2))
            addView(subtitle, LinearLayout.LayoutParams(-2, -2))
        }
        topBar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        for (icon in listOf(btnOpenIcon, btnFullscreen, btnDarkMode))
            topBar.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))

        // Barra conmutadora "Hoja | Móvil" para documentos Word
        modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            minimumHeight = dp(56)
        }
        btnHoja = Button(this).apply {
            text = "Hoja"
            setOnClickListener { switchWordMode(WordViewMode.HOJA) }
        }
        btnMovil = Button(this).apply {
            text = "Móvil (Texto)"
            setOnClickListener { switchWordMode(WordViewMode.MOVIL) }
        }
        modeBar.addView(btnHoja, LinearLayout.LayoutParams(0, -2, 1f))
        modeBar.addView(btnMovil, LinearLayout.LayoutParams(0, -2, 1f))

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chrome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar, LinearLayout.LayoutParams(-1, -2))
            addView(modeBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(10)) })
        }
        // Layers: the document fills the area and the header floats above it, so the page
        // can use the whole screen when the header is hidden.
        val frame = FrameLayout(this)
        frame.addView(content, FrameLayout.LayoutParams(-1, -1).apply { topMargin = 0 })
        frame.addView(chrome, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        rootView.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        chrome.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (!isFullscreenReading) setContentTopMargin(bottom - top)
        }
        setContentView(rootView)
        applyAppearance()
        rootView.requestApplyInsets()
        showHome()
    }

    /** Puts a small icon inline with the button label so both stay centered together. */
    private fun Button.setIcon(icon: android.graphics.drawable.Drawable, atEnd: Boolean) {
        val label = (tag as? String) ?: text.toString().trim()
        val spannable = android.text.SpannableStringBuilder()
        val span = android.text.style.ImageSpan(icon, if (Build.VERSION.SDK_INT >= 29) android.text.style.ImageSpan.ALIGN_CENTER else android.text.style.ImageSpan.ALIGN_BOTTOM)
        if (atEnd) { spannable.append(label).append("  ").append("​"); spannable.setSpan(span, spannable.length - 1, spannable.length, 0) }
        else { spannable.append("​").append("  ").append(label); spannable.setSpan(span, 0, 1, 0) }
        text = spannable
        tag = label
    }

    private fun iconDrawable(res: Int, color: Int) = getDrawable(res)!!.mutate().apply {
        setTint(color)
        setBounds(0, 0, dp(20), dp(20))
    }

    private fun showHome() {
        homeShown = true
        subtitle.visibility = View.GONE
        content.removeAllViews()
        val dim = if (darkMode) Color.rgb(185, 173, 151) else Color.rgb(90, 96, 112)
        val strong = if (darkMode) Color.rgb(218, 204, 178) else Color.rgb(28, 32, 48)
        val chipStroke = if (darkMode) Color.rgb(70, 74, 82) else Color.rgb(221, 218, 210)
        val chipSurface = if (darkMode) Color.rgb(30, 33, 39) else Color.WHITE
        val recent = recents.load().take(4)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_home_illustration) },
                if (recent.isEmpty()) LinearLayout.LayoutParams(dp(160), dp(140)) else LinearLayout.LayoutParams(dp(100), dp(88)))
            addView(TextView(context).apply {
                text = "Abre un documento"; textSize = 28f; setTextColor(strong); gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(if (recent.isEmpty()) 28 else 14) })
            if (recent.isEmpty()) {
                addView(TextView(context).apply {
                    text = "Lee tus archivos en una vista limpia,\ncon zoom y modo oscuro."
                    textSize = 17f; setTextColor(dim); gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f)
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER
                    for (type in listOf("PDF", "EPUB", "DOCX", "DOC")) addView(TextView(context).apply {
                        text = type; textSize = 13f; setTextColor(dim)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setPadding(dp(14), dp(7), dp(14), dp(7))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(20).toFloat(); setColor(chipSurface); setStroke(dp(1), chipStroke)
                        }
                    }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), 0, dp(4), 0) })
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(22) })
            } else {
                addView(TextView(context).apply {
                    text = "Recientes"; textSize = 14f; setTextColor(dim)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(24), dp(22), dp(24), dp(6)) })
                for (item in recent) addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(16).toFloat(); setColor(chipSurface); setStroke(dp(1), chipStroke)
                    }
                    addView(ImageView(context).apply { setImageDrawable(iconDrawable(R.drawable.ic_page, dim)) },
                        LinearLayout.LayoutParams(dp(20), dp(20)))
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(context).apply {
                            text = item.name; textSize = 16f; setTextColor(strong); maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        })
                        if (item.pageCount > 0) addView(TextView(context).apply {
                            text = "Página ${item.page + 1} de ${item.pageCount}"; textSize = 13f; setTextColor(dim)
                        })
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
                    setOnClickListener { openDocument(Uri.parse(item.uri), startPage = item.page) }
                    setOnLongClickListener {
                        recents.remove(item.uri); showHome(); true
                    }
                }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(20), dp(4), dp(20), dp(4)) })
            }
            addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
            (btnOpen.parent as? ViewGroup)?.removeView(btnOpen)
            addView(btnOpen, LinearLayout.LayoutParams(-1, dp(56)).apply { setMargins(dp(20), 0, dp(20), 0) })
            addView(TextView(context).apply {
                text = "Pellizca para hacer zoom"; textSize = 15f; setTextColor(dim); gravity = Gravity.CENTER
                setCompoundDrawablesRelativeWithIntrinsicBounds(iconDrawable(R.drawable.ic_expand, dim), null, null, null)
                compoundDrawablePadding = dp(8)
            }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, dp(16), 0, dp(16)) })
        }
        content.addView(column, LinearLayout.LayoutParams(-1, -1))
        btnOpenIcon.visibility = View.GONE
        applyAppearance()
    }

    private fun rememberCurrent() {
        val current = uri ?: return
        if (contentResolver.persistedUriPermissions.none { it.uri == current }) return
        recents.remember(RecentDocument(current.toString(), title.text.toString(), page, pageCount))
    }

    override fun onPause() {
        uri?.let { recents.updatePage(it.toString(), epubView?.savePosition()?.getInt("chapter") ?: page) }
        super.onPause()
    }

    private fun askPage() {
        if (pdfView == null || pageCount < 2) return
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "1 – $pageCount"
            setSingleLine()
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Ir a la página")
            .setView(input)
            .setPositiveButton("Ir") { _, _ ->
                input.text.toString().toIntOrNull()?.let { pdfView?.scrollToPage((it - 1).coerceIn(0, pageCount - 1)) }
            }
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.show()
        input.requestFocus()
    }

    private fun setSubtitle(text: String?) {
        subtitle.text = text
        subtitle.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun chooseDocument() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "application/msword", "application/octet-stream",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/epub+zip"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_OPEN)
    }

    @Deprecated("Platform result API avoids an additional UI dependency.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_OPEN || resultCode != RESULT_OK) return
        val selected = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(selected, data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Some providers only grant access for the current activity/session.
        }
        openDocument(selected)
    }

    private fun openDocument(selected: Uri, restoring: Boolean = false, startPage: Int? = null) {
        val revision = generation.incrementAndGet()
        frameVersion++
        loading?.cancel(true)
        rendering?.cancel(true)
        worker.purge()
        pdfView = null
        wordView = null
        epubView = null
        if (isFullscreenReading) setFullscreenReading(false)
        btnFullscreen.isEnabled = false
        uri = selected
        if (!restoring) {
            page = 0
            pendingState = null
            pendingEpubState = null
            savedHojaState = null
            savedMovilState = null
            wordMode = WordViewMode.HOJA
            if (startPage != null) {
                page = startPage
                pendingEpubState = Bundle().apply { putInt("chapter", startPage) }
            }
        }
        val requestedPage = page
        title.text = "Lector simple"
        setSubtitle(null)
        modeBar.visibility = View.GONE
        showMessage("Abriendo documento…")
        loading = worker.submit {
            closeSession()
            closeCurrentDocument()
            currentWordText = null
            var local: LocalDocument? = null
            try {
                local = DocumentReader.stage(contentResolver, selected, cacheDir)
                DocumentReader.checkCancelled()
                val name = local.name
                currentDocument = local

                if (local.kind == DocumentKind.PDF) {
                    val pdf = PdfSession(local.file)
                    session = pdf
                    // PdfSession owns the file now
                    currentDocument = null
                    val count = pdf.pageCount
                    val selectedPage = requestedPage.coerceIn(0, count - 1)
                    val size = pdf.pageSizes()
                    val restoredPdfText = if (restoring && wordMode == WordViewMode.MOVIL && Build.VERSION.SDK_INT >= 35) {
                        try { pdf.extractText() } catch (_: Exception) { null }
                    } else null
                    if (restoring && wordMode == WordViewMode.MOVIL && restoredPdfText == null) wordMode = WordViewMode.HOJA
                    runOnUiThread {
                        if (generation.get() == revision && !isDestroyed) {
                            title.text = name
                            page = selectedPage
                            pageCount = count
                            modeBar.visibility = if (Build.VERSION.SDK_INT >= 35) View.VISIBLE else View.GONE
                            updateModeButtons()
                            if (restoredPdfText != null) displayPdfAsMobile(restoredPdfText, savedMovilState ?: pendingState)
                            else showPdf(size, pendingState)
                            pendingState = null
                        }
                    }
                } else if (local.kind == DocumentKind.EPUB) {
                    val chapters = DocumentReader.readEpubChapters(local.file)
                    runOnUiThread {
                        if (generation.get() == revision && !isDestroyed) {
                            title.text = name
                            setSubtitle("Libro EPUB")
                            pageCount = chapters.size
                            page = (pendingEpubState?.getInt("chapter", 0) ?: 0).coerceIn(0, chapters.lastIndex)
                            rememberCurrent()
                            modeBar.visibility = View.GONE
                            content.removeAllViews()
                            pdfView = null
                            wordView = null
                            epubView = EpubReaderView(this@MainActivity, chapters, pendingEpubState, darkMode) { enabled ->
                                darkMode = enabled
                                getSharedPreferences("reader_settings", MODE_PRIVATE).edit().putBoolean("dark_mode", enabled).apply()
                                applyAppearance()
                            }
                            content.addView(epubView, LinearLayout.LayoutParams(-1, -1))
                            pendingState = null
                            pendingEpubState = null
                            applyAppearance()
                        }
                    }
                } else {
                    // Documento Word (.doc o .docx)
                    runOnUiThread {
                        if (generation.get() == revision && !isDestroyed) {
                            title.text = name
                            modeBar.visibility = View.VISIBLE
                            updateModeButtons()
                        }
                    }
                    if (wordMode == WordViewMode.HOJA) {
                        displayWordAsHoja(local, requestedPage, revision, name, pendingState ?: savedHojaState)
                        pendingState = null
                    } else {
                        displayWordAsMovil(local, revision, name, pendingState ?: savedMovilState)
                        pendingState = null
                    }
                }
            } catch (failure: Exception) {
                closeSession()
                closeCurrentDocument()
                reportFailure(failure, revision)
            } catch (_: OutOfMemoryError) {
                closeSession()
                closeCurrentDocument()
                reportFailure(ReadingException("El documento necesita demasiada memoria."), revision)
            }
        }
    }

    private fun displayWordAsHoja(local: LocalDocument, requestedPage: Int, revision: Int, docTitle: String, stateToRestore: Bundle?) {
        val sheetTempPdf = File.createTempFile("reader-sheet-", ".pdf", cacheDir)
        try {
            LibreOfficeEngine.convertWordToPdf(this@MainActivity, local.file, sheetTempPdf)
            DocumentReader.checkCancelled()
            val pdf = PdfSession(sheetTempPdf)
            session = pdf
            val count = pdf.pageCount
            val selectedPage = requestedPage.coerceIn(0, count - 1)
            val size = pdf.pageSizes()
            runOnUiThread {
                if (generation.get() == revision && !isDestroyed) {
                    title.text = docTitle
                    page = selectedPage
                    pageCount = count
                    modeBar.visibility = View.VISIBLE
                    updateModeButtons()
                    showPdf(size, stateToRestore)
                }
            }
        } catch (t: Throwable) {
            sheetTempPdf.delete()
            throw t
        }
    }

    private fun displayWordAsMovil(local: LocalDocument, revision: Int, docTitle: String, stateToRestore: Bundle?) {
        val text = currentWordText ?: DocumentReader.readWord(local).also { currentWordText = it }
        runOnUiThread {
            if (generation.get() == revision && !isDestroyed) {
                title.text = docTitle
                modeBar.visibility = View.VISIBLE
                updateModeButtons()
                content.removeAllViews()
                pdfView = null
                setSubtitle("Vista de texto móvil")
                rememberCurrent()
                wordView = WordZoomView(this@MainActivity, text, stateToRestore)
                wordView?.setDarkMode(darkMode)
                content.addView(wordView, LinearLayout.LayoutParams(-1, -1))
                applyAppearance()
            }
        }
    }

    private fun switchWordMode(targetMode: WordViewMode) {
        if (wordMode == targetMode) return
        val doc = currentDocument
        if (doc == null) {
            if (session != null) switchPdfMode(targetMode)
            return
        }
        val revision = generation.incrementAndGet()
        frameVersion++
        loading?.cancel(true)
        rendering?.cancel(true)
        worker.purge()

        if (wordMode == WordViewMode.HOJA) {
            savedHojaState = pdfView?.savePosition()
        } else {
            savedMovilState = wordView?.savePosition()
        }
        wordMode = targetMode
        updateModeButtons()

        showMessage(if (targetMode == WordViewMode.HOJA) "Generando vista de hoja…" else "Cargando texto…")
        loading = worker.submit {
            try {
                if (targetMode == WordViewMode.HOJA) {
                    closeSession()
                    displayWordAsHoja(doc, page, revision, doc.name, savedHojaState)
                } else {
                    displayWordAsMovil(doc, revision, doc.name, savedMovilState)
                }
            } catch (failure: Exception) {
                reportFailure(failure, revision)
            }
        }
    }

    private fun switchPdfMode(targetMode: WordViewMode) {
        if (Build.VERSION.SDK_INT < 35) {
            Toast.makeText(this, "La vista móvil de PDF requiere Android 15 (API 35) o superior.", Toast.LENGTH_LONG).show()
            return
        }
        val active = session ?: return
        if (wordMode == WordViewMode.HOJA) savedHojaState = pdfView?.savePosition()
        else savedMovilState = wordView?.savePosition()
        val previousMode = wordMode
        wordMode = targetMode
        val revision = generation.incrementAndGet()
        frameVersion++
        rendering?.cancel(true)
        loading?.cancel(true)
        worker.purge()
        updateModeButtons()
        showMessage(if (targetMode == WordViewMode.MOVIL) "Extrayendo texto del PDF…" else "Abriendo página…")
        loading = worker.submit {
            try {
                if (targetMode == WordViewMode.MOVIL) {
                    val text = active.extractText()
                    runOnUiThread {
                        if (revision == generation.get() && !isDestroyed) displayPdfAsMobile(text, savedMovilState)
                    }
                } else {
                    val size = active.pageSizes()
                    runOnUiThread {
                        if (revision == generation.get() && !isDestroyed) showPdf(size, savedHojaState)
                    }
                }
            } catch (failure: Exception) {
                runOnUiThread {
                    if (revision == generation.get() && !isDestroyed) {
                        wordMode = previousMode
                        updateModeButtons()
                        if (failure is ReadingException) Toast.makeText(this, failure.message, Toast.LENGTH_LONG).show()
                        if (previousMode == WordViewMode.HOJA) {
                            worker.execute { try { val size = active.pageSizes(); runOnUiThread { if (revision == generation.get()) showPdf(size, savedHojaState) } } catch (_: Exception) {} }
                        } else {
                            val existingText = wordView
                            if (existingText != null) { content.removeAllViews(); content.addView(existingText, LinearLayout.LayoutParams(-1, -1)); applyAppearance() }
                        }
                    }
                }
            }
        }
    }

    private fun displayPdfAsMobile(text: String, state: Bundle?) {
        pdfView = null
        content.removeAllViews()
        setSubtitle("Vista de texto móvil")
        wordView = WordZoomView(this, text, state)
        wordView?.setDarkMode(darkMode)
        content.addView(wordView, LinearLayout.LayoutParams(-1, -1))
        modeBar.visibility = View.VISIBLE
        updateModeButtons()
        applyAppearance()
    }

    private fun updateModeButtons() {
        btnHoja.text = "Hoja"
        btnMovil.text = "Texto móvil"
        val selectedBackground = if (darkMode) Color.rgb(51, 77, 105) else Color.rgb(44, 79, 119)
        val selectedText = if (darkMode) Color.rgb(225, 211, 184) else Color.WHITE
        val unselectedText = if (darkMode) Color.rgb(203, 190, 166) else Color.rgb(28, 32, 48)
        modeBar.background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(if (darkMode) Color.rgb(37, 41, 48) else Color.rgb(234, 233, 228))
        }
        for ((button, mode, icon) in listOf(Triple(btnHoja, WordViewMode.HOJA, R.drawable.ic_page),
            Triple(btnMovil, WordViewMode.MOVIL, R.drawable.ic_text))) {
            val selected = wordMode == mode
            val color = if (selected) selectedText else unselectedText
            button.isSelected = selected
            ReaderButtonStyle.apply(button, color, if (selected) selectedBackground else Color.TRANSPARENT,
                outlined = false, radiusDp = 20, heightDp = 48, textSp = 17f)
            button.setIcon(iconDrawable(icon, color), false)
            button.gravity = Gravity.CENTER
        }
    }

    private fun setContentTopMargin(margin: Int) {
        val params = content.layoutParams as FrameLayout.LayoutParams
        if (params.topMargin != margin) { params.topMargin = margin; content.layoutParams = params }
    }

    private fun setFullscreenReading(enabled: Boolean) {
        if (enabled == isFullscreenReading) return
        isFullscreenReading = enabled
        fullscreenHandler.removeCallbacks(hideFullscreenChrome)
        chrome.animate().cancel()
        if (enabled) {
            setContentTopMargin(0)
            chrome.elevation = dp(8).toFloat()
            fullscreenChromeVisible = true
            hideSystemBars()
            setFullscreenChromeVisible(false)
        } else {
            setContentTopMargin(chrome.height)
            chrome.elevation = 0f
            chrome.alpha = 1f
            chrome.visibility = View.VISIBLE
            fullscreenChromeVisible = true
            showSystemBars()
            applyAppearance()
        }
    }

    private fun setFullscreenChromeVisible(visible: Boolean) {
        if (!isFullscreenReading) return
        fullscreenHandler.removeCallbacks(hideFullscreenChrome)
        fullscreenChromeVisible = visible
        btnFullscreen.contentDescription = if (visible) "Salir de pantalla completa" else "Entrar en pantalla completa"
        chrome.animate().cancel()
        if (visible) {
            chrome.visibility = View.VISIBLE
            chrome.animate().alpha(1f).setDuration(150).start()
            fullscreenHandler.postDelayed(hideFullscreenChrome, FULLSCREEN_CHROME_TIMEOUT_MS)
        } else {
            chrome.animate().alpha(0f).setDuration(250).withEndAction {
                if (!fullscreenChromeVisible) chrome.visibility = View.INVISIBLE
            }.start()
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    @Suppress("DEPRECATION")
    private fun showSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_DEFAULT
                controller.show(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = 0
        }
    }

    private var tapDownX = 0f
    private var tapDownY = 0f
    private var tapDownTime = 0L
    private var tapCandidate = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Only a quick single tap reveals the hidden header; pinching or scrolling must not.
        if (isFullscreenReading) when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tapCandidate = true; tapDownX = event.x; tapDownY = event.y; tapDownTime = event.eventTime
            }
            MotionEvent.ACTION_POINTER_DOWN -> tapCandidate = false
            MotionEvent.ACTION_MOVE -> {
                val slop = dp(12)
                if (kotlin.math.abs(event.x - tapDownX) > slop || kotlin.math.abs(event.y - tapDownY) > slop) tapCandidate = false
            }
            MotionEvent.ACTION_UP -> {
                if (tapCandidate && event.eventTime - tapDownTime < 250 && !fullscreenChromeVisible) setFullscreenChromeVisible(true)
                tapCandidate = false
            }
            MotionEvent.ACTION_CANCEL -> tapCandidate = false
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isFullscreenReading && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) setFullscreenReading(false)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isFullscreenReading) hideSystemBars()
    }

    private fun showPdf(sizes: List<Pair<Int, Int>>, restoreState: Bundle? = null) {
        content.removeAllViews()
        wordView = null
        setSubtitle("Vista de hoja · $pageCount ${if (pageCount == 1) "página" else "páginas"}")
        pdfView = PdfZoomView(this, ::renderFrame)
        pdfView?.setDarkMode(darkMode)
        val label = TextView(this).apply {
            textSize = 15f; setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        pageLabel = label
        val counter = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(Color.argb(220, 28, 32, 48)) }
            addView(label)
        }
        pagePill = counter
        val hint = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(Color.rgb(28, 32, 48)) }
            addView(ImageView(context).apply { setImageDrawable(iconDrawable(R.drawable.ic_expand, Color.WHITE)) },
                LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(TextView(context).apply {
                text = "Pellizca para hacer zoom"; textSize = 16f; setTextColor(Color.WHITE)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            animate().alpha(0f).setStartDelay(4000).setDuration(500).withEndAction { visibility = View.GONE }
        }
        val stage = FrameLayout(this).apply {
            addView(pdfView, FrameLayout.LayoutParams(-1, -1))
            addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(68) })
            addView(counter, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(20) })
        }
        content.addView(stage, LinearLayout.LayoutParams(-1, -1))
        pdfView?.onPageChanged = { index ->
            page = index
            label.text = "${index + 1} / $pageCount"
        }
        label.text = "${page + 1} / $pageCount"
        pdfView?.showDocument(sizes, page, restoreState)
        rememberCurrent()
        counter.setOnClickListener { askPage() }
        applyAppearance()
    }

    private fun renderFrame(viewport: PdfViewport) {
        val revision = generation.get()
        val version = frameVersion
        val targetView = pdfView ?: return
        rendering?.cancel(true)
        worker.purge()
        rendering = worker.submit {
            try {
                session?.render(viewport) { image ->
                    try {
                        pendingBitmaps.acquire()
                    } catch (interrupted: InterruptedException) {
                        image.bitmap.recycle()
                        throw InterruptedIOException()
                    }
                    runOnUiThread {
                        try {
                            if (revision == generation.get() && version == frameVersion && !isDestroyed && pdfView === targetView) {
                                targetView.displayFrame(image)
                            } else image.bitmap.recycle()
                        } finally { pendingBitmaps.release() }
                    }
                }
            } catch (failure: Exception) {
                if (failure !is InterruptedIOException && !Thread.currentThread().isInterrupted) reportFailure(failure, revision, version)
            } catch (_: OutOfMemoryError) {
                reportFailure(ReadingException("No hay suficiente memoria para mostrar esta página."), revision, version)
            }
        }
    }

    private fun reportFailure(failure: Exception, revision: Int, version: Int? = null) {
        if (failure is InterruptedIOException || Thread.currentThread().isInterrupted) return
        val message = when {
            failure is ReadingException -> failure.message!!
            failure is SecurityException || failure.javaClass.simpleName.contains("Encrypted") -> "No se pudo abrir el documento. Comprueba sus permisos o si está protegido con contraseña."
            else -> "No se pudo abrir el documento. Puede estar dañado o usar un formato no compatible."
        }
        runOnUiThread {
            if (revision == generation.get() && !isDestroyed && (version == null || version == frameVersion)) {
                if (failure is SecurityException || failure is java.io.FileNotFoundException) uri?.let { recents.remove(it.toString()) }
                generation.incrementAndGet()
                frameVersion++
                rendering?.cancel(true)
                worker.execute {
                    closeSession()
                    closeCurrentDocument()
                }
                pdfView = null
                wordView = null
                modeBar.visibility = View.GONE
                showMessage(message)
            }
        }
    }

    private fun showMessage(message: String) {
        homeShown = false
        content.removeAllViews()
        pageLabel = null
        pagePill = null
        btnOpenIcon.visibility = View.VISIBLE
        content.addView(TextView(this).apply {
            text = message
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }, LinearLayout.LayoutParams(-1, -1))
        applyAppearance()
    }

    @Suppress("DEPRECATION")
    private fun applyAppearance() {
        val background = if (darkMode) Color.rgb(18, 20, 24) else Color.rgb(245, 244, 241)
        val stage = if (darkMode) Color.rgb(18, 20, 24) else Color.rgb(220, 217, 209)
        val foreground = if (darkMode) Color.rgb(218, 204, 178) else Color.rgb(28, 32, 48)
        val buttonSurface = if (darkMode) Color.rgb(30, 33, 39) else Color.WHITE
        val muted = if (darkMode) Color.rgb(185, 173, 151) else Color.rgb(90, 96, 112)
        val primary = if (darkMode) Color.rgb(51, 77, 105) else Color.rgb(44, 79, 119)
        val onPrimary = if (darkMode) Color.rgb(225, 211, 184) else Color.WHITE

        rootView.setBackgroundColor(background)
        chrome.setBackgroundColor(background)
        title.setTextColor(foreground)
        subtitle.setTextColor(muted)
        btnDarkMode.setImageResource(if (darkMode) R.drawable.ic_sun else R.drawable.ic_moon)
        btnDarkMode.contentDescription = if (darkMode) "Modo claro" else "Modo oscuro"
        btnFullscreen.contentDescription = if (isFullscreenReading && fullscreenChromeVisible)
            "Salir de pantalla completa" else "Entrar en pantalla completa"
        for (icon in listOf(btnOpenIcon, btnFullscreen, btnDarkMode)) icon.setColorFilter(foreground)
        btnFullscreen.isEnabled = currentDocument != null || session != null || epubView != null
        btnFullscreen.alpha = if (btnFullscreen.isEnabled) 1f else 0.35f
        btnOpen.setIcon(iconDrawable(R.drawable.ic_folder, onPrimary), false)
        ReaderButtonStyle.apply(btnOpen, onPrimary, primary, outlined = false, radiusDp = 20, heightDp = 56, textSp = 18f)
        (content.getChildAt(0) as? TextView)?.setTextColor(muted)
        content.setBackgroundColor(if (pdfView != null) stage else background)
        updateModeButtons()
        pdfView?.setDarkMode(darkMode)
        wordView?.setDarkMode(darkMode)
        if (Build.VERSION.SDK_INT >= 30) {
            val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (darkMode) 0 else lightBars, lightBars)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (darkMode) {
                window.decorView.systemUiVisibility and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            } else {
                window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    (if (Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
            }
        }
        window.statusBarColor = background
        window.navigationBarColor = background
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("uri", uri?.toString())
        outState.putInt("page", page)
        outState.putString("word_mode", wordMode.name)
        val currentPosition: Bundle? = pdfView?.savePosition() ?: wordView?.savePosition() ?: pendingState
        outState.putBundle("position", currentPosition)
        outState.putBundle("hoja_position", if (wordMode == WordViewMode.HOJA) pdfView?.savePosition() else savedHojaState)
        outState.putBundle("movil_position", if (wordMode == WordViewMode.MOVIL) wordView?.savePosition() else savedMovilState)
        outState.putBundle("epub_position", epubView?.savePosition() ?: pendingEpubState)
    }

    private fun closeSession() {
        val closing = session
        session = null
        closing?.close()
    }

    private fun closeCurrentDocument() {
        val doc = currentDocument
        currentDocument = null
        doc?.file?.delete()
    }

    override fun onDestroy() {
        fullscreenHandler.removeCallbacks(hideFullscreenChrome)
        generation.incrementAndGet()
        loading?.cancel(true)
        rendering?.cancel(true)
        worker.purge()
        worker.execute {
            closeSession()
            closeCurrentDocument()
        }
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    companion object {
        private const val REQUEST_OPEN = 1001
        private const val FULLSCREEN_CHROME_TIMEOUT_MS = 3500L
    }
}
