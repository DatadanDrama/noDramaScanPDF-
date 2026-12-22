package com.datadandrama.nodramascanpdf.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.contentstream.PDFStreamEngine
import com.tom_roush.pdfbox.contentstream.operator.DrawObject
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.contentstream.operator.state.Concatenate
import com.tom_roush.pdfbox.contentstream.operator.state.Restore
import com.tom_roush.pdfbox.contentstream.operator.state.Save
import com.tom_roush.pdfbox.contentstream.operator.state.SetGraphicsStateParameters
import com.tom_roush.pdfbox.contentstream.operator.state.SetMatrix
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Mesin konversi PDF -> Word (.docx) v2.4.0 LayoutPro (100% On-Device):
 * - Mode SMART_OCR (LayoutPro):
 *   1) PDF digital -> Ekstrak teks dengan koordinat X/Y presisi, Bold/Italic, ukuran font,
 *      indentasi, rata tengah/kanan, tab stop (Nomor/Tanggal/Titik dua), serta gambar tertanam
 *      (Kop Surat, Logo instansi, Logo BSrE, Stempel) di posisi aslinya!
 *      Logo kecil di samping teks (seperti Kop Surat & Footer BSrE) otomatis dirangkai
 *      sejajar dalam tabel tanpa garis (<w:tbl> borderless).
 *   2) PDF hasil scan -> Google ML Kit OCR v2 (Play Services) dengan deteksi indentasi,
 *      rata tengah, dan tabel otomatis (<w:tbl>).
 * - Mode VISUAL_EXACT:
 *   Menyematkan gambar halaman tajam 1:1 di dalam .docx (tampilan identik 100% dengan PDF asli).
 */
object PdfToWordConverter {

    enum class ConvertMode(val label: String, val desc: String) {
        SMART_OCR(
            "LayoutPro Editable (Kop, Teks & Tabel)",
            "Direkomendasikan • Pertahankan kop surat, logo, indentasi, bold/italic & tabel agar bisa diedit"
        ),
        VISUAL_EXACT(
            "Layout Visual 1:1 (Gambar Tajam)",
            "Simpan tampilan 100% persis PDF asli (cocok surat berstempel/TTD siap cetak)"
        )
    }

    data class ConvertOutcome(
        val docxFile: File,
        val engineUsed: String,
        val pageCount: Int,
        val tablesDetected: Int
    )

    private data class StyledRun(
        val text: String,
        val bold: Boolean,
        val italic: Boolean,
        val fontSizeHalfPt: Int
    )

    private data class TabSegment(
        val startXPt: Float,
        val runs: List<StyledRun>
    )

    private data class LayoutTextLine(
        val yTopPt: Float,
        val yBottomPt: Float,
        val startXPt: Float,
        val endXPt: Float,
        val fontSizePt: Float,
        val segments: List<TabSegment>
    ) {
        val yCenterPt: Float get() = (yTopPt + yBottomPt) / 2f
    }

    private data class ExtractedImage(
        val bytes: ByteArray,
        val xPt: Float,
        val yTopPt: Float,
        val widthPt: Float,
        val heightPt: Float
    ) {
        val yBottomPt: Float get() = yTopPt + heightPt
    }

    private sealed class PageBlock(val sortY: Float, val bottomY: Float) {
        class SingleLine(val line: LayoutTextLine) : PageBlock(line.yTopPt, line.yBottomPt)
        class StandaloneImage(val image: ExtractedImage) : PageBlock(image.yTopPt, image.yBottomPt)
        class SideBySideLogoText(
            val image: ExtractedImage,
            val lines: List<LayoutTextLine>
        ) : PageBlock(
            min(image.yTopPt, lines.minOfOrNull { it.yTopPt } ?: image.yTopPt),
            max(image.yBottomPt, lines.maxOfOrNull { it.yBottomPt } ?: image.yBottomPt)
        )
    }

    private data class PageLayoutData(
        val widthPt: Float,
        val heightPt: Float,
        val lines: List<LayoutTextLine>,
        val images: List<ExtractedImage>
    )

    private data class OcrChunk(val text: String, val box: Rect) {
        val centerY: Int get() = (box.top + box.bottom) / 2
        val height: Int get() = (box.bottom - box.top).coerceAtLeast(10)
    }

