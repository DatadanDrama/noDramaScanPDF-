package com.datadandrama.nodramascanpdf

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.datadandrama.nodramascanpdf.model.ScannedPdfItem
import com.datadandrama.nodramascanpdf.ui.theme.*
import com.datadandrama.nodramascanpdf.util.PdfStorageManager
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            NoDramaScanTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = StudioBg
                ) {
                    NoDramaScanHomeScreen(activity = this)
                }
            }
        }
    }
}

@Composable
fun NoDramaScanHomeScreen(activity: Activity) {
    val context = LocalContext.current

    var allowGallery by remember { mutableStateOf(true) }
    var fullCleanMode by remember { mutableStateOf(true) }
    var pdfList by remember { mutableStateOf(PdfStorageManager.listScannedPdfs(context)) }
    var renamingItem by remember { mutableStateOf<ScannedPdfItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingItem by remember { mutableStateOf<ScannedPdfItem?>(null) }

    fun refreshList() {
        pdfList = PdfStorageManager.listScannedPdfs(context)
    }

    // Launcher untuk hasil scan dari Google ML Kit Document Scanner
    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { activityResult ->
        if (activityResult.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(activityResult.data)
            val pdf = scanResult?.pdf
            if (pdf != null) {
                val savedFile = PdfStorageManager.savePdfFromUri(context, pdf.uri)
                if (savedFile != null) {
                    refreshList()
                    Toast.makeText(
                        context,
                        "Tersimpan: ${savedFile.name} (${pdf.pageCount} halaman)",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(context, "Gagal menyimpan file PDF.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun startDocumentScan() {
        val scannerMode = if (fullCleanMode) {
            GmsDocumentScannerOptions.SCANNER_MODE_FULL
        } else {
            GmsDocumentScannerOptions.SCANNER_MODE_BASE_WITH_FILTER
        }

        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(allowGallery)
            .setPageLimit(30)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF,
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
            )
            .setScannerMode(scannerMode)
            .build()

        val scanner = GmsDocumentScanning.getClient(options)
        scanner.getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                Toast.makeText(
                    context,
                    "Scanner belum siap: ${e.localizedMessage ?: "Pastikan Google Play Services aktif"}",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    Scaffold(
        containerColor = StudioBg,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { startDocumentScan() },
                containerColor = StudioEmerald,
                contentColor = Color(0xFF052E16),
                shape = RoundedCornerShape(18.dp),
                icon = { Icon(Icons.Rounded.DocumentScanner, contentDescription = "Scan") },
                text = { Text("Scan PDF", fontWeight = FontWeight.ExtraBold) }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp)
        ) {
            Spacer(modifier = Modifier.height(14.dp))

            // Brand Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(listOf(StudioEmerald, StudioEmeraldDark))
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DocumentScanner,
                            contentDescription = "Logo",
                            tint = Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "noDramaScanPDF",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = StudioTextPrimary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Surface(
                                color = StudioEmerald.copy(alpha = 0.18f),
                                shape = RoundedCornerShape(6.dp),
                                border = BorderStroke(1.dp, StudioEmerald.copy(alpha = 0.45f))
                            ) {
                                Text(
                                    text = "v2.0",
                                    color = StudioEmerald,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = "Studio Edition • by DatadanDrama",
                            fontSize = 11.sp,
                            color = StudioTextSecondary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Hero Scan Card
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xFF059669), Color(0xFF0F766E), Color(0xFF064E3B))
                        )
                    )
                    .clickable { startDocumentScan() }
                    .padding(20.dp)
            ) {
                Column {
                    Surface(
                        color = Color.Black.copy(alpha = 0.25f),
                        shape = RoundedCornerShape(50.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.VerifiedUser,
                                contentDescription = null,
                                tint = Color(0xFFA7F3D0),
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                "Auto-Crop • Anti-Mleyot • Hapus Bayangan",
                                color = Color(0xFFECFDF5),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Scan Dokumen Jadi PDF
Presisi Seperti Alat Scan",
                        color = Color.White,
                        fontSize = 19.sp,
                        lineHeight = 25.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Deteksi tepi otomatis, lurus 90° rapi, bersih dari bayangan, langsung multi-halaman.",
                        color = Color(0xFFD1FAE5),
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                    Spacer(modifier = Modifier.height(16.dp))

                    Button(
                        onClick = { startDocumentScan() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF064E3B)
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Icon(Icons.Rounded.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Mulai Scan Sekarang", fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Quick Scan Option Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilterChip(
                    selected = fullCleanMode,
                    onClick = { fullCleanMode = !fullCleanMode },
                    label = { Text("Mode Bersih Penuh", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                    leadingIcon = {
                        Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = allowGallery,
                    onClick = { allowGallery = !allowGallery },
                    label = { Text("Impor Galeri", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                    leadingIcon = {
                        Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Recent Scanned PDFs Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "HASIL SCAN TERSIMPAN",
                    color = StudioTextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
                Text(
                    text = "${pdfList.size} file",
                    color = StudioEmerald,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (pdfList.isEmpty()) {
                Surface(
                    color = StudioCard,
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, StudioCardBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            Icons.Rounded.Description,
                            contentDescription = null,
                            tint = StudioTextSecondary,
                            modifier = Modifier.size(40.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            "Belum ada dokumen scan",
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = StudioTextPrimary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Tekan tombol Scan PDF untuk mulai memindai dokumen pertamamu.",
                            fontSize = 12.sp,
                            color = StudioTextSecondary
                        )
                    }
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 90.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(pdfList, key = { it.file.absolutePath }) { item ->
                        PdfFileCard(
                            item = item,
                            onOpen = { PdfStorageManager.openPdf(context, item.file) },
                            onShare = { PdfStorageManager.sharePdf(context, item.file) },
                            onRename = {
                                renameText = item.displayName.removeSuffix(".pdf")
                                renamingItem = item
                            },
                            onDelete = { deletingItem = item }
                        )
                    }
                }
            }
        }
    }

    // Rename Dialog
    renamingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { renamingItem = null },
            containerColor = StudioCard,
            title = { Text("Ubah Nama PDF", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("Nama file (tanpa .pdf)") }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (PdfStorageManager.renamePdf(item.file, renameText)) {
                            refreshList()
                            renamingItem = null
                        } else {
                            Toast.makeText(context, "Nama tidak valid atau sudah dipakai.", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) { Text("Simpan") }
            },
            dismissButton = {
                TextButton(onClick = { renamingItem = null }) { Text("Batal") }
            }
        )
    }

    // Delete Dialog
    deletingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { deletingItem = null },
            containerColor = StudioCard,
            title = { Text("Hapus Dokumen?", fontWeight = FontWeight.Bold) },
            text = { Text("File "${item.displayName}" akan dihapus permanen dari HP.") },
            confirmButton = {
                Button(
                    onClick = {
                        PdfStorageManager.deletePdf(item.file)
                        refreshList()
                        deletingItem = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                ) { Text("Hapus", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { deletingItem = null }) { Text("Batal") }
            }
        )
    }
}

@Composable
private fun PdfFileCard(
    item: ScannedPdfItem,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        color = StudioCard,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, StudioCardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen() }
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFEF4444).copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Rounded.PictureAsPdf,
                    contentDescription = null,
                    tint = Color(0xFFF87171),
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    color = StudioTextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${item.pageCount} hal • ${item.sizeLabel} • ${item.dateLabel}",
                    color = StudioTextSecondary,
                    fontSize = 11.sp
                )
            }
            IconButton(onClick = onRename, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Edit, contentDescription = "Rename", tint = StudioTextSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onShare, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Share, contentDescription = "Share", tint = StudioEmerald, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = Color(0xFFF87171), modifier = Modifier.size(18.dp))
            }
        }
    }
}
