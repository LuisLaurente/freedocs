package com.example.lectorsimple

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView

/** Reflowable EPUB surface: every chapter flows into one continuous scroll, no page buttons. */
class EpubReaderView(
    context: Context,
    private val chapters: List<EpubChapter>,
    savedState: Bundle? = null,
    darkMode: Boolean = false,
    private val onDarkModeChanged: (Boolean) -> Unit = {}
) : LinearLayout(context) {
    private enum class Theme { LIGHT, SEPIA, DARK }

    private var fontSp = (savedState?.getFloat(KEY_FONT, 20f) ?: 20f).coerceIn(16f, 34f)
    private var lineSpacing = (savedState?.getFloat(KEY_SPACING, 1.35f) ?: 1.35f).coerceIn(1.0f, 2.0f)
    private var pageMargin = (savedState?.getInt(KEY_MARGIN, 22) ?: 22).coerceIn(12, 40)
    private var theme = savedState?.getString(KEY_THEME)?.let { runCatching { Theme.valueOf(it) }.getOrNull() }
        ?: if (darkMode) Theme.DARK else Theme.LIGHT
    private var restoreChapter = (savedState?.getInt(KEY_CHAPTER, 0) ?: 0).coerceIn(0, chapters.lastIndex)
    private var restoreOffset = savedState?.getInt(KEY_SCROLL, 0) ?: 0
    private var restorePending = savedState != null
    private val list = ListView(context)
    private val chapterLabel = TextView(context)
    private lateinit var toolbar: LinearLayout
    private lateinit var decreaseFont: Button
    private lateinit var increaseFont: Button
    private var background = Color.WHITE
    private var foreground = Color.BLACK

    private val adapter = object : BaseAdapter() {
        override fun getCount() = chapters.size
        override fun getItem(position: Int) = chapters[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? LinearLayout ?: LinearLayout(context).apply {
                orientation = VERTICAL
                addView(TextView(context).apply {
                    textSize = 22f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                }, LayoutParams(-1, -2))
                addView(TextView(context), LayoutParams(-1, -2))
            }
            val title = row.getChildAt(0) as TextView
            val body = row.getChildAt(1) as TextView
            title.text = chapters[position].title
            title.setTextColor(foreground)
            title.setPadding(dp(pageMargin), dp(if (position == 0) 12 else 36), dp(pageMargin), dp(8))
            body.text = chapters[position].text
            body.setTextColor(foreground)
            body.textSize = fontSp
            body.setLineSpacing(0f, lineSpacing)
            body.setPadding(dp(pageMargin), dp(4), dp(pageMargin), dp(if (position == chapters.lastIndex) 48 else 8))
            return row
        }
    }

    init {
        orientation = VERTICAL
        toolbar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        toolbar.addView(action("Contenido") { showContents() }, LayoutParams(0, -2, 1f))
        decreaseFont = action("A−") { changeFont(-1f) }.apply { contentDescription = "Reducir tamaño del texto" }
        increaseFont = action("A+") { changeFont(1f) }.apply { contentDescription = "Aumentar tamaño del texto" }
        toolbar.addView(decreaseFont, LayoutParams(dp(52), -2).apply { marginStart = dp(8) })
        toolbar.addView(increaseFont, LayoutParams(dp(52), -2).apply { marginStart = dp(6) })
        toolbar.addView(action("Ajustes") { showSettings() }, LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        addView(toolbar, LayoutParams(-1, -2))

        list.divider = null
        list.dividerHeight = 0
        list.adapter = adapter
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) = Unit
            override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) = updateLabel()
        })
        addView(list, LayoutParams(-1, 0, 1f))

        chapterLabel.gravity = Gravity.CENTER
        chapterLabel.textSize = 14f
        chapterLabel.setPadding(0, dp(8), 0, dp(10))
        addView(chapterLabel, LayoutParams(-1, -2))
        applyTheme()
        updateLabel()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (restorePending && list.height > 0) {
            restorePending = false
            list.setSelectionFromTop(restoreChapter, -restoreOffset)
        }
    }

    fun savePosition(): Bundle = Bundle().apply {
        val pending = restorePending
        putInt(KEY_CHAPTER, if (pending) restoreChapter else list.firstVisiblePosition)
        putInt(KEY_SCROLL, if (pending) restoreOffset else -(list.getChildAt(0)?.top ?: 0))
        putFloat(KEY_FONT, fontSp)
        putFloat(KEY_SPACING, lineSpacing)
        putInt(KEY_MARGIN, pageMargin)
        putString(KEY_THEME, theme.name)
    }

    fun setDarkMode(enabled: Boolean) {
        theme = if (enabled) Theme.DARK else Theme.LIGHT
        applyTheme()
    }

    private fun updateLabel() {
        val index = list.firstVisiblePosition.coerceIn(0, chapters.lastIndex)
        chapterLabel.text = "Capítulo ${index + 1} de ${chapters.size}"
    }

    private fun showContents() {
        AlertDialog.Builder(context)
            .setTitle("Contenido")
            .setSingleChoiceItems(chapters.mapIndexed { i, chapter -> "${i + 1}. ${chapter.title}" }.toTypedArray(),
                list.firstVisiblePosition) { dialog, which ->
                list.setSelectionFromTop(which, 0)
                dialog.dismiss()
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    private fun showSettings() {
        val panel = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(22), dp(8), dp(22), dp(8)) }
        val themes = RadioGroup(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
        val choices = listOf("Claro" to Theme.LIGHT, "Sepia" to Theme.SEPIA, "Oscuro" to Theme.DARK)
        choices.forEach { (label, value) ->
            themes.addView(RadioButton(context).apply { text = label; id = value.ordinal + 1; isChecked = theme == value })
        }
        panel.addView(TextView(context).apply { text = "Tema"; textSize = 16f })
        panel.addView(themes)
        val fontLabel = TextView(context)
        val fontSeek = SeekBar(context).apply { max = 18; progress = fontSp.toInt() - 16 }
        panel.addView(fontLabel); panel.addView(fontSeek)
        val spacingLabel = TextView(context)
        val spacingSeek = SeekBar(context).apply { max = 10; progress = ((lineSpacing - 1f) * 10).toInt() }
        panel.addView(spacingLabel); panel.addView(spacingSeek)
        val marginLabel = TextView(context)
        val marginSeek = SeekBar(context).apply { max = 28; progress = pageMargin - 12 }
        panel.addView(marginLabel); panel.addView(marginSeek)
        fun labels() {
            fontLabel.text = "Tamaño del texto: ${fontSp.toInt()} sp"
            spacingLabel.text = "Espaciado: ${"%.1f".format(lineSpacing)}"
            marginLabel.text = "Margen de lectura: ${pageMargin} dp"
        }
        labels()
        fontSeek.setOnSeekBarChangeListener(seekListener { fontSp = (it + 16).toFloat(); labels() })
        spacingSeek.setOnSeekBarChangeListener(seekListener { lineSpacing = 1f + it / 10f; labels() })
        marginSeek.setOnSeekBarChangeListener(seekListener { pageMargin = it + 12; labels() })
        val dialog = AlertDialog.Builder(context).setTitle("Ajustes de lectura").setView(panel)
            .setPositiveButton("Listo") { _, _ -> applyTypography() }
            .setNegativeButton("Cancelar", null).create()
        themes.setOnCheckedChangeListener { _, checked ->
            val selected = choices.firstOrNull { it.second.ordinal + 1 == checked }?.second ?: theme
            val wasDark = theme == Theme.DARK
            theme = selected
            applyTheme()
            if (wasDark != (theme == Theme.DARK)) onDarkModeChanged(theme == Theme.DARK)
        }
        dialog.show()
    }

    private fun seekListener(onProgress: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = onProgress(progress)
        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    }

    private fun changeFont(delta: Float) {
        fontSp = (fontSp + delta).coerceIn(16f, 34f)
        applyTypography()
    }

    private fun applyTypography() {
        decreaseFont.isEnabled = fontSp > 16f
        increaseFont.isEnabled = fontSp < 34f
        // Keep the same spot on screen while row heights change.
        val first = list.firstVisiblePosition
        val top = list.getChildAt(0)?.top ?: 0
        adapter.notifyDataSetChanged()
        list.setSelectionFromTop(first, top)
    }

    private fun applyTheme() {
        val (bg, fg, secondary, button) = when (theme) {
            Theme.LIGHT -> Quad(Color.rgb(250, 249, 246), Color.rgb(42, 40, 36), Color.rgb(100, 96, 88), Color.WHITE)
            Theme.SEPIA -> Quad(Color.rgb(244, 235, 215), Color.rgb(71, 57, 39), Color.rgb(117, 93, 61), Color.rgb(236, 224, 196))
            Theme.DARK -> Quad(Color.rgb(28, 29, 31), Color.rgb(232, 220, 195), Color.rgb(190, 177, 151), Color.rgb(44, 46, 49))
        }
        background = bg
        foreground = fg
        setBackgroundColor(bg)
        list.setBackgroundColor(bg)
        chapterLabel.setTextColor(secondary)
        for (i in 0 until toolbar.childCount) (toolbar.getChildAt(i) as? Button)?.let {
            ReaderButtonStyle.apply(it, fg, button, radiusDp = 16, heightDp = 44, textSp = 15f)
        }
        adapter.notifyDataSetChanged()
    }

    private fun action(label: String, click: () -> Unit) = Button(context).apply {
        text = label
        setOnClickListener { click() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private data class Quad(val first: Int, val second: Int, val third: Int, val fourth: Int)

    companion object {
        private const val KEY_CHAPTER = "chapter"
        private const val KEY_SCROLL = "scroll"
        private const val KEY_FONT = "font"
        private const val KEY_SPACING = "spacing"
        private const val KEY_MARGIN = "margin"
        private const val KEY_THEME = "theme"
    }
}
