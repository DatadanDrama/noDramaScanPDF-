package com.datadandrama.nodramascanpdf

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.datadandrama.nodramascanpdf.model.ScannedPdfItem
import com.datadandrama.nodramascanpdf.ui.theme.*
import com.datadandrama.nodramascanpdf.util.PdfStorageManager
import com.datadandrama.nodramascanpdf.util.PdfToolbox
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class BottomTab { HOME, FILES }
private enum class ActiveTool { NONE, SPLIT, COMPRESS, ROTATE, SIGN, PROTECT, IMG_PAPER }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PDFBoxResourceLoader.init(applicationContext)
        setContent {
            var isDark by remember { mutableStateOf(true) }
            NoDramaScanTheme(darkTheme = isDark) {
                NoDramaStudioApp(
                    activity = this,
                    isDark = isDark,
                    onToggleTheme = { isDark = !isDark }
                )
            }
        }
    }
}

@Composable
private fun NoDramaStudioApp(
    activity: Activity,
    isDark: Boolean,
    onToggleTheme: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentTab by remember { mutableStateOf(BottomTab.HOME) }
    var searchQuery by remember { mutableStateOf("") }
    var pdfList by remember { mutableStateOf(PdfStorageManager.listScannedPdfs(context)) }
    var isProcessing by remember { mutableStateOf(false) }
    var processingLabel by remember { mutableStateOf("Memproses PDF...") }

    // Dialog states
    var activeTool by remember { mutableStateOf(ActiveTool.NONE) }
    var selectedFile by remember { mutableStateOf<File?>(null) }
    var pendingImages by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var renamingItem by remember { mutableStateOf<ScannedPdfItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingItem by remember { mutableStateOf<ScannedPdfItem?>(null) }
    var toolPickCallback by remember { mutableStateOf<((File) -> Unit)?>(null) }
    var showFilePickerDialog by remember { mutableStateOf(false) }

    fun refreshList() {
        pdfList = PdfStorageManager.listScannedPdfs(context)
    }

    fun showMsg(msg: String) {
        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
    }

    fun runTask(label: String, block: () -> String) {
        scope.launch {
            processingLabel = label
            isProcessing = true
            val resultMsg = withContext(Dispatchers.IO) { block() }
            refreshList()
            isProcessing = false
            showMsg(resultMsg)
        }
    }

    // 1. ML Kit Document Scanner Launcher (Auto-Crop, Anti-Mleyot, Remove Shadow, Filter, Multi-page PDF)
    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(res.data)
            val pdf = scanResult?.pdf
            if (pdf != null) {
                val saved = PdfStorageManager.savePdfFromUri(context, pdf.uri)
                if (saved != null) {
                    refreshList()
                    showMsg("Scan tersimpan: ${saved.name} (${pdf.pageCount} hal)")
                } else {
                    showMsg("Gagal menyimpan PDF hasil scan.")
                }
            }
        }
    }

    fun launchCameraScanner() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(50)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF,
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
            )
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()

        GmsDocumentScanning.getClient(options)
            .getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e ->
                showMsg("Scanner belum siap: ${e.localizedMessage ?: "Pastikan Google Play Services aktif"}")
            }
    }

    // 2. Gallery Multi-Photo Picker (REAL working Galeri & Foto->PDF!)
    val galleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(30)
    ) { uris ->
        if (uris.isNotEmpty()) {
            pendingImages = uris
            activeTool = ActiveTool.IMG_PAPER
        }
    }

    fun openGalleryToPdf() {
        galleryPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    // 3. Multi-PDF Picker for Merge (Gabung)
    val mergePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.size >= 2) {
            runTask("Menggabungkan ${uris.size} PDF...") {
                val res = PdfToolbox.mergePdfs(context, uris, PdfStorageManager.generateDefaultFileName("Gabung"))
                res.fold(
                    onSuccess = { f -> "Berhasil digabung: ${f.name} (${PdfStorageManager.formatSize(f.length())})" },
                    onFailure = { e -> "Gagal gabung: ${e.localizedMessage}" }
                )
            }
        } else if (uris.size == 1) {
            showMsg("Pilih minimal 2 file PDF untuk digabung.")
        }
    }

    // 4. Single External PDF Picker (for Split / Compress / Rotate / Sign / Lock / PDF->JPG)
    val singleExternalPdfPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val imported = PdfStorageManager.savePdfFromUri(
                context,
                uri,
                PdfStorageManager.getUriDisplayName(context, uri)
            )
            if (imported != null) {
                refreshList()
                toolPickCallback?.invoke(imported)
            } else {
                showMsg("Gagal membuka file PDF dari penyimpanan.")
            }
        }
    }

    fun requestPdfForTool(onPicked: (File) -> Unit) {
        toolPickCallback = onPicked
        if (pdfList.isEmpty()) {
            singleExternalPdfPicker.launch(arrayOf("application/pdf"))
        } else {
            showFilePickerDialog = true
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            StudioBottomNav(
                currentTab = currentTab,
                batchCount = pdfList.size,
                onSelectTab = { currentTab = it },
                onScanClick = { launchCameraScanner() }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentTab) {
                BottomTab.HOME -> HomeStudioScreen(
                    isDark = isDark,
                    pdfList = pdfList,
                    onToggleTheme = onToggleTheme,
                    onScanCamera = { launchCameraScanner() },
                    onOpenGallery = { openGalleryToPdf() },
                    onMerge = { mergePicker.launch(arrayOf("application/pdf")) },
                    onSplit = {
                        requestPdfForTool { file ->
                            selectedFile = file
                            activeTool = ActiveTool.SPLIT
                        }
                    },
                    onCompress = {
                        requestPdfForTool { file ->
                            selectedFile = file
                            activeTool = ActiveTool.COMPRESS
                        }
                    },
                    onRotate = {
                        requestPdfForTool { file ->
                            selectedFile = file
                            activeTool = ActiveTool.ROTATE
                        }
                    },
                    onSign = {
                        requestPdfForTool { file ->
                            selectedFile = file
                            activeTool = ActiveTool.SIGN
                        }
                    },
                    onPdfToJpg = {
                        requestPdfForTool { file ->
                            runTask("Export halaman ke Galeri...") {
                                PdfToolbox.exportPdfPagesToGallery(context, file).fold(
                                    onSuccess = { n -> "$n halaman disimpan ke Pictures/noDramaScanPDF" },
                                    onFailure = { e -> "Gagal export JPG: ${e.localizedMessage}" }
                                )
                            }
                        }
                    },
                    onProtect = {
                        requestPdfForTool { file ->
                            selectedFile = file
                            activeTool = ActiveTool.PROTECT
                        }
                    },
                    onSeeAllFiles = { currentTab = BottomTab.FILES },
                    onOpenPdf = { PdfStorageManager.openPdf(context, it.file) },
                    onSharePdf = { PdfStorageManager.sharePdf(context, it.file) },
                    onRenamePdf = {
                        renameText = it.displayName.removeSuffix(".pdf")
                        renamingItem = it
                    },
                    onDeletePdf = { deletingItem = it }
                )

                BottomTab.FILES -> FilesLibraryScreen(
                    pdfList = pdfList,
                    searchQuery = searchQuery,
                    onSearchChange = { searchQuery = it },
                    onImportPdf = {
                        singleExternalPdfPicker.launch(arrayOf("application/pdf"))
                    },
                    onOpenPdf = { PdfStorageManager.openPdf(context, it.file) },
                    onSharePdf = { PdfStorageManager.sharePdf(context, it.file) },
                    onRenamePdf = {
                        renameText = it.displayName.removeSuffix(".pdf")
                        renamingItem = it
                    },
                    onDeletePdf = { deletingItem = it }
                )
            }

            if (isProcessing) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.65f)),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(22.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 28.dp, vertical = 22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CircularProgressIndicator(color = EmeraldMain)
                            Spacer(modifier = Modifier.height(14.dp))
                            Text(processingLabel, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
    }

    // Dialog pilih PDF (dari riwayat atau dari penyimpanan HP)
    if (showFilePickerDialog) {
        AlertDialog(
            onDismissRequest = { showFilePickerDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Pilih File PDF", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            showFilePickerDialog = false
                            singleExternalPdfPicker.launch(arrayOf("application/pdf"))
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Pilih dari Penyimpanan HP", fontWeight = FontWeight.Bold)
                    }
                    HorizontalDivider()
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 260.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(pdfList) { item ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showFilePickerDialog = false
                                        toolPickCallback?.invoke(item.file)
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Rounded.PictureAsPdf, contentDescription = null, tint = Color(0xFFF87171), modifier = Modifier.size(20.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(item.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                        Text("${item.pageCount} hal • ${item.sizeLabel}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showFilePickerDialog = false }) { Text("Batal") } }
        )
    }

    // Tool Dialog: Foto -> PDF (pilih ukuran kertas)
    if (activeTool == ActiveTool.IMG_PAPER && pendingImages.isNotEmpty()) {
        var paperMode by remember { mutableStateOf("A4") }
        AlertDialog(
            onDismissRequest = { activeTool = ActiveTool.NONE; pendingImages = emptyList() },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Foto ke PDF (${pendingImages.size} gambar)", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Pilih ukuran kertas PDF:", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("A4", "F4", "Auto").forEach { mode ->
                            FilterChip(
                                selected = paperMode == mode,
                                onClick = { paperMode = mode },
                                label = { Text(mode, fontWeight = FontWeight.Bold) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val uris = pendingImages
                    activeTool = ActiveTool.NONE
                    pendingImages = emptyList()
                    runTask("Membuat PDF dari ${uris.size} foto...") {
                        PdfToolbox.imagesToPdf(
                            context, uris, paperMode, PdfStorageManager.generateDefaultFileName("Foto")
                        ).fold(
                            onSuccess = { f -> "Berhasil dibuat: ${f.name} (${PdfStorageManager.formatSize(f.length())})" },
                            onFailure = { e -> "Gagal membuat PDF: ${e.localizedMessage}" }
                        )
                    }
                }) { Text("Buat PDF") }
            },
            dismissButton = {
                TextButton(onClick = { activeTool = ActiveTool.NONE; pendingImages = emptyList() }) { Text("Batal") }
            }
        )
    }

    // Tool Dialog: Pisah PDF
    if (activeTool == ActiveTool.SPLIT && selectedFile != null) {
        val file = selectedFile!!
        val total = remember(file) { PdfStorageManager.countPdfPages(file) }
        var rangeText by remember { mutableStateOf(if (total >= 2) "1-2" else "1") }
        AlertDialog(
            onDismissRequest = { activeTool = ActiveTool.NONE },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Pisah Halaman PDF", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${file.name} ($total halaman)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = rangeText,
                        onValueChange = { rangeText = it },
                        singleLine = true,
                        label = { Text("Rentang halaman (contoh: 1-2,4)") }
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    activeTool = ActiveTool.NONE
                    runTask("Memisahkan halaman PDF...") {
                        PdfToolbox.splitPdf(context, file, rangeText, "${file.nameWithoutExtension}_pisah").fold(
                            onSuccess = { f -> "Tersimpan: ${f.name}" },
                            onFailure = { e -> "Gagal pisah: ${e.localizedMessage}" }
                        )
                    }
                }) { Text("Pisahkan") }
            },
            dismissButton = { TextButton(onClick = { activeTool = ActiveTool.NONE }) { Text("Batal") } }
        )
    }

    // Tool Dialog: Kompres Aman (Light / Balanced / Max)
    if (activeTool == ActiveTool.COMPRESS && selectedFile != null) {
        val file = selectedFile!!
        var level by remember { mutableStateOf(PdfToolbox.CompressLevel.BALANCED) }
        AlertDialog(
            onDismissRequest = { activeTool = ActiveTool.NONE },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Kompres Aman PDF", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Asli: ${file.name} (${PdfStorageManager.formatSize(file.length())})", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    PdfToolbox.CompressLevel.entries.forEach { lv ->
                        Surface(
                            color = if (level == lv) EmeraldMain.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(if (level == lv) 1.5.dp else 1.dp, if (level == lv) EmeraldMain else MaterialTheme.colorScheme.outline),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { level = lv }
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(lv.label, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                                Text(lv.desc, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val before = file.length()
                    activeTool = ActiveTool.NONE
                    runTask("Mengompres (${level.label})...") {
                        PdfToolbox.compressPdf(context, file, level, "${file.nameWithoutExtension}_${level.name.lowercase()}").fold(
                            onSuccess = { f ->
                                "Selesai! ${PdfStorageManager.formatSize(before)} -> ${PdfStorageManager.formatSize(f.length())}"
                            },
                            onFailure = { e -> "Gagal kompres: ${e.localizedMessage}" }
                        )
                    }
                }) { Text("Kompres") }
            },
            dismissButton = { TextButton(onClick = { activeTool = ActiveTool.NONE }) { Text("Batal") } }
        )
    }

    // Tool Dialog: Putar PDF
    if (activeTool == ActiveTool.ROTATE && selectedFile != null) {
        val file = selectedFile!!
        var deg by remember { mutableStateOf(90) }
        AlertDialog(
            onDismissRequest = { activeTool = ActiveTool.NONE },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Putar Halaman PDF", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(file.name, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(90, 180, 270).forEach { angle ->
                            FilterChip(
                                selected = deg == angle,
                                onClick = { deg = angle },
                                label = { Text("${angle}°", fontWeight = FontWeight.Bold) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    activeTool = ActiveTool.NONE
                    runTask("Memutar PDF ${deg}°...") {
                        PdfToolbox.rotatePdf(context, file, deg, "${file.nameWithoutExtension}_putar").fold(
                            onSuccess = { f -> "Berhasil diputar: ${f.name}" },
                            onFailure = { e -> "Gagal putar: ${e.localizedMessage}" }
                        )
                    }
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { activeTool = ActiveTool.NONE }) { Text("Batal") } }
        )
    }

    // Tool Dialog: Kunci PDF (Password)
    if (activeTool == ActiveTool.PROTECT && selectedFile != null) {
        val file = selectedFile!!
        var pwd by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { activeTool = ActiveTool.NONE },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Kunci PDF dengan Password", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(file.name, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = pwd,
                        onValueChange = { pwd = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("Password baru (min 3 karakter)") }
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    activeTool = ActiveTool.NONE
                    runTask("Mengunci PDF...") {
                        PdfToolbox.protectPdf(context, file, pwd, "${file.nameWithoutExtension}_terkunci").fold(
                            onSuccess = { f -> "PDF terkunci: ${f.name}" },
                            onFailure = { e -> "Gagal mengunci: ${e.localizedMessage}" }
                        )
                    }
                }) { Text("Kunci") }
            },
            dismissButton = { TextButton(onClick = { activeTool = ActiveTool.NONE }) { Text("Batal") } }
        )
    }

    // Tool Dialog: Tanda Tangan Digital (Touch Signature Pad!)
    if (activeTool == ActiveTool.SIGN && selectedFile != null) {
        val file = selectedFile!!
        var strokes by remember { mutableStateOf(listOf<List<Offset>>()) }
        var currentStroke by remember { mutableStateOf(listOf<Offset>()) }
        var canvasSize by remember { mutableStateOf(IntSize(600, 280)) }
        var lastPage by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { activeTool = ActiveTool.NONE },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Tanda Tangan Digital", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Goreskan tanda tangan di kotak putih:", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(150.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                            .onSizeChanged { canvasSize = it }
                            .pointerInput(Unit) {
                                detectDragGestures(
                                    onDragStart = { offset -> currentStroke = listOf(offset) },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        currentStroke = currentStroke + change.position
                                    },
                                    onDragEnd = {
                                        if (currentStroke.isNotEmpty()) {
                                            strokes = strokes + listOf(currentStroke)
                                            currentStroke = emptyList()
                                        }
                                    }
                                )
                            }
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val all = strokes + if (currentStroke.isNotEmpty()) listOf(currentStroke) else emptyList()
                            all.forEach { pts ->
                                if (pts.size > 1) {
                                    val path = Path().apply {
                                        moveTo(pts.first().x, pts.first().y)
                                        for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
                                    }
                                    drawPath(
                                        path = path,
                                        color = Color(0xFF1D4ED8),
                                        style = Stroke(width = 6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                                    )
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = lastPage,
                            onClick = { lastPage = !lastPage },
                            label = { Text(if (lastPage) "Halaman Terakhir" else "Halaman Pertama", fontSize = 11.sp) }
                        )
                        TextButton(onClick = { strokes = emptyList(); currentStroke = emptyList() }) {
                            Text("Ulangi")
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = strokes.isNotEmpty(),
                    onClick = {
                        val bmp = Bitmap.createBitmap(
                            canvasSize.width.coerceAtLeast(300),
                            canvasSize.height.coerceAtLeast(150),
                            Bitmap.Config.ARGB_8888
                        )
                        val c = AndroidCanvas(bmp)
                        val p = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                            color = android.graphics.Color.rgb(29, 78, 216)
                            strokeWidth = 7f
                            style = AndroidPaint.Style.STROKE
                            strokeCap = AndroidPaint.Cap.ROUND
                            strokeJoin = AndroidPaint.Join.ROUND
                        }
                        strokes.forEach { pts ->
                            if (pts.size > 1) {
                                val ap = AndroidPath()
                                ap.moveTo(pts.first().x, pts.first().y)
                                for (i in 1 until pts.size) ap.lineTo(pts[i].x, pts[i].y)
                                c.drawPath(ap, p)
                            }
                        }
                        activeTool = ActiveTool.NONE
                        runTask("Menempel tanda tangan...") {
                            PdfToolbox.stampSignatureOnPdf(context, file, bmp, lastPage, "${file.nameWithoutExtension}_ttd").fold(
                                onSuccess = { f -> "Tersimpan dengan TTD: ${f.name}" },
                                onFailure = { e -> "Gagal tempel TTD: ${e.localizedMessage}" }
                            )
                        }
                    }
                ) { Text("Tempel ke PDF") }
            },
            dismissButton = { TextButton(onClick = { activeTool = ActiveTool.NONE }) { Text("Batal") } }
        )
    }

    // Rename Dialog
    renamingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { renamingItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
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
                Button(onClick = {
                    if (PdfStorageManager.renamePdf(item.file, renameText)) {
                        refreshList()
                        renamingItem = null
                    } else {
                        showMsg("Nama tidak valid atau sudah dipakai.")
                    }
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { renamingItem = null }) { Text("Batal") } }
        )
    }

    // Delete Dialog
    deletingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { deletingItem = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Hapus Dokumen?", fontWeight = FontWeight.Bold) },
            text = { Text("File '${item.displayName}' akan dihapus permanen dari HP.") },
            confirmButton = {
                Button(
                    onClick = {
                        PdfStorageManager.deletePdf(item.file)
                        refreshList()
                        deletingItem = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StudioRed)
                ) { Text("Hapus", color = Color.White) }
            },
            dismissButton = { TextButton(onClick = { deletingItem = null }) { Text("Batal") } }
        )
    }
}

