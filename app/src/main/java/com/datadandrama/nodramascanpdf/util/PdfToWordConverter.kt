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
 * Mesin konversi PDF -> Word (.docx) v2.5.0 TableGridPro (100% On-Device):
 * - Deteksi garis tabel visual nyata (TableGridDetector) untuk PDF scan MAUPUN PDF digital:
 *   menjaga lebar kolom proporsional, sel gabung vertikal (<w:vMerge/>), dan gabung horizontal (<w:gridSpan/>)
 *   sehingga teks multi-baris di dalam sel (seperti Capaian Kompetensi Rapor) tetap rapi di dalam selnya!
 * - Resolusi OCR tinggi (~300 DPI) untuk meminimalkan typo pada teks kecil.
 * - Ekstraksi Kop Surat, logo instansi, logo BSrE, bold/italic, indentasi & tab stop presisi.
 */
object PdfToWordConverter {

    enum class ConvertMode(val label: String, val desc: String) {
        SMART_OCR(
            "TableGridPro Editable (Tabel, Kop & Teks)",
            "Direkomendasikan • Deteksi garis tabel nyata, sel gabungan, kop surat, logo & teks editable"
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
        val plainText: String
            get() = segments.joinToString("  ") { seg ->
                seg.runs.joinToString("") { it.text }
            }.trim()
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

    private data class CellTextItem(
        val normY: Float,
        val normX: Float,
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val fontSizeHalfPt: Int = 18
    )

    private sealed class PageBlock(val sortNormY: Float, val bottomNormY: Float) {
        class SingleLine(
            val line: LayoutTextLine,
            normTop: Float,
            normBottom: Float
        ) : PageBlock(normTop, normBottom)

        class StandaloneImage(
            val image: ExtractedImage,
            normTop: Float,
            normBottom: Float
        ) : PageBlock(normTop, normBottom)

        class SideBySideLogoText(
            val image: ExtractedImage,
            val lines: List<LayoutTextLine>,
            normTop: Float,
            normBottom: Float
        ) : PageBlock(normTop, normBottom)

        class DetectedTableBlock(
            val grid: TableGridDetector.DetectedGridTable,
            val cellItems: Array<Array<MutableList<CellTextItem>>>
        ) : PageBlock(grid.top, grid.bottom)
    }

    private data class PageLayoutData(
        val widthPt: Float,
        val heightPt: Float,
        val lines: List<LayoutTextLine>,
        val images: List<ExtractedImage>,
        val detectedTables: List<TableGridDetector.DetectedGridTable>
    )

    private data class OcrChunk(val text: String, val box: Rect) {
        val centerY: Int get() = (box.top + box.bottom) / 2
        val centerX: Int get() = (box.left + box.right) / 2
        val height: Int get() = (box.bottom - box.top).coerceAtLeast(10)
    }

    private data class OcrPageResult(
        val widthPx: Int,
        val heightPx: Int,
        val chunks: List<OcrChunk>,
        val detectedTables: List<TableGridDetector.DetectedGridTable>
    )

    fun convertPdfToDocx(
        context: Context,
        pdfFile: File,
        baseName: String,
        mode: ConvertMode
    ): Result<ConvertOutcome> {
        return runCatching {
            val outFile = PdfStorageManager.uniqueTargetFile(context, baseName, "docx")

            if (mode == ConvertMode.VISUAL_EXACT) {
                val images = renderPagesAsJpeg(pdfFile, 2.4f)
                writeImageDocx(outFile, images)
                return@runCatching ConvertOutcome(outFile, "Layout Visual 1:1", images.size, 0)
            }

            // 1. Cek lapisan teks digital via PDFBox + deteksi garis tabel visual jika ada
            val layoutPages = mutableListOf<PageLayoutData>()
            var totalDigitalChars = 0

            PDDocument.load(pdfFile).use { doc ->
                val pageTablesList = detectTablesForAllPages(pdfFile, doc.numberOfPages)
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
                    val validImages = rawImages.filter { img ->
                        val isTiny = img.widthPt < 10f || img.heightPt < 10f
                        val isFullPageBg = img.widthPt > pageW * 0.95f && img.heightPt > pageH * 0.95f
                        !isTiny && !isFullPageBg
                    }

                    val tables = pageTablesList.getOrElse(pageIndex) { emptyList() }
                    layoutPages.add(PageLayoutData(pageW, pageH, lines, validImages, tables))
                }
            }

            if (totalDigitalChars >= 30) {
                val (tablesOrSideBlocks, imgCount) = writeRichLayoutDocx(outFile, layoutPages)
                val info = when {
                    tablesOrSideBlocks > 0 && imgCount > 0 -> "TableGridPro (Teks + $tablesOrSideBlocks Tabel + $imgCount Gambar)"
                    tablesOrSideBlocks > 0 -> "TableGridPro (Teks + $tablesOrSideBlocks Tabel Grid)"
                    imgCount > 0 -> "LayoutPro (Teks Presisi + $imgCount Gambar/Kop)"
                    else -> "LayoutPro (Teks & Indentasi Presisi)"
                }
                return@runCatching ConvertOutcome(outFile, info, layoutPages.size, tablesOrSideBlocks)
            }

            // 2. PDF hasil SCAN / gambar -> Jalankan Detektor Garis Tabel + ML Kit OCR v2 Resolusi Tinggi (~300 DPI)
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val ocrPages = mutableListOf<OcrPageResult>()
            try {
                ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        for (i in 0 until renderer.pageCount) {
                            renderer.openPage(i).use { page ->
                                val scale = 3.0f
                                val w = (page.width * scale).toInt().coerceIn(1200, 2400)
                                val h = (page.height * scale).toInt().coerceIn(1200, 3400)
                                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                                // Deteksi garis tabel langsung dari bitmap halaman
                                val detectedTables = TableGridDetector.detectTables(bmp)

                                // Jalankan ML Kit OCR v2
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
                                ocrPages.add(OcrPageResult(w, h, chunks, detectedTables))
                                bmp.recycle()
                            }
                        }
                    }
                }
            } finally {
                recognizer.close()
            }

