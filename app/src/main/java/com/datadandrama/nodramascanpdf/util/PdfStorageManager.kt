package com.datadandrama.nodramascanpdf.util

import android.content.Context
import android.content.Intent
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import com.datadandrama.nodramascanpdf.model.ScannedPdfItem
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PdfStorageManager {

    private fun getScansDir(context: Context): File {
        val dir = File(context.filesDir, "scans")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun generateDefaultFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        return "Scan_${stamp}.pdf"
    }

    fun savePdfFromUri(context: Context, sourceUri: Uri, customName: String? = null): File? {
        return try {
            val safeName = (customName?.trim()?.takeIf { it.isNotEmpty() } ?: generateDefaultFileName())
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .let { if (it.lowercase(Locale.getDefault()).endsWith(".pdf")) it else "$it.pdf" }

            var target = File(getScansDir(context), safeName)
            if (target.exists()) {
                val base = safeName.removeSuffix(".pdf")
                target = File(getScansDir(context), "${base}_${System.currentTimeMillis() % 10000}.pdf")
            }

            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                }
            }
            target
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun listScannedPdfs(context: Context): List<ScannedPdfItem> {
        val dir = getScansDir(context)
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("pdf", ignoreCase = true) }
            ?: return emptyList()

        val dateFmt = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale("id", "ID"))

        return files
            .sortedByDescending { it.lastModified() }
            .map { file ->
                ScannedPdfItem(
                    file = file,
                    displayName = file.name,
                    sizeLabel = formatSize(file.length()),
                    dateLabel = dateFmt.format(Date(file.lastModified())),
                    pageCount = countPdfPages(file)
                )
            }
    }

    fun renamePdf(file: File, newBaseName: String): Boolean {
        val clean = newBaseName.trim()
            .removeSuffix(".pdf")
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (clean.isEmpty()) return false
        val target = File(file.parentFile, "$clean.pdf")
        if (target.exists()) return false
        return file.renameTo(target)
    }

    fun deletePdf(file: File): Boolean = if (file.exists()) file.delete() else false

    fun openPdf(context: Context, file: File) {
        val uri = getShareUri(context, file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Buka PDF dengan..."))
    }

    fun sharePdf(context: Context, file: File) {
        val uri = getShareUri(context, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Bagikan ${file.name}"))
    }

    private fun getShareUri(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }

    private fun countPdfPages(file: File): Int {
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer -> renderer.pageCount }
            }
        } catch (_: Exception) {
            1
        }
    }

    private fun formatSize(bytes: Long): String {
        val kb = bytes / 1024.0
        return if (kb >= 1024.0) {
            String.format(Locale.US, "%.2f MB", kb / 1024.0)
        } else {
            String.format(Locale.US, "%.0f KB", kb)
        }
    }
}
