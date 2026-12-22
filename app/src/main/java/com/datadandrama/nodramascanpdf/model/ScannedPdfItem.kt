package com.datadandrama.nodramascanpdf.model

import java.io.File

data class ScannedPdfItem(
    val file: File,
    val displayName: String,
    val sizeLabel: String,
    val dateLabel: String,
    val pageCount: Int
)
