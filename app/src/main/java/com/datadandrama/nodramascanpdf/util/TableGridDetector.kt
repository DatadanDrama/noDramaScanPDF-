package com.datadandrama.nodramascanpdf.util

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Detektor garis tabel visual (Pixel-Projection Grid & Merge Detector) 100% offline.
 * Membaca garis horizontal & vertikal langsung dari halaman PDF ter-render untuk menemukan:
 * - Lokasi setiap tabel bergaris (Rapor, Leger, Daftar Nilai, Jadwal, dll.)
 * - Lebar kolom proporsional yang tepat
 * - Sel gabungan vertikal (<w:vMerge/>) dan horizontal (<w:gridSpan/>)
 */
object TableGridDetector {

    data class HSeg(val y: Float, val x1: Float, val x2: Float)
    data class VSeg(val x: Float, val y1: Float, val y2: Float)

    data class DetectedGridTable(
        val xs: List<Float>, // koordinat X ternormalisasi [0..1], ukuran = numCols + 1
        val ys: List<Float>, // koordinat Y ternormalisasi [0..1], ukuran = numRows + 1
        val hasTopBorder: Array<BooleanArray>,  // [row][col] -> false berarti gabung vertikal dgn row-1
        val hasRightBorder: Array<BooleanArray> // [row][col] -> false berarti gabung horizontal dgn col+1
    ) {
        val left: Float get() = xs.first()
        val right: Float get() = xs.last()
        val top: Float get() = ys.first()
        val bottom: Float get() = ys.last()
        val numRows: Int get() = (ys.size - 1).coerceAtLeast(0)
        val numCols: Int get() = (xs.size - 1).coerceAtLeast(0)
    }

    fun detectTables(sourceBitmap: Bitmap): List<DetectedGridTable> {
        val targetW = sourceBitmap.width.coerceAtMost(1200)
        val scale = targetW.toFloat() / sourceBitmap.width.coerceAtLeast(1).toFloat()
        val targetH = (sourceBitmap.height * scale).toInt().coerceAtLeast(100)

        val bmp = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(sourceBitmap, targetW, targetH, true)
        } else {
            sourceBitmap
        }

