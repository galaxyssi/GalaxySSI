package com.galaxyssi.chat

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.text.SpannableString
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.URI

/** Render literal text using system fonts. Never interpret markup or retrieve linked resources. */
internal object AgentTextPdf {
    private const val WIDTH = 448
    private const val HEIGHT = 792
    private const val PAD = 24
    private const val TOP = 64
    private const val BOTTOM = HEIGHT - 32
    private val accent = Color.rgb(0, 106, 92)
    private val url = Regex("""https?://[^\s<>"｜，。；、）]+""", RegexOption.IGNORE_CASE)
    private data class Link(val page: Int, val rect: PDRectangle, val target: String)

    fun render(text: String, title: String, output: OutputStream, plain: Boolean = false) {
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13f; color = Color.rgb(25, 43, 53) }
        val heading = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15f; color = accent; isFakeBoldText = true }
        val name = TextUtils.ellipsize(title, heading, 344f, TextUtils.TruncateAt.END).toString()
        val links = mutableListOf<Link>()
        val buffer = ByteArrayOutputStream()
        val doc = PdfDocument()
        var page: PdfDocument.Page? = null
        var number = 0
        var y = TOP
        fun next() {
            page?.let(doc::finishPage)
            page = null
            if (number >= 300) throw IOException("Too many pages for one PDF export")
            val current = doc.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, ++number).create())
            page = current
            val canvas = current.canvas
            if (plain) {
                y = TOP
                return
            }
            canvas.drawText(name, PAD.toFloat(), 34f, heading)
            canvas.drawText(number.toString(), WIDTH - PAD - heading.measureText(number.toString()), 34f, heading)
            canvas.drawLine(24f, 47f, WIDTH - 24f, 47f, heading)
            y = TOP
        }
        try {
            next()
            for (line in text.lineSequence()) {
                if (line.isBlank()) {
                    if (y > TOP) y += 8
                    continue
                }
                val styled = SpannableString(line)
                val targets = url.findAll(line).mapNotNull { match ->
                    val raw = match.value.trimEnd('.', ',', ';', '!', '?')
                    val uri = runCatching { URI(raw) }.getOrNull() ?: return@mapNotNull null
                    if (uri.host.isNullOrEmpty() || uri.userInfo != null) return@mapNotNull null
                    val start = match.range.first
                    val end = start + raw.length
                    styled.setSpan(ForegroundColorSpan(accent), start, end, 0)
                    styled.setSpan(UnderlineSpan(), start, end, 0)
                    Triple(start, end, uri.toASCIIString())
                }.toList()
                val layout = StaticLayout.Builder.obtain(styled, 0, styled.length, body, WIDTH - PAD * 2)
                    .setIncludePad(false).setLineSpacing(3f, 1f).build()
                // Keep a short numbered entry and its source together when moving to the next page.
                if (y > TOP && layout.height <= BOTTOM - TOP && layout.height + y > BOTTOM) next()
                var first = 0
                var linkIndex = 0
                while (first < layout.lineCount) {
                    val top = layout.getLineTop(first)
                    var end = first
                    while (end < layout.lineCount && layout.getLineBottom(end) - top + y <= BOTTOM) end++
                    if (end == first) {
                        if (y == TOP) throw IOException("A line cannot fit on a PDF page")
                        next()
                        continue
                    }
                    val height = layout.getLineBottom(end - 1) - top
                    val canvas = requireNotNull(page).canvas
                    canvas.save()
                    canvas.clipRect(PAD, y, WIDTH - PAD, y + height)
                    canvas.translate(PAD.toFloat(), (y - top).toFloat())
                    layout.draw(canvas)
                    canvas.restore()
                    for (row in first until end) {
                        val start = layout.getLineStart(row)
                        val stop = layout.getLineEnd(row)
                        while (linkIndex < targets.size && targets[linkIndex].second <= start) linkIndex++
                        for (index in linkIndex until targets.size) {
                            val (a, b, target) = targets[index]
                            if (a >= stop) break
                            val left = if (a <= start) layout.getLineLeft(row) else layout.getPrimaryHorizontal(a)
                            val right = if (b >= stop) layout.getLineRight(row) else layout.getPrimaryHorizontal(b)
                            val bottom = layout.getLineBottom(row)
                            if (links.size >= 4000) throw IOException("Too many PDF link regions")
                            links.add(Link(number - 1, PDRectangle(PAD + minOf(left, right),
                                (HEIGHT - y - bottom + top).toFloat(), kotlin.math.abs(right - left),
                                (bottom - layout.getLineTop(row)).toFloat()), target))
                        }
                    }
                    y += height
                    first = end
                    if (first < layout.lineCount) next()
                }
                y += 7
            }
            doc.finishPage(requireNotNull(page))
            page = null
            doc.writeTo(if (links.isEmpty()) output else buffer)
        } finally {
            page?.let(doc::finishPage)
            doc.close()
        }
        if (links.isEmpty()) return
        PDDocument.load(buffer.toByteArray()).use { pdf ->
            links.forEach { link ->
                pdf.getPage(link.page).annotations.add(PDAnnotationLink().apply {
                    rectangle = link.rect
                    borderStyle = PDBorderStyleDictionary().apply { width = 0f }
                    action = PDActionURI().apply { setURI(link.target) }
                })
            }
            pdf.save(output)
        }
    }
}