@Composable
private fun HomeStudioScreen(
    isDark: Boolean,
    pdfList: List<ScannedPdfItem>,
    onToggleTheme: () -> Unit,
    onScanCamera: () -> Unit,
    onOpenGallery: () -> Unit,
    onMerge: () -> Unit,
    onSplit: () -> Unit,
    onCompress: () -> Unit,
    onRotate: () -> Unit,
    onSign: () -> Unit,
    onPdfToJpg: () -> Unit,
    onProtect: () -> Unit,
    onSeeAllFiles: () -> Unit,
    onOpenPdf: (ScannedPdfItem) -> Unit,
    onSharePdf: (ScannedPdfItem) -> Unit,
    onRenamePdf: (ScannedPdfItem) -> Unit,
    onDeletePdf: (ScannedPdfItem) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
    ) {
        Spacer(modifier = Modifier.height(14.dp))

        // Header matching prototype 1000692568.jpg
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Brush.linearGradient(listOf(EmeraldMain, EmeraldDark))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DocumentScanner,
                        contentDescription = "Logo",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(modifier = Modifier.width(11.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "noDramaScanPDF",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Surface(
                            color = EmeraldMain.copy(alpha = 0.18f),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, EmeraldMain.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = "PRO",
                                color = EmeraldMain,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                    Text(
                        text = "Studio Edition v2.1.0 • by DatadanDrama",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .size(40.dp)
                    .clickable { onToggleTheme() }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = "Ganti Tema",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        // Hero Scan Card matching prototype 1000692568.jpg
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .background(
                    Brush.linearGradient(listOf(EmeraldDark, Color(0xFF0F766E), EmeraldDeep))
                )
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
                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = Color(0xFFA7F3D0), modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            "100% OFFLINE-FIRST",
                            color = Color(0xFFECFDF5),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Scan Dokumen\nPresisi & Anti-Mleyot",
                    color = Color.White,
                    fontSize = 21.sp,
                    lineHeight = 27.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Auto-crop tepat di tepi kertas, lurus otomatis, & hasil bersih seperti alat scan flatbed.",
                    color = Color(0xFFD1FAE5),
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                Spacer(modifier = Modifier.height(16.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onScanCamera,
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = EmeraldDeep),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1.65f).height(48.dp)
                    ) {
                        Icon(Icons.Rounded.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(7.dp))
                        Text("Scan Kamera", fontWeight = FontWeight.ExtraBold, fontSize = 13.sp)
                    }
                    OutlinedButton(
                        onClick = onOpenGallery,
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = Color.Black.copy(alpha = 0.25f),
                            contentColor = Color.White
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Galeri", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Studio Tools Grid (8 REAL WORKING TOOLS!)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "STUDIO TOOLS",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.9.sp
            )
            Text(
                text = "Semua Aktif",
                color = EmeraldMain,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.height(10.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StudioToolTile("Gabung", Icons.Rounded.CallMerge, StudioIndigo, Modifier.weight(1f), onMerge)
            StudioToolTile("Pisah", Icons.Rounded.CallSplit, StudioViolet, Modifier.weight(1f), onSplit)
            StudioToolTile("Kompres", Icons.Rounded.Compress, StudioAmber, Modifier.weight(1f), onCompress)
            StudioToolTile("Foto→PDF", Icons.Rounded.Collections, EmeraldMain, Modifier.weight(1f), onOpenGallery)
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StudioToolTile("Putar", Icons.Rounded.RotateRight, StudioSky, Modifier.weight(1f), onRotate)
            StudioToolTile("TTD PDF", Icons.Rounded.Draw, StudioPink, Modifier.weight(1f), onSign)
            StudioToolTile("PDF→JPG", Icons.Rounded.Image, StudioCyan, Modifier.weight(1f), onPdfToJpg)
            StudioToolTile("Kunci", Icons.Rounded.Lock, StudioRed, Modifier.weight(1f), onProtect)
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Recent PDFs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "PDF TERBARU DI HP",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.9.sp
            )
            Text(
                text = if (pdfList.size > 3) "Lihat semua (${pdfList.size})" else "${pdfList.size} file",
                color = EmeraldMain,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable { onSeeAllFiles() }
            )
        }
        Spacer(modifier = Modifier.height(10.dp))

        if (pdfList.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Rounded.Description, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(36.dp))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Belum ada dokumen", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Spacer(modifier = Modifier.height(3.dp))
                    Text("Scan pakai kamera atau pilih foto dari Galeri di atas.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                pdfList.take(5).forEach { item ->
                    PdfFileCard(
                        item = item,
                        onOpen = { onOpenPdf(item) },
                        onShare = { onSharePdf(item) },
                        onRename = { onRenamePdf(item) },
                        onDelete = { onDeletePdf(item) }
                    )
                }
            }
        }
    }
}

