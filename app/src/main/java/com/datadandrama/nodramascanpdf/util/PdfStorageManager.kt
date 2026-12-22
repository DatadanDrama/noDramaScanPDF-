package com.datadandrama.nodramascanpdf.util

import android.content.Context
import android.content.Intent
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.datadandrama.nodramascanpdf.model.ScannedPdfItem
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PdfStorageManager {

    fun getScansDir(context: Context): File {
        val dir = File(context.filesDir, "scans")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun generateDefaultFileName(prefix: String = "Scan"): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        return "${prefix}_${stamp}.pdf"
    }

    fun uniqueTargetFile(context: Context, desiredName: String, ext: String = "pdf"): File {
        val cleanExt = ext.trimStart('.').lowercase(Locale.getDefault())
        val cleanBase = desiredName.trim()
            .removeSuffix(".pdf")
            .removeSuffix(".PDF")
            .removeSuffix(".docx")
            .removeSuffix(".DOCX")
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "Dokumen" }
        var target = File(getScansDir(context), "$cleanBase.$cleanExt")
        var idx = 1
        while (target.exists()) {
            target = File(getScansDir(context), "${cleanBase}_${idx}.$cleanExt")
            idx++
        }
        return target
    }

    fun savePdfFromUri(context: Context, sourceUri: Uri, customName: String? = null): File? {
        return try {
            val baseName = customName?.takeIf { it.isNotBlank() } ?: generateDefaultFileName("Scan")
            val target = uniqueTargetFile(context, baseName, "pdf")
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            target
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun getUriDisplayName(context: Context, uri: Uri): String {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
            } ?: "file.pdf"
        } catch (_: Exception) {
            "file.pdf"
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
                    sizeBytes = file.length(),
                    sizeLabel = formatSize(file.length()),
                    dateLabel = dateFmt.format(Date(file.lastModified())),
                    pageCount = countPdfPages(file)
                )
            }
    }

    fun renamePdf(file: File, newBaseName: String): Boolean {
        val clean = newBaseName.trim()
            .removeSuffix(".pdf")
            .removeSuffix(".PDF")
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (clean.isEmpty()) return false
        val target = File(file.parentFile, "$clean.pdf")
        if (target.exists()) return false
        return file.renameTo(target)
    }

    fun deletePdf(file: File): Boolean = if (file.exists()) file.delete() else false

    fun openExternalFile(context: Context, file: File, mimeType: String) {
        val uri = getShareUri(context, file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Buka ${file.name} dengan..."))
    }

    fun shareFile(context: Context, file: File, mimeType: String = "application/pdf") {
        val uri = getShareUri(context, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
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

    fun countPdfPages(file: File): Int {
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer -> renderer.pageCount }
            }
        } catch (_: Exception) {
            1
        }
    }

    fun formatSize(bytes: Long): String {
        val kb = bytes / 1024.0
        return if (kb >= 1024.0) {
            String.format(Locale.US, "%.2f MB", kb / 1024.0)
        } else {
            String.format(Locale.US, "%.0f KB", kb)
        }
    }
}