    fun convertPdfToDocx(
        context: Context,
        pdfFile: File,
        baseName: String,
        mode: ConvertMode
    ): Result<ConvertOutcome> {
        return runCatching {
            val outFile = PdfStorageManager.uniqueTargetFile(context, baseName, "docx")

            if (mode == ConvertMode.VISUAL_EXACT) {
                val images = renderPagesAsJpeg(pdfFile, 2.2f)
                writeImageDocx(outFile, images)
                return@runCatching ConvertOutcome(outFile, "Layout Visual 1:1", images.size, 0)
            }

            // 1. Ekstrak layout digital (teks berkoordinat + bold/italic + gambar kop/logo)
            val layoutPages = mutableListOf<PageLayoutData>()
            var totalDigitalChars = 0

            PDDocument.load(pdfFile).use { doc ->
                for (pageIndex in 0 until doc.numberOfPages) {
                    val page = doc.getPage(pageIndex)
                    val mediaBox = page.mediaBox
                    val pageW = mediaBox.width.coerceAtLeast(200f)
                    val pageH = mediaBox.height.coerceAtLeast(200f)

                    val positions = extractTextPositions(doc, pageIndex + 1)
                    val lines = buildLayoutLines(positions)
                    totalDigitalChars += lines.sumOf { line ->
                        line.segments.sumOf { seg ->
                            seg.runs.sumOf { it.text.replace(Regex("\\s+"), "").length }
                        }
                    }

                    val rawImages = extractPageImages(page, pageH)
                    // Filter gambar terlalu kecil (garis/spacer 1px) atau scan 1 halaman penuh saat ada teks
                    val validImages = rawImages.filter { img ->
                        val isTiny = img.widthPt < 10f || img.heightPt < 10f
                        val isFullPageBg = img.widthPt > pageW * 0.95f && img.heightPt > pageH * 0.95f
                        !isTiny && !isFullPageBg
                    }

                    layoutPages.add(PageLayoutData(pageW, pageH, lines, validImages))
                }
            }

            if (totalDigitalChars >= 30) {
                val (tablesOrSideBlocks, imgCount) = writeRichLayoutDocx(outFile, layoutPages)
                val info = if (imgCount > 0) {
                    "LayoutPro (Teks Presisi + $imgCount Gambar/Kop)"
                } else {
                    "LayoutPro (Teks & Indentasi Presisi)"
                }
                return@runCatching ConvertOutcome(outFile, info, layoutPages.size, tablesOrSideBlocks)
            }

            // 2. Fallback untuk PDF hasil SCAN murni: Google ML Kit OCR v2!
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val ocrPages = mutableListOf<Pair<Int, List<List<OcrChunk>>>>()
            try {
                ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        for (i in 0 until renderer.pageCount) {
                            renderer.openPage(i).use { page ->
                                val scale = 2.2f
                                val w = (page.width * scale).toInt().coerceIn(800, 2000)
                                val h = (page.height * scale).toInt().coerceIn(800, 2600)
                                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                                val inputImg = InputImage.fromBitmap(bmp, 0)
                                val visionText = Tasks.await(recognizer.process(inputImg))

                                val chunks = mutableListOf<OcrChunk>()
                                visionText.textBlocks.forEach { block ->
                                    block.lines.forEach { line ->
                                        val box = line.boundingBox
                                        if (box != null && line.text.isNotBlank()) {
                                            chunks.add(OcrChunk(line.text.trim(), box))
                                        }
                                    }
                                }
                                ocrPages.add(w to groupChunksIntoRows(chunks))
                                bmp.recycle()
                            }
                        }
                    }
                }
            } finally {
                recognizer.close()
            }

            val totalOcrLines = ocrPages.sumOf { (_, rows) -> rows.sumOf { it.size } }
            if (totalOcrLines == 0) {
                val images = renderPagesAsJpeg(pdfFile, 2.2f)
                writeImageDocx(outFile, images)
                return@runCatching ConvertOutcome(
                    outFile,
                    "Visual 1:1 (model OCR sedang diunduh / teks tidak terbaca)",
                    images.size,
                    0
                )
            }