@Composable
private fun FilesLibraryScreen(
    pdfList: List<ScannedPdfItem>,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    onImportPdf: () -> Unit,
    onOpenPdf: (ScannedPdfItem) -> Unit,
    onSharePdf: (ScannedPdfItem) -> Unit,
    onRenamePdf: (ScannedPdfItem) -> Unit,
    onDeletePdf: (ScannedPdfItem) -> Unit
) {
    val filtered = remember(pdfList, searchQuery) {
        if (searchQuery.isBlank()) pdfList
        else pdfList.filter { it.displayName.contains(searchQuery, ignoreCase = true) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
    ) {
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("File Saya", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                Text("${pdfList.size} dokumen PDF tersimpan offline", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FilledTonalButton(onClick = onImportPdf, shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Rounded.FileOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Impor PDF", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(modifier = Modifier.height(14.dp))

        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            placeholder = { Text("Cari nama file PDF...") },
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(12.dp))

        if (filtered.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Tidak ada file PDF yang cocok.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(filtered, key = { it.file.absolutePath }) { item ->
                    PdfFileCard(
                        item = item,
                        onOpen = { onOpenPdf(item) },
                        onShare = { onSharePdf(item) },
                        onRename = { onRenamePdf(item) },
                        onDelete = { onDeletePdf(item) }
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioToolTile(
    label: String,
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier.clickable { onClick() }
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(tint.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(21.dp))
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = label,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun StudioBottomNav(
    currentTab: BottomTab,
    batchCount: Int,
    onSelectTab: (BottomTab) -> Unit,
    onScanClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(82.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clickable { onSelectTab(BottomTab.HOME) }
                        .padding(horizontal = 24.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Rounded.Home,
                        contentDescription = "Home",
                        tint = if (currentTab == BottomTab.HOME) EmeraldMain else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        "Home",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (currentTab == BottomTab.HOME) EmeraldMain else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.width(64.dp))

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clickable { onSelectTab(BottomTab.FILES) }
                        .padding(horizontal = 24.dp, vertical = 6.dp)
                ) {
                    BadgedBox(
                        badge = {
                            if (batchCount > 0) {
                                Badge(containerColor = EmeraldMain, contentColor = Color(0xFF052E16)) {
                                    Text(batchCount.toString(), fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
                                }
                            }
                        }
                    ) {
                        Icon(
                            Icons.Rounded.Layers,
                            contentDescription = "Files",
                            tint = if (currentTab == BottomTab.FILES) EmeraldMain else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Text(
                        "File Saya",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (currentTab == BottomTab.FILES) EmeraldMain else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Big Floating Center Scan Button
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .clickable { onScanClick() }
        ) {
            Surface(
                shape = CircleShape,
                color = EmeraldMain,
                shadowElevation = 10.dp,
                border = BorderStroke(4.dp, MaterialTheme.colorScheme.background),
                modifier = Modifier.size(62.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Rounded.DocumentScanner,
                        contentDescription = "Scan",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
        }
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
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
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
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(EmeraldMain.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.PictureAsPdf, contentDescription = null, tint = EmeraldMain, modifier = Modifier.size(22.dp))
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "${item.pageCount} hal • ${item.sizeLabel} • ${item.dateLabel}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp
                )
            }
            IconButton(onClick = onRename, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.Edit, contentDescription = "Rename", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = onShare, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.Share, contentDescription = "Share", tint = EmeraldMain, modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = StudioRed, modifier = Modifier.size(17.dp))
            }
        }
    }
}
