package com.datadandrama.nodramascanpdf.util

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

object PdfToolbox {

    enum class CompressLevel(val label: String, val desc: String) {
        LIGHT("Light", "Lossless • Teks & gambar utuh"),
        BALANCED("Balanced", "Optimal • Hemat seimbang"),
        MAX("Max", "Paling ringan • Cocok WA")
    }

    fun mergePdfs(context: Context, pdfUris: List<Uri>, outputName: String): Result<File> {
        return runCatching {
            require(pdfUris.size >= 2) { "Pilih minimal 2 file PDF untuk digabung." }
            val outFile = PdfStorageManager.uniqueTargetFile(context, outputName)
            val tempFiles = mutableListOf<File>()
            try {
                val merger = PDFMergerUtility()
                merger.destinationFileName = outFile.absolutePath
                pdfUris.forEachIndexed { idx, uri ->
                    val tmp = File(context.cacheDir, "merge_tmp_${System.currentTimeMillis()}_${idx}.pdf")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(tmp).use { output -> input.copyTo(output) }
                    } ?: error("Gagal membaca file ke-${idx + 1}")
                    tempFiles.add(tmp)
                    merger.addSource(tmp)
                }
                merger.mergeDocuments(null)
                outFile
            } finally {
                tempFiles.forEach { it.delete() }
            }
        }
    }

    fun splitPdf(context: Context, sourceFile: File, rangeText: String, outputName: String): Result<File> {
        return runCatching {
            PDDocument.load(sourceFile).use { srcDoc ->
                val indices = parsePageRange(rangeText, srcDoc.numberOfPages)
                require(indices.isNotEmpty()) { "Rentang halaman tidak valid (maks ${srcDoc.numberOfPages} hal)." }
                val outFile = PdfStorageManager.uniqueTargetFile(context, outputName)
                PDDocument().use { dstDoc ->
                    indices.forEach { pageIndex -> dstDoc.importPage(srcDoc.getPage(pageIndex)) }
                    dstDoc.save(outFile)
                }
                outFile
            }
        }
    }

    /** Putar halaman tertentu (pageIndex >= 0) atau semua halaman (pageIndex == -1) */
    fun rotatePdf(
        context: Context,
        sourceFile: File,
        degrees: Int,
        pageIndex: Int,
        overwriteOriginal: Boolean,
        outputName: String
    ): Result<File> {
        return runCatching {
            val norm = ((degrees % 360) + 360) % 360
            val tmpFile = File(context.cacheDir, "rot_${System.currentTimeMillis()}.pdf")
            PDDocument.load(sourceFile).use { doc ->
                if (pageIndex in 0 until doc.numberOfPages) {
                    val p = doc.getPage(pageIndex)
                    p.rotation = (p.rotation + norm) % 360
                } else {
                    for (i in 0 until doc.numberOfPages) {
                        val p = doc.getPage(i)
                        p.rotation = (p.rotation + norm) % 360
                    }
                }
                doc.save(tmpFile)
            }
            if (overwriteOriginal) {
                tmpFile.copyTo(sourceFile, overwrite = true)
                tmpFile.delete()
                sourceFile
            } else {
                val outFile = PdfStorageManager.uniqueTargetFile(context, outputName)
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
                outFile
            }
        }
    }

    /** Hapus 1 halaman tertentu dari PDF (minimal harus tersisa 1 halaman) */
    fun deletePageFromPdf(sourceFile: File, pageIndex: Int): Result<File> {
        return runCatching {
            PDDocument.load(sourceFile).use { doc ->
                require(doc.numberOfPages > 1) { "Minimal harus tersisa 1 halaman." }
                require(pageIndex in 0 until doc.numberOfPages) { "Nomor halaman tidak valid." }
                doc.removePage(pageIndex)
                val tmp = File(sourceFile.parentFile, ".tmp_del_${System.currentTimeMillis()}.pdf")
                doc.save(tmp)
                tmp.copyTo(sourceFile, overwrite = true)
                tmp.delete()
            }
            sourceFile
        }
    }

    fun compressPdf(context: Context, sourceFile: File, level: CompressLevel, outputName: String): Result<File> {
        return runCatching {
            val outFile = PdfStorageManager.uniqueTargetFile(context, outputName)
            if (level == CompressLevel.LIGHT) {
                PDDocument.load(sourceFile).use { doc -> doc.save(outFile) }
                return@runCatching outFile
            }
            val scale = if (level == CompressLevel.BALANCED) 1.5f else 1.05f
            val quality = if (level == CompressLevel.BALANCED) 68 else 42
            ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    PDDocument().use { outDoc ->
                        for (i in 0 until renderer.pageCount) {
                            renderer.openPage(i).use { page ->
                                val bw = (page.width * scale).toInt().coerceAtLeast(400)
                                val bh = (page.height * scale).toInt().coerceAtLeast(400)
                                val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                val baos = ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                                bmp.recycle()
                                val pdPage = PDPage(PDRectangle(page.width.toFloat(), page.height.toFloat()))
                                outDoc.addPage(pdPage)
                                val pdImg = JPEGFactory.createFromByteArray(outDoc, baos.toByteArray())
                                PDPageContentStream(outDoc, pdPage).use { cs ->
                                    cs.drawImage(pdImg, 0f, 0f, pdPage.mediaBox.width, pdPage.mediaBox.height)
                                }
                            }
                        }
                        outDoc.save(outFile)
                    }
                }
            }
            outFile
        }
    }

    fun imagesToPdf(context: Context, imageUris: List<Uri>, paperMode: String, outputName: String): Result<File> {
        return runCatching {
            require(imageUris.isNotEmpty()) { "Pilih minimal 1 gambar dari galeri." }
            val outFile = PdfStorageManager.uniqueTargetFile(context, outputName)
            val pdfDoc = PdfDocument()
            imageUris.forEachIndexed { idx, uri ->
                val bmp = decodeScaledBitmap(context, uri, 1654) ?: return@forEachIndexed
                val pageW: Int
                val pageH: Int
                when (paperMode) {
                    "A4" -> { pageW = 595; pageH = 842 }
                    "F4" -> { pageW = 610; pageH = 935 }
                    else -> { pageW = bmp.width; pageH = bmp.height }
                }
                val info = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
                val page = pdfDoc.startPage(info)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                val margin = if (paperMode == "Auto") 0f else 18f
                val ratio = minOf((pageW - margin * 2) / bmp.width, (pageH - margin * 2) / bmp.height)
                val dw = bmp.width * ratio
                val dh = bmp.height * ratio
                canvas.drawBitmap(bmp, null, RectF((pageW - dw) / 2f, (pageH - dh) / 2f, (pageW + dw) / 2f, (pageH + dh) / 2f), null)
                pdfDoc.finishPage(page)
                bmp.recycle()
            }
            FileOutputStream(outFile).use { pdfDoc.writeTo(it) }
            pdfDoc.close()
            outFile
        }
    }

    fun stampSignatureOnPdf(
        context: Context,
        sourceFile: File,
        signatureBitmap: Bitmap,
        pageIndex: Int,
        outputName: String
    ): Result<File> {
        return runCatching {
            val outFile = PdfStorageManager.uniqueTargetFile(context, outputName)
            PDDocument.load(sourceFile).use { doc ->
                val safeIdx = pageIndex.coerceIn(0, doc.numberOfPages - 1)
                val page = doc.getPage(safeIdx)
                val pdImg = LosslessFactory.createFromImage(doc, signatureBitmap)
                val sigW = page.mediaBox.width * 0.28f
                val sigH = sigW * (signatureBitmap.height.toFloat() / signatureBitmap.width.toFloat())
                val x = page.mediaBox.width - sigW - 36f
                val y = 44f
                PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                    cs.drawImage(pdImg, x, y, sigW, sigH)
                }
                doc.save(outFile)
            }
            outFile
        }
    }

    fun protectPdf(context: Context, sourceFile: File, password: String, outputName: String): Result<File> {
        return runCatching {
            require(password.length >= 3) { "Password minimal 3 karakter." }
            val outFile = PdfStorageManager.uniqueTargetFile(context, outputName)
            PDDocument.load(sourceFile).use { doc ->
                val spp = StandardProtectionPolicy(password, password, AccessPermission()).apply {
                    encryptionKeyLength = 128
                }
                doc.protect(spp)
                doc.save(outFile)
            }
            outFile
        }
    }

    fun exportPdfPagesToGallery(context: Context, sourceFile: File): Result<Int> {
        return runCatching {
            var count = 0
            val baseName = sourceFile.nameWithoutExtension
            ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    for (i in 0 until renderer.pageCount) {
                        renderer.openPage(i).use { page ->
                            val bmp = Bitmap.createBitmap(page.width * 2, page.height * 2, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            saveBitmapToGallery(context, bmp, "${baseName}_hal_${i + 1}.jpg")
                            bmp.recycle()
                            count++
                        }
                    }
                }
            }
            count
        }
    }

    private fun saveBitmapToGallery(context: Context, bmp: Bitmap, fileName: String) {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/noDramaScanPDF")
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
            resolver.openOutputStream(uri)?.use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "noDramaScanPDF")
            if (!dir.exists()) dir.mkdirs()
            FileOutputStream(File(dir, fileName)).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        }
    }

    private fun decodeScaledBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun parsePageRange(input: String, maxPages: Int): List<Int> {
        val result = mutableListOf<Int>()
        input.split(",").forEach { part ->
            val token = part.trim()
            if (token.isEmpty()) return@forEach
            if (token.contains("-")) {
                val seg = token.split("-")
                val start = seg.getOrNull(0)?.trim()?.toIntOrNull() ?: return@forEach
                val end = seg.getOrNull(1)?.trim()?.toIntOrNull() ?: return@forEach
                for (p in start..end) if (p in 1..maxPages) result.add(p - 1)
            } else {
                val single = token.toIntOrNull() ?: return@forEach
                if (single in 1..maxPages) result.add(single - 1)
            }
        }
        return result.distinct()
    }
}