            val tablesFound = writeOcrStructuredDocx(outFile, ocrPages)
            ConvertOutcome(
                outFile,
                "ML Kit OCR v2 (Baris & Tabel Otomatis)",
                ocrPages.size,
                tablesFound
            )
        }
    }

    /** Ekstrak posisi, font, bold/italic tiap karakter di halaman PDF */
    private fun extractTextPositions(doc: PDDocument, pageNum: Int): List<TextPosition> {
        val collected = mutableListOf<TextPosition>()
        val stripper = object : PDFTextStripper() {
            override fun writeString(text: String, textPositions: List<TextPosition>) {
                collected.addAll(textPositions)
            }
        }
        stripper.sortByPosition = true
        stripper.startPage = pageNum
        stripper.endPage = pageNum
        runCatching { stripper.getText(doc) }
        return collected
    }

    /** Ekstrak gambar tertanam (Kop Surat, Logo instansi, Logo BSrE, Stempel) beserta posisi & ukuran asli */
    private fun extractPageImages(page: PDPage, pageHeightPt: Float): List<ExtractedImage> {
        val extracted = mutableListOf<ExtractedImage>()
        val engine = object : PDFStreamEngine() {
            init {
                addOperator(Concatenate())
                addOperator(DrawObject())
                addOperator(SetGraphicsStateParameters())
                addOperator(Save())
                addOperator(Restore())
                addOperator(SetMatrix())
            }

            override fun processOperator(operator: Operator, operands: List<COSBase>) {
                if (operator.name == "Do" && operands.isNotEmpty()) {
                    val objectName = operands[0] as? COSName
                    if (objectName != null) {
                        val xobject = runCatching { resources.getXObject(objectName) }.getOrNull()
                        if (xobject is PDImageXObject) {
                            val ctm = graphicsState.currentTransformationMatrix
                            val widthPt = abs(ctm.scalingFactorX)
                            val heightPt = abs(ctm.scalingFactorY)
                            val xPt = ctm.translateX
                            val yTopPt = (pageHeightPt - ctm.translateY - heightPt).coerceAtLeast(0f)
                            if (widthPt >= 10f && heightPt >= 10f) {
                                val bmp = runCatching { xobject.image }.getOrNull()
                                if (bmp != null) {
                                    val baos = ByteArrayOutputStream()
                                    bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                                    bmp.recycle()
                                    extracted.add(
                                        ExtractedImage(
                                            bytes = baos.toByteArray(),
                                            xPt = xPt,
                                            yTopPt = yTopPt,
                                            widthPt = widthPt,
                                            heightPt = heightPt
                                        )
                                    )
                                }
                            }
                            return
                        } else if (xobject is PDFormXObject) {
                            runCatching { showForm(xobject) }
                            return
                        }
                    }
                }
                super.processOperator(operator, operands)
            }
        }
        runCatching { engine.processPage(page) }
        return extracted
    }

    /** Kelompokkan TextPosition menjadi baris visual dengan segmen tab stop dan gaya font */
    private fun buildLayoutLines(positions: List<TextPosition>): List<LayoutTextLine> {
        val valid = positions.filter { (it.unicode ?: "").isNotEmpty() }
        if (valid.isEmpty()) return emptyList()

        // Kelompokkan ke baris berdasarkan koordinat Y
        val sortedByY = valid.sortedBy { it.yDirAdj }
        val rawRows = mutableListOf<MutableList<TextPosition>>()
        sortedByY.forEach { tp ->
            val lastRow = rawRows.lastOrNull()
            if (lastRow == null) {
                rawRows.add(mutableListOf(tp))
            } else {
                val avgY = lastRow.map { it.yDirAdj }.average().toFloat()
                val refSize = lastRow.map { it.fontSizeInPt.coerceIn(6f, 36f) }.average().toFloat()
                val tol = max(3.5f, refSize * 0.42f)
                if (abs(tp.yDirAdj - avgY) <= tol) {
                    lastRow.add(tp)
                } else {
                    rawRows.add(mutableListOf(tp))
                }
            }
        }

        val result = mutableListOf<LayoutTextLine>()
        rawRows.forEach { row ->
            val sorted = row.sortedBy { it.xDirAdj }
            // Hapus spasi kosong di awal/akhir baris agar koordinat X akurat
            val trimmed = sorted.dropWhile { (it.unicode ?: "").isBlank() }
                .dropLastWhile { (it.unicode ?: "").isBlank() }
            if (trimmed.isEmpty()) return@forEach

            val avgSpaceW = trimmed.map { it.widthOfSpace }.filter { it > 0.5f }.let { list ->
                if (list.isEmpty()) 3.5f else list.average().toFloat()
            }
            val avgFontSize = trimmed.map { it.fontSizeInPt.coerceIn(7f, 32f) }.average().toFloat()
            val yBottom = trimmed.map { it.yDirAdj }.average().toFloat()
            val maxH = trimmed.maxOf { it.heightDir.coerceAtLeast(avgFontSize * 0.85f) }
            val yTop = (yBottom - maxH).coerceAtLeast(0f)

            val segments = mutableListOf<TabSegment>()
            var segStartX = trimmed.first().xDirAdj
            val currentRuns = mutableListOf<StyledRun>()

            var runText = StringBuilder()
            var runBold = false
            var runItalic = false
            var runSizeHalfPt = (avgFontSize * 2f).roundToInt().coerceIn(14, 56)
            var hasRun = false

            fun flushRun() {
                if (runText.isNotEmpty()) {
                    currentRuns.add(StyledRun(runText.toString(), runBold, runItalic, runSizeHalfPt))
                    runText = StringBuilder()
                }
                hasRun = false
            }

            fun flushSegment() {
                flushRun()
                if (currentRuns.isNotEmpty()) {
                    segments.add(TabSegment(segStartX, currentRuns.toList()))
                    currentRuns.clear()
                }
            }

            var prevEndX = trimmed.first().xDirAdj
            var prevEndedWithSpace = false

            trimmed.forEachIndexed { idx, tp ->
                val ch = tp.unicode ?: ""
                val fontName = (tp.font?.name ?: "").lowercase()
                val bold = fontName.contains("bold") || fontName.contains("black") ||
                    fontName.contains("heavy") || fontName.contains("demi") ||
                    fontName.contains("semibold")
                val italic = fontName.contains("italic") || fontName.contains("oblique") ||
                    fontName.contains("slant")
                val sizeHalfPt = (tp.fontSizeInPt.coerceIn(7f, 32f) * 2f).roundToInt().coerceIn(14, 56)

                if (idx > 0) {
                    val gap = tp.xDirAdj - prevEndX
                    val tabThreshold = max(13f, avgSpaceW * 3.4f)
                    if (gap > tabThreshold && ch.isNotBlank()) {
                        flushSegment()
                        segStartX = tp.xDirAdj
                        prevEndedWithSpace = false
                    } else if (gap > avgSpaceW * 0.45f && !prevEndedWithSpace && ch.isNotBlank()) {
                        if (hasRun) runText.append(' ')
                    }
                }

                if (!hasRun) {
                    runBold = bold
                    runItalic = italic
                    runSizeHalfPt = sizeHalfPt
                    hasRun = true
                } else if (bold != runBold || italic != runItalic || abs(sizeHalfPt - runSizeHalfPt) >= 2) {
                    flushRun()
                    runBold = bold
                    runItalic = italic
                    runSizeHalfPt = sizeHalfPt
                    hasRun = true
                }

                runText.append(ch)
                prevEndX = tp.xDirAdj + tp.widthDirAdj
                prevEndedWithSpace = ch.endsWith(" ")
            }
            flushSegment()

            if (segments.isNotEmpty()) {
                val startX = trimmed.first().xDirAdj
                val endX = trimmed.maxOf { it.xDirAdj + it.widthDirAdj }
                result.add(LayoutTextLine(yTop, yBottom, startX, endX, avgFontSize, segments))
            }
        }
        return result.sortedBy { it.yTopPt }
    }

    /** Tulis dokumen Word (.docx) dengan layout presisi: gambar kop/logo, tabel logo-teks sejajar, indentasi, tab stop, bold/italic */
    private fun writeRichLayoutDocx(outFile: File, pages: List<PageLayoutData>): Pair<Int, Int> {
        val body = StringBuilder()
        val rels = StringBuilder()
        val mediaFiles = mutableListOf<Pair<String, ByteArray>>()
        var imgCounter = 0
        var structuredTables = 0

        val firstPage = pages.firstOrNull()
        val docPageW = firstPage?.widthPt ?: 595f
        val docPageH = firstPage?.heightPt ?: 842f

        // Estimasi margin kiri/kanan halaman dari sebaran konten
        val allMinX = pages.flatMap { p ->
            p.lines.map { it.startXPt } + p.images.map { it.xPt }
        }.minOrNull() ?: 56f
        val leftMarginPt = allMinX.coerceIn(32f, 76f)
        val rightMarginPt = leftMarginPt.coerceIn(32f, 72f)
        val contentWidthPt = (docPageW - leftMarginPt - rightMarginPt).coerceAtLeast(360f)
        val contentWidthDxa = (contentWidthPt * 20f).roundToInt()

        pages.forEachIndexed { pageIdx, page ->
            val usedLineIndices = mutableSetOf<Int>()
            val blocks = mutableListOf<PageBlock>()

            // Pasangkan logo kecil (mis. Logo Kemenag atau Logo BSrE) dengan baris teks di kanannya
            page.images.forEach { img ->
                val isSmallLogo = img.widthPt < page.widthPt * 0.42f && img.heightPt < page.heightPt * 0.25f
                if (isSmallLogo) {
                    val besideIndices = page.lines.indices.filter { idx ->
                        idx !in usedLineIndices &&
                            page.lines[idx].yCenterPt >= img.yTopPt - 10f &&
                            page.lines[idx].yCenterPt <= img.yBottomPt + 10f &&
                            page.lines[idx].startXPt >= img.xPt + img.widthPt - 12f
                    }
                    if (besideIndices.isNotEmpty()) {
                        usedLineIndices.addAll(besideIndices)
                        blocks.add(
                            PageBlock.SideBySideLogoText(
                                img,
                                besideIndices.map { page.lines[it] }.sortedBy { it.yTopPt }
                            )
                        )
                    } else {
                        blocks.add(PageBlock.StandaloneImage(img))
                    }
                } else {
                    blocks.add(PageBlock.StandaloneImage(img))
                }
            }

            page.lines.forEachIndexed { idx, line ->
                if (idx !in usedLineIndices) {
                    blocks.add(PageBlock.SingleLine(line))
                }
            }

            val orderedBlocks = blocks.sortedBy { it.sortY }
            var prevBottomY = orderedBlocks.firstOrNull()?.sortY ?: 40f

            orderedBlocks.forEachIndexed { bIdx, block ->
                val gapPt = if (bIdx == 0) 0f else (block.sortY - prevBottomY).coerceAtLeast(0f)
                val spaceBeforeDxa = if (gapPt > 5f) {
                    ((gapPt - 3f) * 20f).roundToInt().coerceIn(0, 1600)
                } else 0

                when (block) {
                    is PageBlock.StandaloneImage -> {
                        imgCounter++
                        val fileName = "img_$imgCounter.png"
                        val rId = "rId$imgCounter"
                        mediaFiles.add(fileName to block.image.bytes)
                        rels.append(
                            "<Relationship Id=\"$rId\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$fileName\"/>"
                        )
                        body.append(
                            buildImageParagraphXml(
                                rId = rId,
                                docPrId = imgCounter,
                                imgName = fileName,
                                image = block.image,
                                pageWidthPt = page.widthPt,
                                leftMarginPt = leftMarginPt,
                                contentWidthPt = contentWidthPt,
                                spaceBeforeDxa = spaceBeforeDxa
                            )
                        )
                    }

                    is PageBlock.SideBySideLogoText -> {
                        imgCounter++
                        structuredTables++
                        val fileName = "img_$imgCounter.png"
                        val rId = "rId$imgCounter"
                        mediaFiles.add(fileName to block.image.bytes)
                        rels.append(
                            "<Relationship Id=\"$rId\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$fileName\"/>"
                        )
                        body.append(
                            buildLogoTextBorderlessTableXml(
                                rId = rId,
                                docPrId = imgCounter,
                                imgName = fileName,
                                image = block.image,
                                lines = block.lines,
                                contentWidthDxa = contentWidthDxa,
                                pageWidthPt = page.widthPt,
                                leftMarginPt = leftMarginPt
                            )
                        )
                    }

                    is PageBlock.SingleLine -> {
                        body.append(
                            buildLayoutLineParagraphXml(
                                line = block.line,
                                pageWidthPt = page.widthPt,
                                leftMarginPt = leftMarginPt,
                                rightMarginPt = rightMarginPt,
                                spaceBeforeDxa = spaceBeforeDxa
                            )
                        )
                    }
                }
                prevBottomY = max(prevBottomY, block.bottomY)
            }

            if (pageIdx < pages.lastIndex) {
                body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            }
        }

        val pgW = (docPageW * 20f).roundToInt().coerceIn(8000, 20000)
        val pgH = (docPageH * 20f).roundToInt().coerceIn(10000, 26000)
        val marL = (leftMarginPt * 20f).roundToInt()
        val marR = (rightMarginPt * 20f).roundToInt()
        body.append(
            "<w:sectPr><w:pgSz w:w=\"$pgW\" w:h=\"$pgH\"/>" +
                "<w:pgMar w:top=\"720\" w:right=\"$marR\" w:bottom=\"720\" w:left=\"$marL\"/></w:sectPr>"
        )

        saveRichDocxZip(outFile, body.toString(), rels.toString(), mediaFiles)
        return structuredTables to imgCounter
    }

    private fun buildLayoutLineParagraphXml(
        line: LayoutTextLine,
        pageWidthPt: Float,
        leftMarginPt: Float,
        rightMarginPt: Float,
        spaceBeforeDxa: Int
    ): String {
        val sb = StringBuilder()
        val isSingleSeg = line.segments.size == 1
        val lineCenter = (line.startXPt + line.endXPt) / 2f
        val pageCenter = pageWidthPt / 2f
        val isCentered = isSingleSeg &&
            abs(lineCenter - pageCenter) <= 16f &&
            line.startXPt > leftMarginPt + 24f &&
            line.endXPt < (pageWidthPt - rightMarginPt) - 24f

        val leftIndentDxa = if (isCentered) {
            0
        } else {
            ((line.startXPt - leftMarginPt).coerceAtLeast(0f) * 20f).roundToInt()
        }

        sb.append("<w:p><w:pPr>")
        if (isCentered) {
            sb.append("<w:jc w:val=\"center\"/>")
        }
        sb.append("<w:spacing w:before=\"$spaceBeforeDxa\" w:after=\"20\" w:line=\"240\" w:lineRule=\"auto\"/>")
        if (leftIndentDxa > 40) {
            sb.append("<w:ind w:left=\"$leftIndentDxa\"/>")
        }

        // Definisikan tab stops presisi jika ada > 1 segmen horizontal pada baris ini
        if (line.segments.size > 1) {
            sb.append("<w:tabs>")
            for (s in 1 until line.segments.size) {
                val tabPosDxa = ((line.segments[s].startXPt - leftMarginPt).coerceAtLeast(10f) * 20f).roundToInt()
                sb.append("<w:tab w:val=\"left\" w:pos=\"$tabPosDxa\"/>")
            }
            sb.append("</w:tabs>")
        }
        sb.append("</w:pPr>")

        line.segments.forEachIndexed { sIdx, seg ->
            if (sIdx > 0) {
                sb.append("<w:r><w:tab/></w:r>")
            }
            seg.runs.forEach { run ->
                sb.append("<w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/>")
                if (run.bold) sb.append("<w:b/>")
                if (run.italic) sb.append("<w:i/>")
                sb.append("<w:sz w:val=\"${run.fontSizeHalfPt}\"/>")
                sb.append("<w:szCs w:val=\"${run.fontSizeHalfPt}\"/>")
                sb.append("</w:rPr><w:t xml:space=\"preserve\">${xmlEscape(run.text)}</w:t></w:r>")
            }
        }
        sb.append("</w:p>")
        return sb.toString()
    }

    private fun buildImageParagraphXml(
        rId: String,
        docPrId: Int,
        imgName: String,
        image: ExtractedImage,
        pageWidthPt: Float,
        leftMarginPt: Float,
        contentWidthPt: Float,
        spaceBeforeDxa: Int
    ): String {
        val drawWidthPt = image.widthPt.coerceAtMost(contentWidthPt)
        val scale = drawWidthPt / image.widthPt.coerceAtLeast(1f)
        val drawHeightPt = (image.heightPt * scale).coerceAtMost(720f)
        val cx = (drawWidthPt * 12700f).toLong().coerceAtLeast(127000L)
        val cy = (drawHeightPt * 12700f).toLong().coerceAtLeast(127000L)

        val imgCenter = image.xPt + image.widthPt / 2f
        val isCentered = abs(imgCenter - pageWidthPt / 2f) <= 28f || drawWidthPt >= contentWidthPt * 0.78f
        val indentDxa = if (isCentered) 0 else ((image.xPt - leftMarginPt).coerceAtLeast(0f) * 20f).roundToInt()

        val sb = StringBuilder()
        sb.append("<w:p><w:pPr>")
        if (isCentered) sb.append("<w:jc w:val=\"center\"/>")
        sb.append("<w:spacing w:before=\"$spaceBeforeDxa\" w:after=\"60\"/>")
        if (indentDxa > 40) sb.append("<w:ind w:left=\"$indentDxa\"/>")
        sb.append("</w:pPr>")
        sb.append(buildInlineDrawingRunXml(rId, docPrId, imgName, cx, cy))
        sb.append("</w:p>")
        return sb.toString()
    }

    /** Tabel borderless 2 kolom untuk Logo + Teks sejajar (mis. Kop Surat atau Footer BSrE) */
    private fun buildLogoTextBorderlessTableXml(
        rId: String,
        docPrId: Int,
        imgName: String,
        image: ExtractedImage,
        lines: List<LayoutTextLine>,
        contentWidthDxa: Int,
        pageWidthPt: Float,
        leftMarginPt: Float
    ): String {
        val leftColPt = (image.widthPt + 14f).coerceIn(36f, 160f)
        val leftColDxa = (leftColPt * 20f).roundToInt().coerceAtMost(contentWidthDxa / 3)
        val rightColDxa = (contentWidthDxa - leftColDxa).coerceAtLeast(2000)

        val drawW = image.widthPt.coerceAtMost(leftColPt - 6f)
        val drawH = image.heightPt * (drawW / image.widthPt.coerceAtLeast(1f))
        val cx = (drawW * 12700f).toLong().coerceAtLeast(127000L)
        val cy = (drawH * 12700f).toLong().coerceAtLeast(127000L)

        val sb = StringBuilder()
        sb.append("<w:tbl><w:tblPr><w:tblW w:w=\"$contentWidthDxa\" w:type=\"dxa\"/>")
        sb.append("<w:tblBorders>")
        listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { edge ->
            sb.append("<w:$edge w:val=\"none\" w:sz=\"0\" w:space=\"0\" w:color=\"auto\"/>")
        }
        sb.append("</w:tblBorders></w:tblPr>")
        sb.append("<w:tblGrid><w:gridCol w:w=\"$leftColDxa\"/><w:gridCol w:w=\"$rightColDxa\"/></w:tblGrid>")
        sb.append("<w:tr>")
        // Kolom kiri: Logo
        sb.append("<w:tc><w:tcPr><w:tcW w:w=\"$leftColDxa\" w:type=\"dxa\"/><w:vAlign w:val=\"center\"/></w:tcPr>")
        sb.append("<w:p><w:pPr><w:jc w:val=\"center\"/><w:spacing w:before=\"0\" w:after=\"0\"/></w:pPr>")
        sb.append(buildInlineDrawingRunXml(rId, docPrId, imgName, cx, cy))
        sb.append("</w:p></w:tc>")

        // Kolom kanan: Baris teks
        sb.append("<w:tc><w:tcPr><w:tcW w:w=\"$rightColDxa\" w:type=\"dxa\"/><w:vAlign w:val=\"center\"/></w:tcPr>")
        val textLeftRef = lines.minOfOrNull { it.startXPt } ?: (leftMarginPt + leftColPt)
        lines.forEach { line ->
            val centerCheck = abs((line.startXPt + line.endXPt) / 2f - (textLeftRef + (pageWidthPt - leftMarginPt)) / 2f) <= 22f &&
                line.segments.size == 1 && lines.size >= 3
            sb.append("<w:p><w:pPr>")
            if (centerCheck) sb.append("<w:jc w:val=\"center\"/>")
            sb.append("<w:spacing w:before=\"0\" w:after=\"20\" w:line=\"220\" w:lineRule=\"auto\"/></w:pPr>")
            line.segments.forEachIndexed { sIdx, seg ->
                if (sIdx > 0) sb.append("<w:r><w:t xml:space=\"preserve\">  </w:t></w:r>")
                seg.runs.forEach { run ->
                    sb.append("<w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/>")
                    if (run.bold) sb.append("<w:b/>")
                    if (run.italic) sb.append("<w:i/>")
                    sb.append("<w:sz w:val=\"${run.fontSizeHalfPt}\"/>")
                    sb.append("<w:szCs w:val=\"${run.fontSizeHalfPt}\"/>")
                    sb.append("</w:rPr><w:t xml:space=\"preserve\">${xmlEscape(run.text)}</w:t></w:r>")
                }
            }
            sb.append("</w:p>")
        }
        sb.append("</w:tc></w:tr></w:tbl>")
        return sb.toString()
    }

    private fun buildInlineDrawingRunXml(
        rId: String,
        docPrId: Int,
        imgName: String,
        cx: Long,
        cy: Long
    ): String =
        "<w:r><w:drawing>" +
            "<wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">" +
            "<wp:extent cx=\"$cx\" cy=\"$cy\"/>" +
            "<wp:docPr id=\"$docPrId\" name=\"$imgName\"/>" +
            "<a:graphic xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">" +
            "<a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
            "<pic:pic xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
            "<pic:nvPicPr><pic:cNvPr id=\"$docPrId\" name=\"$imgName\"/><pic:cNvPicPr/></pic:nvPicPr>" +
            "<pic:blipFill><a:blip r:embed=\"$rId\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
            "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr>" +
            "</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>"

    /** Kelompokkan fragmen OCR dengan posisi vertikal (Y) berdekatan menjadi 1 baris */
    private fun groupChunksIntoRows(chunks: List<OcrChunk>): List<List<OcrChunk>> {
        if (chunks.isEmpty()) return emptyList()
        val sorted = chunks.sortedBy { it.centerY }
        val rows = mutableListOf<MutableList<OcrChunk>>()

        sorted.forEach { chunk ->
            val targetRow = rows.lastOrNull()
            if (targetRow == null) {
                rows.add(mutableListOf(chunk))
            } else {
                val avgY = targetRow.map { it.centerY }.average()
                val avgH = targetRow.map { it.height }.average()
                val tol = (avgH * 0.65).coerceAtLeast(10.0)
                if (abs(chunk.centerY - avgY) <= tol) {
                    targetRow.add(chunk)
                } else {
                    rows.add(mutableListOf(chunk))
                }
            }
        }
        return rows.map { row -> row.sortedBy { it.box.left } }
    }

    /** Tulis hasil OCR scan menjadi paragraf ber-indentasi & tabel <w:tbl> nyata */
    private fun writeOcrStructuredDocx(outFile: File, pages: List<Pair<Int, List<List<OcrChunk>>>>): Int {
        val body = StringBuilder()
        var tableCount = 0

        pages.forEachIndexed { pageIdx, (pagePxW, rows) ->
            val minLeft = rows.flatten().minOfOrNull { it.box.left } ?: 40
            val contentPxW = (pagePxW - minLeft * 2).coerceAtLeast(400)
            var r = 0
            while (r < rows.size) {
                val row = rows[r]
                if (row.size >= 2) {
                    val tableRows = mutableListOf<List<String>>()
                    while (r < rows.size && rows[r].size >= 2) {
                        tableRows.add(rows[r].map { it.text })
                        r++
                    }
                    val maxCols = tableRows.maxOf { it.size }.coerceAtLeast(2)
                    body.append(buildWordTableXml(tableRows, maxCols))
                    tableCount++
                } else {
                    val chunk = row.firstOrNull()
                    if (chunk != null) {
                        val centerRatio = ((chunk.box.left + chunk.box.right) / 2f) / pagePxW.toFloat()
                        val isCentered = abs(centerRatio - 0.5f) < 0.06f &&
                            chunk.box.left > minLeft + pagePxW * 0.08f &&
                            chunk.box.right < pagePxW - minLeft - pagePxW * 0.08f
                        val indentRatio = ((chunk.box.left - minLeft).coerceAtLeast(0).toFloat() / contentPxW.toFloat())
                        val indentDxa = if (isCentered) 0 else (indentRatio * 9600f).roundToInt().coerceIn(0, 7200)
                        body.append(buildSimpleParagraphXml(chunk.text, isCentered, indentDxa))
                    }
                    r++
                }
            }
            if (pageIdx < pages.lastIndex) {
                body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            }
        }
        body.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"900\" w:right=\"900\" w:bottom=\"900\" w:left=\"900\"/></w:sectPr>")
        saveRichDocxZip(outFile, body.toString(), "", emptyList())
        return tableCount
    }

    private fun buildSimpleParagraphXml(text: String, centered: Boolean = false, indentDxa: Int = 0): String {
        if (text.isEmpty()) return "<w:p/>"
        val pPr = StringBuilder("<w:pPr>")
        if (centered) pPr.append("<w:jc w:val=\"center\"/>")
        if (indentDxa > 60) pPr.append("<w:ind w:left=\"$indentDxa\"/>")
        pPr.append("</w:pPr>")
        return "<w:p>$pPr<w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/>" +
            "<w:sz w:val=\"22\"/></w:rPr><w:t xml:space=\"preserve\">" +
            xmlEscape(text) +
            "</w:t></w:r></w:p>"
    }

    private fun buildWordTableXml(rows: List<List<String>>, maxCols: Int): String {
        val colWidth = (9800 / maxCols).coerceAtLeast(1000)
        val sb = StringBuilder()
        sb.append("<w:tbl><w:tblPr><w:tblW w:w=\"9800\" w:type=\"dxa\"/>")
        sb.append("<w:tblBorders>")
        listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { edge ->
            sb.append("<w:$edge w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"94A3B8\"/>")
        }
        sb.append("</w:tblBorders></w:tblPr><w:tblGrid>")
        repeat(maxCols) { sb.append("<w:gridCol w:w=\"$colWidth\"/>") }
        sb.append("</w:tblGrid>")

        rows.forEach { cells ->
            sb.append("<w:tr>")
            for (c in 0 until maxCols) {
                val cellText = cells.getOrNull(c) ?: ""
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"$colWidth\" w:type=\"dxa\"/></w:tcPr>")
                sb.append(buildSimpleParagraphXml(cellText))
                sb.append("</w:tc>")
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl><w:p/>")
        return sb.toString()
    }

    private fun saveRichDocxZip(
        outFile: File,
        bodyXml: String,
        relsXml: String,
        mediaFiles: List<Pair<String, ByteArray>>
    ) {
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            putTextEntry(
                zos,
                "[Content_Types].xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                    "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                    "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                    "<Default Extension=\"png\" ContentType=\"image/png\"/>" +
                    "<Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>" +
                    "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>" +
                    "</Types>"
            )
            putTextEntry(
                zos,
                "_rels/.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                    "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>" +
                    "</Relationships>"
            )
            putTextEntry(
                zos,
                "word/_rels/document.xml.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">$relsXml</Relationships>"
            )
            putTextEntry(
                zos,
                "word/document.xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" " +
                    "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" " +
                    "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\">" +
                    "<w:body>$bodyXml</w:body></w:document>"
            )
            mediaFiles.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry("word/media/$name"))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun renderPagesAsJpeg(pdfFile: File, scale: Float): List<Pair<ByteArray, Pair<Int, Int>>> {
        val list = mutableListOf<Pair<ByteArray, Pair<Int, Int>>>()
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                for (i in 0 until renderer.pageCount) {
                    renderer.openPage(i).use { page ->
                        val w = (page.width * scale).toInt().coerceIn(700, 2000)
                        val h = (page.height * scale).toInt().coerceIn(700, 2600)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        val baos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 90, baos)
                        bmp.recycle()
                        list.add(baos.toByteArray() to (page.width to page.height))
                    }
                }
            }
        }
        return list
    }

    private fun writeImageDocx(outFile: File, images: List<Pair<ByteArray, Pair<Int, Int>>>) {
        val body = StringBuilder()
        val rels = StringBuilder()
        val mediaFiles = mutableListOf<Pair<String, ByteArray>>()
        images.forEachIndexed { idx, (bytes, dims) ->
            val rId = "rId${idx + 1}"
            val imgNum = idx + 1
            val fileName = "page_$imgNum.jpg"
            mediaFiles.add(fileName to bytes)
            rels.append(
                "<Relationship Id=\"$rId\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$fileName\"/>"
            )
            val cx = 5600000L
            val ratio = dims.second.toDouble() / dims.first.coerceAtLeast(1).toDouble()
            val cy = (cx * ratio).toLong().coerceAtMost(8600000L)

            body.append("<w:p>")
            body.append(buildInlineDrawingRunXml(rId, imgNum, fileName, cx, cy))
            body.append("</w:p>")
            if (idx < images.lastIndex) body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
        }
        body.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"567\" w:right=\"567\" w:bottom=\"567\" w:left=\"567\"/></w:sectPr>")
        saveRichDocxZip(outFile, body.toString(), rels.toString(), mediaFiles)
    }

    private fun xmlEscape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun putTextEntry(zos: ZipOutputStream, path: String, content: String) {
        zos.putNextEntry(ZipEntry(path))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }
}
