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
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Mesin konversi PDF -> Word (.docx) v2.3.0 (100% On-Device / Tanpa Bloat APK):
 * - Mode SMART_OCR:
 *   1) Jika PDF berbasis teks digital -> ekstrak langsung via PDFBox (sortByPosition).
 *   2) Jika PDF hasil scan gambar -> jalankan Google ML Kit OCR v2 (Play Services) per halaman,
 *      kelompokkan koordinat Y menjadi baris, dan kelompokkan kolom X terpisah menjadi TABEL Word (<w:tbl>) otomatis!
 * - Mode VISUAL_EXACT:
 *   Menyematkan gambar halaman tajam 1:1 di dalam .docx (stempel/TTD/layout desain utuh persis PDF).
 */
object PdfToWordConverter {

    enum class ConvertMode(val label: String, val desc: String) {
        SMART_OCR("OCR Editable (Teks & Tabel)", "Direkomendasikan • Ubah PDF teks/scan jadi Word yang bisa diedit"),
        VISUAL_EXACT("Layout Visual 1:1", "Simpan tampilan persis PDF asli (cocok surat berstempel/TTD)")
    }

    data class ConvertOutcome(
        val docxFile: File,
        val engineUsed: String,
        val pageCount: Int,
        val tablesDetected: Int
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
                val images = renderPagesAsJpeg(pdfFile, 2.0f)
                writeImageDocx(outFile, images)
                return@runCatching ConvertOutcome(outFile, "Layout Visual 1:1", images.size, 0)
            }

            // 1. Cek dulu apakah PDF memiliki lapisan teks digital
            val digitalPages = mutableListOf<String>()
            PDDocument.load(pdfFile).use { doc ->
                val stripper = PDFTextStripper().apply { sortByPosition = true }
                for (i in 1..doc.numberOfPages) {
                    stripper.startPage = i
                    stripper.endPage = i
                    digitalPages.add(stripper.getText(doc).trim())
                }
            }
            val digitalCharCount = digitalPages.sumOf { it.replace(Regex("\\s+"), "").length }
            if (digitalCharCount >= 30) {
                val tableCount = writeDigitalTextDocx(outFile, digitalPages)
                return@runCatching ConvertOutcome(
                    outFile,
                    "Teks Digital Presisi (PDFBox)",
                    digitalPages.size,
                    tableCount
                )
            }

