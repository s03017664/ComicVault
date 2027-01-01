package com.s03017664.comicvault.output

import android.graphics.BitmapFactory
import android.graphics.pdf.PdfDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class PdfMerger {

    suspend fun mergeImagesToPdf(
        imageFiles: List<File>,
        outputPdfFile: File,
        deleteTempImages: Boolean
    ): File = withContext(Dispatchers.IO) {
        val pdf = PdfDocument()
        try {
            var pageNumber = 1
            for (file in imageFiles) {
                if (!file.exists()) continue
                val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: continue
                try {
                    val pageInfo = PdfDocument.PageInfo.Builder(
                        bitmap.width.coerceAtLeast(1),
                        bitmap.height.coerceAtLeast(1),
                        pageNumber++
                    ).create()
                    val page = pdf.startPage(pageInfo)
                    page.canvas.drawBitmap(bitmap, 0f, 0f, null)
                    pdf.finishPage(page)
                } finally {
                    bitmap.recycle()
                }
            }
            outputPdfFile.parentFile?.mkdirs()
            outputPdfFile.outputStream().use { out ->
                pdf.writeTo(out)
            }
        } finally {
            pdf.close()
        }

        if (deleteTempImages) {
            imageFiles.forEach { runCatching { it.delete() } }
        }
        outputPdfFile
    }
}