            val totalOcrLines = ocrPages.sumOf { it.chunks.size }
            if (totalOcrLines == 0) {
                val images = renderPagesAsJpeg(pdfFile, 2.4f)
                writeImageDocx(outFile, images)
                return@runCatching ConvertOutcome(
                    outFile,
                    "Visual 1:1 (model OCR sedang diunduh / teks tidak terbaca)",
                    images.size,
                    0
                )
            }

            val tablesFound = writeOcrGridDocx(outFile, ocrPages)
            val label = if (tablesFound > 0) {
                "TableGridPro OCR v2 ($tablesFound Tabel Presisi)"
            } else {
                "ML Kit OCR v2 (Teks & Tata Letak)"
            }
            ConvertOutcome(outFile, label, ocrPages.size, tablesFound)
        }
    }

    /** Render ringan semua halaman untuk deteksi garis tabel visual */
    private fun detectTablesForAllPages(pdfFile: File, expectedPages: Int): List<List<TableGridDetector.DetectedGridTable>> {
        val result = mutableListOf<List<TableGridDetector.DetectedGridTable>>()
        runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    for (i in 0 until renderer.pageCount) {
                        renderer.openPage(i).use { page ->
                            val scale = 2.0f
                            val w = (page.width * scale).toInt().coerceIn(800, 1200)
                            val h = (page.height * scale).toInt().coerceIn(800, 1750)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            result.add(TableGridDetector.detectTables(bmp))
                            bmp.recycle()
                        }
                    }
                }
            }
        }
        while (result.size < expectedPages) result.add(emptyList())
        return result
    }

    /** Ekstrak posisi, font, bold/italic tiap karakter di halaman PDF digital */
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

    /** Ekstrak gambar tertanam (Kop Surat, Logo instansi, Logo BSrE, Stempel) */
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

    /** Tulis PDF digital dengan gabungan Grid Tabel Nyata + Kop Surat/Logo + Indentasi/Tab Stop */
    private fun writeRichLayoutDocx(outFile: File, pages: List<PageLayoutData>): Pair<Int, Int> {
        val body = StringBuilder()
        val rels = StringBuilder()
        val mediaFiles = mutableListOf<Pair<String, ByteArray>>()
        var imgCounter = 0
        var totalTables = 0

        val firstPage = pages.firstOrNull()
        val docPageW = firstPage?.widthPt ?: 595f
        val docPageH = firstPage?.heightPt ?: 842f

        val allMinX = pages.flatMap { p ->
            p.lines.map { it.startXPt } + p.images.map { it.xPt }
        }.minOrNull() ?: 50f
        val leftMarginPt = allMinX.coerceIn(28f, 72f)
        val rightMarginPt = leftMarginPt.coerceIn(28f, 72f)
        val contentWidthPt = (docPageW - leftMarginPt - rightMarginPt).coerceAtLeast(360f)
        val contentWidthDxa = (contentWidthPt * 20f).roundToInt()

        pages.forEachIndexed { pageIdx, page ->
            val usedLineIndices = mutableSetOf<Int>()
            val blocks = mutableListOf<PageBlock>()

            // 1) Masukkan segmen teks digital yang berada di dalam tabel bergaris ke sel grid yang tepat
            page.detectedTables.forEach { grid ->
                val cellItems = Array(grid.numRows) { Array(grid.numCols) { mutableListOf<CellTextItem>() } }
                var matchedCount = 0
                page.lines.forEachIndexed { idx, line ->
                    val ncy = line.yCenterPt / page.heightPt
                    if (ncy >= grid.top - 0.004f && ncy <= grid.bottom + 0.004f) {
                        var anyInTable = false
                        line.segments.forEach { seg ->
                            val segText = seg.runs.joinToString("") { it.text }.trim()
                            if (segText.isNotEmpty()) {
                                val segX = (seg.startXPt + 4f) / page.widthPt
                                if (segX >= grid.left - 0.006f && segX <= grid.right + 0.006f) {
                                    val cell = locateMasterCell(grid, segX, ncy)
                                    if (cell != null) {
                                        val firstRun = seg.runs.firstOrNull()
                                        cellItems[cell.first][cell.second].add(
                                            CellTextItem(
                                                normY = ncy,
                                                normX = segX,
                                                text = segText,
                                                bold = firstRun?.bold == true,
                                                italic = firstRun?.italic == true,
                                                fontSizeHalfPt = (firstRun?.fontSizeHalfPt ?: 18).coerceAtMost(22)
                                            )
                                        )
                                        anyInTable = true
                                        matchedCount++
                                    }
                                }
                            }
                        }
                        if (anyInTable) usedLineIndices.add(idx)
                    }
                }
                if (matchedCount > 0) {
                    blocks.add(PageBlock.DetectedTableBlock(grid, cellItems))
                    totalTables++
                }
            }

            // 2) Pasangkan logo kecil dengan baris teks di sampingnya (Kop Surat / BSrE)
            page.images.forEach { img ->
                val normTop = img.yTopPt / page.heightPt
                val normBottom = img.yBottomPt / page.heightPt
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
                        val sideLines = besideIndices.map { page.lines[it] }.sortedBy { it.yTopPt }
                        val topY = min(normTop, sideLines.first().yTopPt / page.heightPt)
                        val botY = max(normBottom, sideLines.last().yBottomPt / page.heightPt)
                        blocks.add(PageBlock.SideBySideLogoText(img, sideLines, topY, botY))
                    } else {
                        blocks.add(PageBlock.StandaloneImage(img, normTop, normBottom))
                    }
                } else {
                    blocks.add(PageBlock.StandaloneImage(img, normTop, normBottom))
                }
            }

            // 3) Sisa baris teks di luar tabel
            page.lines.forEachIndexed { idx, line ->
                if (idx !in usedLineIndices) {
                    blocks.add(
                        PageBlock.SingleLine(
                            line,
                            line.yTopPt / page.heightPt,
                            line.yBottomPt / page.heightPt
                        )
                    )
                }
            }

            val orderedBlocks = blocks.sortedBy { it.sortNormY }
            var prevBottomNorm = orderedBlocks.firstOrNull()?.sortNormY ?: 0.04f

            orderedBlocks.forEachIndexed { bIdx, block ->
                val gapPt = if (bIdx == 0) 0f else ((block.sortNormY - prevBottomNorm) * page.heightPt).coerceAtLeast(0f)
                val spaceBeforeDxa = if (gapPt > 5f) {
                    ((gapPt - 3f) * 20f).roundToInt().coerceIn(0, 1400)
                } else 0

                when (block) {
                    is PageBlock.DetectedTableBlock -> {
                        body.append(buildGridTableXml(block.grid, block.cellItems, contentWidthDxa))
                    }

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
                                rId, imgCounter, fileName, block.image,
                                page.widthPt, leftMarginPt, contentWidthPt, spaceBeforeDxa
                            )
                        )
                    }

                    is PageBlock.SideBySideLogoText -> {
                        imgCounter++
                        val fileName = "img_$imgCounter.png"
                        val rId = "rId$imgCounter"
                        mediaFiles.add(fileName to block.image.bytes)
                        rels.append(
                            "<Relationship Id=\"$rId\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$fileName\"/>"
                        )
                        body.append(
                            buildLogoTextBorderlessTableXml(
                                rId, imgCounter, fileName, block.image,
                                block.lines, contentWidthDxa, page.widthPt, leftMarginPt
                            )
                        )
                    }

                    is PageBlock.SingleLine -> {
                        body.append(
                            buildLayoutLineParagraphXml(
                                block.line, page.widthPt, leftMarginPt, rightMarginPt, spaceBeforeDxa
                            )
                        )
                    }
                }
                prevBottomNorm = max(prevBottomNorm, block.bottomNormY)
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
                "<w:pgMar w:top=\"640\" w:right=\"$marR\" w:bottom=\"640\" w:left=\"$marL\"/></w:sectPr>"
        )

        saveRichDocxZip(outFile, body.toString(), rels.toString(), mediaFiles)
        return totalTables to imgCounter
    }

    /** Tulis PDF hasil scan/gambar menggunakan Detektor Garis Tabel Nyata + ML Kit OCR v2 */
    private fun writeOcrGridDocx(outFile: File, pages: List<OcrPageResult>): Int {
        val body = StringBuilder()
        var totalTables = 0
        val contentWidthDxa = 10460 // A4 margin 0.5 inci (720 dxa)

        pages.forEachIndexed { pageIdx, page ->
            val wF = page.widthPx.toFloat().coerceAtLeast(1f)
            val hF = page.heightPx.toFloat().coerceAtLeast(1f)
            val usedChunkIndices = mutableSetOf<Int>()

            val tableRenderItems = mutableListOf<Pair<Float, String>>() // (sortNormY, xml)

            // 1) Assign OCR chunks yang jatuh di dalam tabel bergaris ke sel grid yang tepat
            page.detectedTables.forEach { grid ->
                val cellItems = Array(grid.numRows) { Array(grid.numCols) { mutableListOf<CellTextItem>() } }
                var matched = 0

                page.chunks.forEachIndexed { idx, chunk ->
                    if (idx in usedChunkIndices) return@forEachIndexed
                    val ncx = chunk.centerX / wF
                    val ncy = chunk.centerY / hF
                    if (ncx >= grid.left - 0.006f && ncx <= grid.right + 0.006f &&
                        ncy >= grid.top - 0.005f && ncy <= grid.bottom + 0.005f
                    ) {
                        val cell = locateMasterCell(grid, ncx, ncy)
                        if (cell != null) {
                            cellItems[cell.first][cell.second].add(
                                CellTextItem(
                                    normY = ncy,
                                    normX = chunk.box.left / wF,
                                    text = chunk.text,
                                    fontSizeHalfPt = 18
                                )
                            )
                            usedChunkIndices.add(idx)
                            matched++
                        }
                    }
                }

                if (matched > 0) {
                    tableRenderItems.add(grid.top to buildGridTableXml(grid, cellItems, contentWidthDxa))
                    totalTables++
                }
            }

            // 2) Kelompokkan sisa OCR chunks (di luar tabel bergaris: judul, biodata, subjudul) menjadi baris
            val outsideChunks = page.chunks.filterIndexed { idx, _ -> idx !in usedChunkIndices }
            val outsideRows = groupChunksIntoRows(outsideChunks)
            val minLeftPx = outsideChunks.minOfOrNull { it.box.left } ?: (page.widthPx * 0.06f).toInt()
            val usablePxW = (page.widthPx - minLeftPx * 2).coerceAtLeast(400)

            var r = 0
            while (r < outsideRows.size) {
                val row = outsideRows[r]
                val rowNormY = (row.map { it.centerY }.average() / hF).toFloat()
                if (row.size >= 2) {
                    // Kumpulkan blok multi-kolom non-bergaris (mis. Biodata Rapor: Nama ... Kelas ...)
                    // sebagai tabel TANPA GARIS dengan posisi tab rapi
                    val kvRows = mutableListOf<List<OcrChunk>>()
                    val firstY = rowNormY
                    while (r < outsideRows.size && outsideRows[r].size >= 2) {
                        val currY = (outsideRows[r].map { it.centerY }.average() / hF).toFloat()
                        val crossesTable = page.detectedTables.any { t -> currY > t.top && firstY < t.top }
                        if (crossesTable) break
                        kvRows.add(outsideRows[r])
                        r++
                    }
                    tableRenderItems.add(firstY to buildBorderlessOcrKeyValueXml(kvRows, minLeftPx, usablePxW, contentWidthDxa))
                } else {
                    val chunk = row.first()
                    val centerRatio = chunk.centerX / wF
                    val isCentered = abs(centerRatio - 0.5f) < 0.07f &&
                        chunk.box.left > minLeftPx + page.widthPx * 0.08f &&
                        chunk.box.right < page.widthPx - minLeftPx - page.widthPx * 0.08f
                    val indentRatio = ((chunk.box.left - minLeftPx).coerceAtLeast(0).toFloat() / usablePxW.toFloat())
                    val indentDxa = if (isCentered) 0 else (indentRatio * contentWidthDxa.toFloat()).roundToInt().coerceIn(0, 7500)
                    tableRenderItems.add(rowNormY to buildSimpleParagraphXml(chunk.text, isCentered, indentDxa))
                    r++
                }
            }

            tableRenderItems.sortedBy { it.first }.forEach { (_, xml) ->
                body.append(xml)
            }

            if (pageIdx < pages.lastIndex) {
                body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            }
        }

        body.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"720\" w:right=\"720\" w:bottom=\"720\" w:left=\"720\"/></w:sectPr>")
        saveRichDocxZip(outFile, body.toString(), "", emptyList())
        return totalTables
    }

    /** Temukan sel utama (master row, master col) dengan memperhitungkan vMerge & gridSpan */
    private fun locateMasterCell(
        grid: TableGridDetector.DetectedGridTable,
        normX: Float,
        normY: Float
    ): Pair<Int, Int>? {
        var col = -1
        for (c in 0 until grid.numCols) {
            val left = grid.xs[c] - if (c == 0) 0.008f else 0f
            val right = grid.xs[c + 1] + if (c == grid.numCols - 1) 0.008f else 0f
            if (normX in left..right) {
                col = c
                break
            }
        }
        var row = -1
        for (r in 0 until grid.numRows) {
            val top = grid.ys[r] - if (r == 0) 0.006f else 0f
            val bottom = grid.ys[r + 1] + if (r == grid.numRows - 1) 0.006f else 0f
            if (normY in top..bottom) {
                row = r
                break
            }
        }
        if (row < 0 || col < 0) return null

        // Geser ke kiri jika bagian dari horizontal merge (gridSpan)
        var masterC = col
        while (masterC > 0 && !grid.hasRightBorder[row][masterC - 1]) {
            masterC--
        }
        // Geser ke atas jika bagian dari vertical merge (vMerge)
        var masterR = row
        while (masterR > 0 && !grid.hasTopBorder[masterR][masterC]) {
            masterR--
        }
        return masterR to masterC
    }

    /** Bangun XML Tabel Word (<w:tbl>) dengan lebar kolom proporsional + vMerge + gridSpan */
    private fun buildGridTableXml(
        grid: TableGridDetector.DetectedGridTable,
        cellItems: Array<Array<MutableList<CellTextItem>>>,
        totalTableWidthDxa: Int
    ): String {
        val totalSpan = (grid.right - grid.left).coerceAtLeast(0.05f)
        val colWidths = (0 until grid.numCols).map { c ->
            val frac = (grid.xs[c + 1] - grid.xs[c]) / totalSpan
            (frac * totalTableWidthDxa).roundToInt().coerceAtLeast(380)
        }
        val actualTableW = colWidths.sum()

        val sb = StringBuilder()
        sb.append("<w:tbl><w:tblPr><w:tblW w:w=\"$actualTableW\" w:type=\"dxa\"/>")
        sb.append("<w:tblBorders>")
        listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { edge ->
            sb.append("<w:$edge w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"334155\"/>")
        }
        sb.append("</w:tblBorders>")
        sb.append("<w:tblCellMar><w:top w:w=\"45\" w:type=\"dxa\"/><w:left w:w=\"80\" w:type=\"dxa\"/><w:bottom w:w=\"45\" w:type=\"dxa\"/><w:right w:w=\"80\" w:type=\"dxa\"/></w:tblCellMar>")
        sb.append("</w:tblPr><w:tblGrid>")
        colWidths.forEach { cw -> sb.append("<w:gridCol w:w=\"$cw\"/>") }
        sb.append("</w:tblGrid>")

        for (r in 0 until grid.numRows) {
            sb.append("<w:tr>")
            var c = 0
            while (c < grid.numCols) {
                // Hitung horizontal span (gridSpan)
                var span = 1
                while (c + span < grid.numCols && !grid.hasRightBorder[r][c + span - 1]) {
                    span++
                }
                val cellWidth = (c until c + span).sumOf { colWidths[it] }

                val isVertContinue = r > 0 && !grid.hasTopBorder[r][c]
                val isVertRestart = !isVertContinue && (r + 1 < grid.numRows && !grid.hasTopBorder[r + 1][c])

                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"$cellWidth\" w:type=\"dxa\"/>")
                if (span > 1) sb.append("<w:gridSpan w:val=\"$span\"/>")
                if (isVertRestart) {
                    sb.append("<w:vMerge w:val=\"restart\"/>")
                } else if (isVertContinue) {
                    sb.append("<w:vMerge/>")
                }
                sb.append("<w:vAlign w:val=\"center\"/></w:tcPr>")

                if (isVertContinue) {
                    sb.append("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\"/></w:pPr></w:p>")
                } else {
                    val items = cellItems[r][c]
                    if (items.isEmpty()) {
                        sb.append("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\"/></w:pPr></w:p>")
                    } else {
                        // Gabungkan teks yang satu baris Y di dalam sel, pisahkan paragraf jika beda baris jauh
                        val sorted = items.sortedWith(compareBy<CellTextItem> { it.normY }.thenBy { it.normX })
                        val mergedLines = mutableListOf<MutableList<CellTextItem>>()
                        sorted.forEach { item ->
                            val last = mergedLines.lastOrNull()
                            if (last == null || abs(item.normY - last.first().normY) > 0.008f) {
                                mergedLines.add(mutableListOf(item))
                            } else {
                                last.add(item)
                            }
                        }

                        // Gabungkan kalimat yang membungkus dalam 1 sel agar mudah diedit di Word!
                        val joinedText = mergedLines.joinToString(" ") { lineItems ->
                            lineItems.sortedBy { it.normX }.joinToString(" ") { it.text }
                        }.replace(Regex("\\s+"), " ").trim()

                        val firstItem = sorted.first()
                        val isShortCentered = joinedText.length <= 4 || (r == 0 && joinedText.length <= 28)
                        sb.append("<w:p><w:pPr>")
                        if (isShortCentered) sb.append("<w:jc w:val=\"center\"/>")
                        sb.append("<w:spacing w:before=\"0\" w:after=\"0\" w:line=\"220\" w:lineRule=\"auto\"/></w:pPr>")
                        sb.append("<w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/>")
                        if (firstItem.bold || r == 0) sb.append("<w:b/>")
                        if (firstItem.italic) sb.append("<w:i/>")
                        sb.append("<w:sz w:val=\"${firstItem.fontSizeHalfPt}\"/>")
                        sb.append("<w:szCs w:val=\"${firstItem.fontSizeHalfPt}\"/>")
                        sb.append("</w:rPr><w:t xml:space=\"preserve\">${xmlEscape(joinedText)}</w:t></w:r></w:p>")
                    }
                }
                sb.append("</w:tc>")
                c += span
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl><w:p><w:pPr><w:spacing w:before=\"40\" w:after=\"40\"/></w:pPr></w:p>")
        return sb.toString()
    }

    /** Render baris biodata multi-kolom (tanpa garis tabel) menggunakan tab stop presisi */
    private fun buildBorderlessOcrKeyValueXml(
        rows: List<List<OcrChunk>>,
        minLeftPx: Int,
        usablePxW: Int,
        contentWidthDxa: Int
    ): String {
        val sb = StringBuilder()
        rows.forEach { row ->
            val sorted = row.sortedBy { it.box.left }
            sb.append("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"20\" w:line=\"220\" w:lineRule=\"auto\"/>")
            if (sorted.size > 1) {
                sb.append("<w:tabs>")
                for (i in 1 until sorted.size) {
                    val ratio = ((sorted[i].box.left - minLeftPx).coerceAtLeast(10).toFloat() / usablePxW.toFloat())
                    val tabPos = (ratio * contentWidthDxa.toFloat()).roundToInt().coerceIn(400, contentWidthDxa - 400)
                    sb.append("<w:tab w:val=\"left\" w:pos=\"$tabPos\"/>")
                }
                sb.append("</w:tabs>")
            }
            sb.append("</w:pPr>")
            sorted.forEachIndexed { idx, chunk ->
                if (idx > 0) sb.append("<w:r><w:tab/></w:r>")
                sb.append("<w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/><w:sz w:val=\"19\"/></w:rPr>")
                sb.append("<w:t xml:space=\"preserve\">${xmlEscape(chunk.text)}</w:t></w:r>")
            }
            sb.append("</w:p>")
        }
        return sb.toString()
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
        if (isCentered) sb.append("<w:jc w:val=\"center\"/>")
        sb.append("<w:spacing w:before=\"$spaceBeforeDxa\" w:after=\"20\" w:line=\"240\" w:lineRule=\"auto\"/>")
        if (leftIndentDxa > 40) sb.append("<w:ind w:left=\"$leftIndentDxa\"/>")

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
            if (sIdx > 0) sb.append("<w:r><w:tab/></w:r>")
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
        sb.append("<w:tc><w:tcPr><w:tcW w:w=\"$leftColDxa\" w:type=\"dxa\"/><w:vAlign w:val=\"center\"/></w:tcPr>")
        sb.append("<w:p><w:pPr><w:jc w:val=\"center\"/><w:spacing w:before=\"0\" w:after=\"0\"/></w:pPr>")
        sb.append(buildInlineDrawingRunXml(rId, docPrId, imgName, cx, cy))
        sb.append("</w:p></w:tc>")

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

    private fun buildSimpleParagraphXml(text: String, centered: Boolean = false, indentDxa: Int = 0): String {
        if (text.isEmpty()) return "<w:p/>"
        val pPr = StringBuilder("<w:pPr><w:spacing w:before=\"20\" w:after=\"20\"/>")
        if (centered) pPr.append("<w:jc w:val=\"center\"/>")
        if (indentDxa > 60) pPr.append("<w:ind w:left=\"$indentDxa\"/>")
        pPr.append("</w:pPr>")
        return "<w:p>$pPr<w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/>" +
            "<w:sz w:val=\"20\"/></w:rPr><w:t xml:space=\"preserve\">" +
            xmlEscape(text) +
            "</w:t></w:r></w:p>"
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
                        val w = (page.width * scale).toInt().coerceIn(800, 2200)
                        val h = (page.height * scale).toInt().coerceIn(800, 3000)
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
