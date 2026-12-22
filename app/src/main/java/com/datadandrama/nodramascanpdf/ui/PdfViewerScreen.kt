package com.datadandrama.nodramascanpdf.ui

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.datadandrama.nodramascanpdf.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun PdfViewerScreen(
    file: File,
    reloadToken: Int,
    onBack: () -> Unit,
    onPrintWifi: () -> Unit,
    onConvertToWord: () -> Unit,
    onRotateCurrentPage: (Int) -> Unit,
    onRotateAllPages: () -> Unit,
    onDeletePage: (Int) -> Unit,
    onSignCurrentPage: (Int) -> Unit,
    onCompress: () -> Unit,
    onSplit: () -> Unit,
    onProtect: () -> Unit,
    onExportJpg: () -> Unit,
    onShare: () -> Unit
) {
    var pageBitmaps by remember(file.absolutePath, reloadToken) { mutableStateOf<List<Bitmap>>(emptyList()) }
    var isLoading by remember(file.absolutePath, reloadToken) { mutableStateOf(true) }
    var loadError by remember(file.absolutePath, reloadToken) { mutableStateOf<String?>(null) }
    var zoomLevel by remember { mutableStateOf(1f) }
    var pendingPreviewRot by remember { mutableStateOf(0f) }

    val listState = rememberLazyListState()
    val visiblePageIdx by remember {
        derivedStateOf { listState.firstVisibleItemIndex.coerceAtLeast(0) }
    }

    LaunchedEffect(file.absolutePath, reloadToken) {
        isLoading = true
        loadError = null
        pendingPreviewRot = 0f
        val loaded = withContext(Dispatchers.IO) {
            try {
                val list = mutableListOf<Bitmap>()
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        for (i in 0 until renderer.pageCount) {
                            renderer.openPage(i).use { page ->
                                val scale = if (renderer.pageCount > 20) 1.3f else 1.8f
                                val w = (page.width * scale).toInt().coerceIn(500, 1500)
                                val h = (page.height * scale).toInt().coerceIn(500, 2100)
                                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(AndroidColor.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                list.add(bmp)
                            }
                        }
                    }
                }
                Result.success(list)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        loaded.fold(
            onSuccess = { pageBitmaps = it },
            onFailure = { loadError = it.localizedMessage ?: "Gagal membuka PDF." }
        )
        isLoading = false
    }

    DisposableEffect(pageBitmaps) {
        onDispose {
            // Compose handles GC; keep safe during transitions
        }
    }

    Scaffold(
        containerColor = Color(0xFF0A0F18),
        topBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Rounded.ArrowBack, contentDescription = "Kembali")
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = file.name,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (pageBitmaps.isNotEmpty())
                                "Hal ${visiblePageIdx + 1} / ${pageBitmaps.size} • Scroll vertikal"
                            else "Memuat halaman...",
                            fontSize = 11.sp,
                            color = EmeraldMain,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    // Zoom quick toggle
                    TextButton(
                        onClick = {
                            zoomLevel = when (zoomLevel) {
                                1f -> 1.35f
                                1.35f -> 1.75f
                                else -> 1f
                            }
                        }
                    ) {
                        Text("${(zoomLevel * 100).toInt()}%", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    IconButton(onClick = onPrintWifi) {
                        Icon(Icons.Rounded.Print, contentDescription = "Print WiFi", tint = EmeraldMain)
                    }
                }
            }
        },
        bottomBar = {
            // All editing tools visible right inside the PDF viewer!
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ViewerToolBtn("Putar Hal", Icons.Rounded.RotateRight, StudioSky) {
                        pendingPreviewRot = (pendingPreviewRot + 90f) % 360f
                        onRotateCurrentPage(visiblePageIdx)
                    }
                    ViewerToolBtn("Putar Semua", Icons.Rounded.ScreenRotation, StudioSky) {
                        onRotateAllPages()
                    }
                    ViewerToolBtn("Print WiFi", Icons.Rounded.Print, EmeraldMain, onPrintWifi)
                    ViewerToolBtn("Ke Word", Icons.Rounded.Article, StudioBlueWord, onConvertToWord)
                    ViewerToolBtn("TTD", Icons.Rounded.Draw, StudioPink) {
                        onSignCurrentPage(visiblePageIdx)
                    }
                    ViewerToolBtn("Kompres", Icons.Rounded.Compress, StudioAmber, onCompress)
                    ViewerToolBtn("Pisah", Icons.Rounded.CallSplit, StudioViolet, onSplit)
                    ViewerToolBtn("Hapus Hal", Icons.Rounded.DeleteSweep, StudioRed) {
                        onDeletePage(visiblePageIdx)
                    }
                    ViewerToolBtn("Kunci", Icons.Rounded.Lock, StudioRed, onProtect)
                    ViewerToolBtn("Ke JPG", Icons.Rounded.Image, StudioCyan, onExportJpg)
                    ViewerToolBtn("Bagikan", Icons.Rounded.Share, EmeraldMain, onShare)
                }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.Center
        ) {
            when {
                isLoading -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = EmeraldMain)
                        Spacer(modifier = Modifier.height(10.dp))
                        Text("Merender halaman PDF...", color = Color(0xFF94A3B8), fontSize = 12.sp)
                    }
                }
                loadError != null -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = StudioRed, modifier = Modifier.size(44.dp))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Tidak bisa membuka PDF", fontWeight = FontWeight.Bold, color = Color.White)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(loadError ?: "", fontSize = 12.sp, color = Color(0xFF94A3B8))
                    }
                }
                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .horizontalScroll(rememberScrollState(), enabled = zoomLevel > 1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        itemsIndexed(pageBitmaps) { idx, bmp ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Surface(
                                    color = Color.Black.copy(alpha = 0.65f),
                                    shape = RoundedCornerShape(50.dp),
                                    modifier = Modifier.padding(bottom = 6.dp)
                                ) {
                                    Text(
                                        text = "Halaman ${idx + 1} dari ${pageBitmaps.size}",
                                        fontSize = 10.sp,
                                        color = Color(0xFFE2E8F0),
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                    )
                                }
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "Halaman ${idx + 1}",
                                    contentScale = ContentScale.FillWidth,
                                    modifier = Modifier
                                        .width((340 * zoomLevel).dp)
                                        .shadow(12.dp, RoundedCornerShape(6.dp))
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color.White)
                                        .graphicsLayer {
                                            if (idx == visiblePageIdx) rotationZ = pendingPreviewRot
                                        }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewerToolBtn(
    label: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.clickable { onClick() }
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(19.dp))
            Spacer(modifier = Modifier.height(2.dp))
            Text(label, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}