        try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)

            val dark = BooleanArray(w * h)
            for (i in pixels.indices) {
                val c = pixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (r * 77 + g * 150 + b * 29) shr 8
                dark[i] = lum < 180
            }

            // 1. Deteksi segmen garis horizontal
            val minHLen = (w * 0.22f).toInt().coerceAtLeast(80)
            val rawH = mutableListOf<HSeg>()
            for (y in 0 until h) {
                val rowOff = y * w
                var x = 0
                while (x < w) {
                    if (dark[rowOff + x]) {
                        val start = x
                        var gap = 0
                        var end = x
                        x++
                        while (x < w) {
                            if (dark[rowOff + x]) {
                                end = x
                                gap = 0
                            } else {
                                gap++
                                if (gap > 3) break
                            }
                            x++
                        }
                        if (end - start + 1 >= minHLen) {
                            rawH.add(HSeg(y.toFloat(), start.toFloat(), end.toFloat()))
                        }
                    } else {
                        x++
                    }
                }
            }
            val hSegs = mergeHorizontalSegments(rawH)

            // 2. Deteksi segmen garis vertikal
            val minVLen = (h * 0.014f).toInt().coerceAtLeast(18)
            val rawV = mutableListOf<VSeg>()
            for (x in 0 until w) {
                var y = 0
                while (y < h) {
                    if (dark[y * w + x]) {
                        val start = y
                        var gap = 0
                        var end = y
                        y++
                        while (y < h) {
                            if (dark[y * w + x]) {
                                end = y
                                gap = 0
                            } else {
                                gap++
                                if (gap > 3) break
                            }
                            y++
                        }
                        if (end - start + 1 >= minVLen) {
                            rawV.add(VSeg(x.toFloat(), start.toFloat(), end.toFloat()))
                        }
                    } else {
                        y++
                    }
                }
            }
            val vSegs = mergeVerticalSegments(rawV)

            if (hSegs.size < 2 || vSegs.size < 2) return emptyList()

            // 3. Kelompokkan segmen H & V yang saling berpotongan menjadi komponen tabel terpisah
            val totalNodes = hSegs.size + vSegs.size
            val visited = BooleanArray(totalNodes)
            val tables = mutableListOf<DetectedGridTable>()
            val tol = 7f

            fun intersects(hs: HSeg, vs: VSeg): Boolean {
                return vs.x >= hs.x1 - tol && vs.x <= hs.x2 + tol &&
                    hs.y >= vs.y1 - tol && hs.y <= vs.y2 + tol
            }

            for (startNode in 0 until totalNodes) {
                if (visited[startNode]) continue
                val queue = ArrayDeque<Int>()
                val compH = mutableListOf<HSeg>()
                val compV = mutableListOf<VSeg>()
                visited[startNode] = true
                queue.add(startNode)

                while (queue.isNotEmpty()) {
                    val curr = queue.removeFirst()
                    if (curr < hSegs.size) {
                        val hs = hSegs[curr]
                        compH.add(hs)
                        for (vi in vSegs.indices) {
                            val node = hSegs.size + vi
                            if (!visited[node] && intersects(hs, vSegs[vi])) {
                                visited[node] = true
                                queue.add(node)
                            }
                        }
                    } else {
                        val vs = vSegs[curr - hSegs.size]
                        compV.add(vs)
                        for (hi in hSegs.indices) {
                            if (!visited[hi] && intersects(hSegs[hi], vs)) {
                                visited[hi] = true
                                queue.add(hi)
                            }
                        }
                    }
                }

                if (compH.size >= 2 && compV.size >= 2) {
                    val xsPx = clusterCoords(compV.map { it.x }, 10f)
                    val ysPx = clusterCoords(compH.map { it.y }, 10f)
                    if (xsPx.size >= 2 && ysPx.size >= 2) {
                        val tableW = xsPx.last() - xsPx.first()
                        val tableH = ysPx.last() - ysPx.first()
                        if (tableW >= w * 0.30f && tableH >= h * 0.015f) {
                            val nRows = ysPx.size - 1
                            val nCols = xsPx.size - 1
                            val hasTop = Array(nRows) { BooleanArray(nCols) { true } }
                            val hasRight = Array(nRows) { BooleanArray(nCols) { true } }

                            // Cek garis pemisah horizontal internal -> deteksi vMerge
                            for (r in 1 until nRows) {
                                val yLine = ysPx[r]
                                for (c in 0 until nCols) {
                                    val xL = xsPx[c]
                                    val xR = xsPx[c + 1]
                                    val span = (xR - xL).coerceAtLeast(1f)
                                    val covered = compH.any { hs ->
                                        abs(hs.y - yLine) <= 9f &&
                                            (min(hs.x2, xR) - max(hs.x1, xL)) >= span * 0.55f
                                    }
                                    hasTop[r][c] = covered
                                }
                            }

                            // Cek garis pemisah vertikal internal -> deteksi gridSpan
                            for (r in 0 until nRows) {
                                val yT = ysPx[r]
                                val yB = ysPx[r + 1]
                                val span = (yB - yT).coerceAtLeast(1f)
                                for (c in 0 until nCols - 1) {
                                    val xLine = xsPx[c + 1]
                                    val covered = compV.any { vs ->
                                        abs(vs.x - xLine) <= 9f &&
                                            (min(vs.y2, yB) - max(vs.y1, yT)) >= span * 0.55f
                                    }
                                    hasRight[r][c] = covered
                                }
                            }

                            tables.add(
                                DetectedGridTable(
                                    xs = xsPx.map { it / w.toFloat() },
                                    ys = ysPx.map { it / h.toFloat() },
                                    hasTopBorder = hasTop,
                                    hasRightBorder = hasRight
                                )
                            )
                        }
                    }
                }
            }

            return tables.sortedBy { it.top }
        } finally {
            if (bmp !== sourceBitmap) bmp.recycle()
        }
    }

    private fun mergeHorizontalSegments(raw: List<HSeg>): List<HSeg> {
        if (raw.isEmpty()) return emptyList()
        val sorted = raw.sortedBy { it.y }
        val merged = mutableListOf<HSeg>()
        sorted.forEach { seg ->
            val idx = merged.indexOfLast { prev ->
                abs(prev.y - seg.y) <= 4f &&
                    min(prev.x2, seg.x2) - max(prev.x1, seg.x1) >= min(prev.x2 - prev.x1, seg.x2 - seg.x1) * 0.65f
            }
            if (idx >= 0) {
                val p = merged[idx]
                merged[idx] = HSeg((p.y + seg.y) / 2f, min(p.x1, seg.x1), max(p.x2, seg.x2))
            } else {
                merged.add(seg)
            }
        }
        return merged
    }

    private fun mergeVerticalSegments(raw: List<VSeg>): List<VSeg> {
        if (raw.isEmpty()) return emptyList()
        val sorted = raw.sortedBy { it.x }
        val merged = mutableListOf<VSeg>()
        sorted.forEach { seg ->
            val idx = merged.indexOfLast { prev ->
                abs(prev.x - seg.x) <= 4f &&
                    min(prev.y2, seg.y2) - max(prev.y1, seg.y1) >= min(prev.y2 - prev.y1, seg.y2 - seg.y1) * 0.65f
            }
            if (idx >= 0) {
                val p = merged[idx]
                merged[idx] = VSeg((p.x + seg.x) / 2f, min(p.y1, seg.y1), max(p.y2, seg.y2))
            } else {
                merged.add(seg)
            }
        }
        return merged
    }

    private fun clusterCoords(coords: List<Float>, tol: Float): List<Float> {
        if (coords.isEmpty()) return emptyList()
        val sorted = coords.sorted()
        val clusters = mutableListOf<MutableList<Float>>()
        sorted.forEach { v ->
            val last = clusters.lastOrNull()
            if (last == null || v - last.average().toFloat() > tol) {
                clusters.add(mutableListOf(v))
            } else {
                last.add(v)
            }
        }
        return clusters.map { it.average().toFloat() }
    }
}
