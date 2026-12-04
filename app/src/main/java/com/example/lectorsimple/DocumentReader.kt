package com.example.lectorsimple

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import org.apache.poi.hwpf.HWPFDocument
import org.apache.poi.hwpf.HWPFOldDocument
import org.apache.poi.hwpf.OldWordFileFormatException
import org.apache.poi.hwpf.usermodel.Range
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.util.IOUtils
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

data class LocalDocument(val file: File, val name: String, val kind: DocumentKind)
data class EpubChapter(val title: String, val text: String)

/** Runs on the reader's single worker. Files are private and never sent to a server. */
object DocumentReader {
    const val MAX_TEXT = 1_000_000
    const val MAX_XML_BYTES = 8L * 1024 * 1024
    const val MAX_WORD_BYTES = 12L * 1024 * 1024
    const val MAX_FILE_BYTES = 100L * 1024 * 1024
    private const val WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val STRICT_WORD_NS = "http://purl.oclc.org/ooxml/wordprocessingml/main"
    private var cachePrepared = false

    @Synchronized
    private fun prepareCache(cacheDir: File) {
        if (cachePrepared) return
        // Only once per process: remove reader files left behind by a killed process.
        cacheDir.listFiles { file -> file.isFile && (
            (file.name.startsWith("reader-") && file.name.endsWith(".bin")) ||
            (file.name.startsWith("reader-fonts-") && file.name.endsWith(".docx")) ||
            (file.name.startsWith("reader-sheet-") && file.name.endsWith(".pdf")) ||
            (file.name.startsWith("reader-edited-") && file.name.endsWith(".pdf")) ||
            (file.name.startsWith("reader-export-") && file.name.endsWith(".pdf"))
        ) }
            ?.forEach { it.delete() }
        cachePrepared = true
    }

    fun stage(resolver: ContentResolver, uri: Uri, cacheDir: File): LocalDocument {
        prepareCache(cacheDir)
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "Documento"
        val file = File.createTempFile("reader-", ".bin", cacheDir)
        try {
            val stream = resolver.openInputStream(uri) ?: throw ReadingException("No se pudo leer el archivo.")
            stream.use { source ->
                file.outputStream().use { target ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        checkCancelled()
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_FILE_BYTES) throw ReadingException("El archivo supera el límite de 100 MB.")
                        target.write(buffer, 0, count)
                    }
                }
            }
            val header = ByteArray(1024)
            val count = file.inputStream().use { it.read(header) }.coerceAtLeast(0)
            val kind = identify(file, header.copyOf(count))
            if ((kind == DocumentKind.DOC || kind == DocumentKind.DOCX) && file.length() > MAX_WORD_BYTES) {
                throw ReadingException("El archivo Word supera el límite de 12 MB.")
            }
            return LocalDocument(file, name, kind)
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    fun identify(header: ByteArray): DocumentKind = DocumentSignature.identify(header)

    private fun identify(file: File, header: ByteArray): DocumentKind {
        val kind = identify(header)
        if (kind != DocumentKind.DOCX) return kind
        val epub = try {
            ZipFile(file).use { zip ->
                val mime = zip.getEntry("mimetype")?.let { entry ->
                    if (entry.size > 128) null else zip.getInputStream(entry).use { input ->
                        val sample = ByteArray(129)
                        val count = input.read(sample).coerceAtLeast(0)
                        if (count > 128) null else sample.copyOf(count).toString(Charsets.US_ASCII).trim()
                    }
                }
                mime == "application/epub+zip" || zip.getEntry("META-INF/container.xml") != null
            }
        } catch (_: Exception) { false }
        return if (epub) DocumentKind.EPUB else kind
    }

    fun readWord(document: LocalDocument): String = when (document.kind) {
        DocumentKind.DOCX -> readDocx(document.file)
        DocumentKind.DOC -> readDoc(document.file)
        DocumentKind.EPUB -> throw ReadingException("El archivo es EPUB, no Word.")
        else -> throw ReadingException("El archivo no es un documento Word.")
    }.ifBlank { "Este documento no contiene texto legible." }

    fun readEpub(file: File): String = readEpubChapters(file).joinToString("\n\n") { it.text }