            // 2. Fallback cerdas untuk PDF hasil SCAN: jalankan Google ML Kit OCR v2!
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val ocrPages = mutableListOf<List<List<OcrChunk>>>()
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
                                ocrPages.add(groupChunksIntoRows(chunks))
                                bmp.recycle()
                            }
                        }
                    }
                }
            } finally {
                recognizer.close()
            }

            val totalOcrLines = ocrPages.sumOf { rows -> rows.sumOf { it.size } }
            if (totalOcrLines == 0) {
                val images = renderPagesAsJpeg(pdfFile, 2.0f)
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

    /** Kelompokkan fragmen teks dengan posisi vertikal (Y) berdekatan menjadi 1 baris */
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
                if (kotlin.math.abs(chunk.centerY - avgY) <= tol) {
                    targetRow.add(chunk)
                } else {
                    rows.add(mutableListOf(chunk))
                }
            }
        }
        return rows.map { row -> row.sortedBy { it.box.left } }
    }

    /** Tulis hasil OCR menjadi paragraf editable & tabel <w:tbl> nyata saat mendeteksi kolom sejajar */
    private fun writeOcrStructuredDocx(outFile: File, pages: List<List<List<OcrChunk>>>): Int {
        val body = StringBuilder()
        var tableCount = 0

        pages.forEachIndexed { pageIdx, rows ->
            var r = 0
            while (r < rows.size) {
                val row = rows[r]
                if (row.size >= 2) {
                    // Kumpulkan baris berurutan yang punya >= 2 kolom -> buat Tabel Word (<w:tbl>)!
                    val tableRows = mutableListOf<List<String>>()
                    while (r < rows.size && rows[r].size >= 2) {
                        tableRows.add(rows[r].map { it.text })
                        r++
                    }
                    val maxCols = tableRows.maxOf { it.size }.coerceAtLeast(2)
                    body.append(buildWordTableXml(tableRows, maxCols))
                    tableCount++
                } else {
                    val lineText = row.firstOrNull()?.text ?: ""
                    body.append(buildParagraphXml(lineText))
                    r++
                }
            }
            if (pageIdx < pages.lastIndex) {
                body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            }
        }
        body.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"900\" w:right=\"900\" w:bottom=\"900\" w:left=\"900\"/></w:sectPr>")
        saveBasicDocxZip(outFile, body.toString())
        return tableCount
    }

    /** Tulis PDF digital teks ke Word, mendeteksi baris tabulasi/spasi kolom ganda sebagai tabel */
    private fun writeDigitalTextDocx(outFile: File, pages: List<String>): Int {
        val body = StringBuilder()
        var tableCount = 0

        pages.forEachIndexed { pageIdx, rawPage ->
            val lines = rawPage.split(Regex("\\r?\\n"))
            var i = 0
            while (i < lines.size) {
                val cols = splitMultiColumnLine(lines[i])
                if (cols.size >= 2) {
                    val tableRows = mutableListOf<List<String>>()
                    while (i < lines.size) {
                        val c = splitMultiColumnLine(lines[i])
                        if (c.size >= 2) {
                            tableRows.add(c)
                            i++
                        } else break
                    }
                    val maxCols = tableRows.maxOf { it.size }.coerceAtLeast(2)
                    body.append(buildWordTableXml(tableRows, maxCols))
                    tableCount++
                } else {
                    body.append(buildParagraphXml(lines[i].trimEnd()))
                    i++
                }
            }
            if (pageIdx < pages.lastIndex) {
                body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            }
        }
        body.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1000\" w:right=\"1000\" w:bottom=\"1000\" w:left=\"1000\"/></w:sectPr>")
        saveBasicDocxZip(outFile, body.toString())
        return tableCount
    }

    private fun splitMultiColumnLine(line: String): List<String> {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.split(Regex("(?:\\t+|\\s{3,})"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun buildParagraphXml(text: String): String {
        if (text.isEmpty()) return "<w:p/>"
        return "<w:p><w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/>" +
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
                sb.append(buildParagraphXml(cellText))
                sb.append("</w:tc>")
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl><w:p/>")
        return sb.toString()
    }

    private fun saveBasicDocxZip(outFile: File, bodyXml: String) {
        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            putTextEntry(
                zos,
                "[Content_Types].xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                    "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                    "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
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
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"/>"
            )
            putTextEntry(
                zos,
                "word/document.xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
                    "<w:body>$bodyXml</w:body></w:document>"
            )
        }
    }

    private fun renderPagesAsJpeg(pdfFile: File, scale: Float): List<Pair<ByteArray, Pair<Int, Int>>> {
        val list = mutableListOf<Pair<ByteArray, Pair<Int, Int>>>()
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                for (i in 0 until renderer.pageCount) {
                    renderer.openPage(i).use { page ->
                        val w = (page.width * scale).toInt().coerceIn(600, 1800)
                        val h = (page.height * scale).toInt().coerceIn(600, 2400)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        val baos = ByteArrayOutputStream()
                        bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos)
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
        images.forEachIndexed { idx, (_, dims) ->
            val rId = "rId${idx + 1}"
            val imgNum = idx + 1
            rels.append(
                "<Relationship Id=\"$rId\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/page_$imgNum.jpg\"/>"
            )
            val cx = 5486400L
            val ratio = dims.second.toDouble() / dims.first.coerceAtLeast(1).toDouble()
            val cy = (cx * ratio).toLong().coerceAtMost(8400000L)

            body.append(
                "<w:p><w:r><w:drawing>" +
                    "<wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">" +
                    "<wp:extent cx=\"$cx\" cy=\"$cy\"/>" +
                    "<wp:docPr id=\"$imgNum\" name=\"Page $imgNum\"/>" +
                    "<a:graphic xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">" +
                    "<a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
                    "<pic:pic xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
                    "<pic:nvPicPr><pic:cNvPr id=\"$imgNum\" name=\"page_$imgNum.jpg\"/><pic:cNvPicPr/></pic:nvPicPr>" +
                    "<pic:blipFill><a:blip r:embed=\"$rId\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
                    "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
                    "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr>" +
                    "</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"
            )
            if (idx < images.lastIndex) body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
        }
        body.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"567\" w:right=\"567\" w:bottom=\"567\" w:left=\"567\"/></w:sectPr>")

        ZipOutputStream(FileOutputStream(outFile)).use { zos ->
            putTextEntry(
                zos,
                "[Content_Types].xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                    "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                    "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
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
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">$rels</Relationships>"
            )
            putTextEntry(
                zos,
                "word/document.xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" " +
                    "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" " +
                    "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\">" +
                    "<w:body>$body</w:body></w:document>"
            )
            images.forEachIndexed { idx, (bytes, _) ->
                zos.putNextEntry(ZipEntry("word/media/page_${idx + 1}.jpg"))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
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