    fun readEpubChapters(file: File): List<EpubChapter> = ZipFile(file).use { zip ->
        val container = zip.getEntry("META-INF/container.xml")
            ?: throw ReadingException("El EPUB no contiene META-INF/container.xml.")
        val packagePath = zip.getInputStream(container).use { input ->
            val parser = epubXmlParser(input)
            var found: String? = null
            while (found == null && parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.DOCDECL) throw ReadingException("El EPUB contiene XML no compatible.")
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "rootfile") {
                    found = parser.getAttributeValue(null, "full-path")
                }
            }
            found
        } ?: throw ReadingException("El EPUB no indica su archivo de contenido.")

        val packageEntry = zip.getEntry(normalizeEpubPath(packagePath))
            ?: throw ReadingException("No se encontró el paquete OPF del EPUB.")
        val packageDirectory = packageEntry.name.substringBeforeLast('/', "")
        val manifest = LinkedHashMap<String, Pair<String, String>>()
        val spine = mutableListOf<String>()
        zip.getInputStream(packageEntry).use { input ->
            val parser = epubXmlParser(input)
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.DOCDECL) throw ReadingException("El EPUB contiene XML no compatible.")
                if (parser.eventType != XmlPullParser.START_TAG) continue
                when (parser.name) {
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id")
                        val href = parser.getAttributeValue(null, "href")
                        val mediaType = parser.getAttributeValue(null, "media-type")
                        if (!id.isNullOrBlank() && !href.isNullOrBlank() && !mediaType.isNullOrBlank()) {
                            manifest[id] = href to mediaType
                        }
                    }
                    "itemref" -> parser.getAttributeValue(null, "idref")?.let(spine::add)
                }
            }
        }
        if (spine.isEmpty()) throw ReadingException("El EPUB no contiene capítulos en su orden de lectura.")

        val result = mutableListOf<EpubChapter>()
        var totalChars = 0
        for (id in spine) {
            checkCancelled()
            val item = manifest[id] ?: continue
            if (item.second != "application/xhtml+xml" && item.second != "text/html") continue
            val chapterPath = normalizeEpubPath(listOf(packageDirectory, item.first).filter { it.isNotEmpty() }.joinToString("/"))
            val chapter = zip.getEntry(chapterPath) ?: continue
            val fallbackTitle = chapter.name.substringAfterLast('/').substringBeforeLast('.')
                .replace('_', ' ').replace('-', ' ').ifBlank { "Capítulo ${result.size + 1}" }
            val parsed = zip.getInputStream(chapter).use { readEpubChapter(it, fallbackTitle) }
            if (parsed.text.isNotBlank()) {
                result += parsed
                totalChars += parsed.text.length
                if (totalChars > MAX_TEXT) throw ReadingException("El texto extraído del EPUB es demasiado grande.")
            }
        }
        result.also { if (it.isEmpty()) throw ReadingException("No se encontró texto legible en los capítulos del EPUB.") }
    }

    private fun epubXmlParser(input: InputStream): XmlPullParser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        setInput(LimitedInputStream(input, MAX_XML_BYTES), null)
    }

    private fun readEpubChapter(input: InputStream, fallbackTitle: String): EpubChapter {
        val parser = epubXmlParser(input)
        val result = StringBuilder()
        val titleText = StringBuilder()
        var titleDepth = -1
        var titleTag = ""
        var titleDone = false
        var skipDepth = 0
        val blockTags = setOf("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "pre", "tr")
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            checkCancelled()
            when (parser.eventType) {
                XmlPullParser.DOCDECL -> throw ReadingException("El EPUB contiene XML no compatible.")
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.lowercase()
                    if (skipDepth > 0) { skipDepth++; continue }
                    if (!titleDone && titleDepth < 0 && (tag == "title" || tag in setOf("h1", "h2", "h3", "h4", "h5", "h6"))) {
                        titleDepth = parser.depth
                        titleTag = tag
                    }
                    if (tag in setOf("script", "style", "svg", "nav", "math")) { skipDepth = 1; continue }
                    if (tag in blockTags || tag == "br") appendLineBreak(result)
                    if ((tag == "td" || tag == "th") && result.isNotEmpty() && result.last() != '\n' && result.last() != '\t') result.append('\t')
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (skipDepth == 0) {
                    if (titleTag != "title" || parser.depth != titleDepth) result.append(parser.text)
                    if (titleDepth >= 0) titleText.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    if (skipDepth > 0) { skipDepth--; continue }
                    if (titleDepth == parser.depth) { titleDepth = -1; titleDone = true; titleTag = "" }
                    if (parser.name.lowercase() in blockTags) appendLineBreak(result)
                }
            }
            if (result.length > MAX_TEXT) throw ReadingException("El texto extraído del EPUB es demasiado grande.")
        }
        val text = result.toString()
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n[ \\t]+"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        return EpubChapter(titleText.toString().replace(Regex("\\s+"), " ").trim().ifBlank { fallbackTitle }, text)
    }

    private fun appendLineBreak(text: StringBuilder) {
        if (text.isNotEmpty() && text.last() != '\n') text.append('\n')
    }

    private fun normalizeEpubPath(path: String): String {
        val clean = path.substringBefore('#').substringBefore('?')
        val decoded = try { URLDecoder.decode(clean.replace("+", "%2B"), StandardCharsets.UTF_8.name()) } catch (_: Exception) { clean }
        val parts = ArrayDeque<String>()
        decoded.replace('\\', '/').split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(part)
            }
        }
        return parts.joinToString("/")
    }

    private fun readDocx(file: File): String = ZipFile(file).use { zip ->
        val entry = zip.getEntry("word/document.xml")
            ?: throw ReadingException("El archivo no contiene un documento Word válido.")
        if (entry.size > MAX_XML_BYTES) throw ReadingException("El contenido Word es demasiado grande.")
        zip.getInputStream(entry).use { parseDocx(it) }
    }

    internal fun parseDocx(input: InputStream, parser: XmlPullParser = Xml.newPullParser()): String {
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(LimitedInputStream(input, MAX_XML_BYTES), null)
        val result = StringBuilder()
        var inText = false
        var inCell = false
        var seenDocument = false
        while (true) {
            checkCancelled()
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            val wordTag = parser.namespace == WORD_NS || parser.namespace == STRICT_WORD_NS
            when (event) {
                XmlPullParser.DOCDECL -> throw ReadingException("El documento contiene XML no compatible.")
                XmlPullParser.START_TAG -> {
                    if (!seenDocument) {
                        if (!wordTag || parser.name != "document") throw ReadingException("El archivo no contiene un documento Word válido.")
                        seenDocument = true
                    }
                    if (wordTag) when (parser.name) {
                    "t" -> inText = true
                    "tc" -> inCell = true
                    "tab" -> result.append('\t')
                    "br", "cr" -> result.append('\n')
                    }
                }
                XmlPullParser.TEXT -> if (inText) result.append(parser.text)
                XmlPullParser.END_TAG -> if (wordTag) when (parser.name) {
                    "t" -> inText = false
                    "p" -> result.append(if (inCell) "\n" else "\n\n")
                    "tc" -> { result.append('\t'); inCell = false }
                    "tr" -> result.append('\n')
                }
            }
            if (result.length > MAX_TEXT) throw ReadingException("El documento contiene demasiado texto.")
        }
        if (!seenDocument) throw ReadingException("El archivo no contiene un documento Word válido.")
        return result.toString().trim()
    }

    private fun readDoc(file: File): String {
        // Bound allocations declared by untrusted binary records as well as physical file size.
        IOUtils.setByteArrayMaxOverride(16 * 1024 * 1024)
        POIFSFileSystem(file, true).use { fs ->
            if (fs.root.hasEntry("EncryptedPackage")) throw ReadingException("El documento está protegido con contraseña.")
            if (!fs.root.hasEntry("WordDocument")) throw ReadingException("El archivo no es un documento Word válido.")
            fs.createDocumentInputStream("WordDocument").use { stream ->
                val header = ByteArray(12)
                stream.readFully(header)
                if ((header[11].toInt() and 1) != 0) throw ReadingException("El documento está protegido con contraseña.")
            }
            val text = try {
                HWPFDocument(fs.root).use { document -> checkedText(document.range.text()) }
            } catch (_: OldWordFileFormatException) {
                HWPFOldDocument(fs.root).use { document -> checkedText(document.range.text()) }
            }
            return cleanWordText(Range.stripFields(text))
        }
    }

    private fun checkedText(text: String): String {
        checkCancelled()
        if (text.length > MAX_TEXT) throw ReadingException("El documento contiene demasiado texto.")
        return text
    }

    internal fun cleanWordText(text: String): String = WordText.clean(text)

    fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }
}
