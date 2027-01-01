package com.s03017664.comicvault.output

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.documentfile.provider.DocumentFile
import com.s03017664.comicvault.data.PdfQualityMode
import com.s03017664.comicvault.data.PdfToolboxItem
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

data class MergedPdfStats(
    val pdfFile: File,
    val pageCount: Int,
    val bookmarkCount: Int
)

data class ChapterMergeGroup(
    val title: String,
    val imageFiles: List<File>,
    val pdfUriOrPath: String = ""
)

class PdfMerger {

    private val coverCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    suspend fun mergeImagesToPdf(
        imageFiles: List<File>,
        outputPdfFile: File,
        deleteTempImages: Boolean,
        qualityMode: PdfQualityMode = PdfQualityMode.LOSSLESS,
        optimizedWidth: Int = 1600
    ): MergedPdfStats = withContext(Dispatchers.IO) {
        val doc = PDDocument()
        var pageCount = 0
        try {
            for (file in imageFiles) {
                if (!file.exists()) continue
                if (appendImagePage(doc, file, qualityMode, optimizedWidth)) {
                    pageCount++
                }
            }
            outputPdfFile.parentFile?.mkdirs()
            doc.save(outputPdfFile)
        } finally {
            doc.close()
        }

        if (deleteTempImages) {
            imageFiles.forEach { runCatching { it.delete() } }
        }
        MergedPdfStats(outputPdfFile, pageCount, 0)
    }

    suspend fun mergeChapterGroupsToSinglePdf(
        context: Context,
        chapters: List<ChapterMergeGroup>,
        outputPdfFile: File,
        qualityMode: PdfQualityMode = PdfQualityMode.LOSSLESS,
        optimizedWidth: Int = 1600,
        deleteTempFiles: Boolean = false
    ): MergedPdfStats = withContext(Dispatchers.IO) {
        if (chapters.isEmpty()) error("沒有可合併的任務章節")

        val destDoc = PDDocument()
        val outline = PDDocumentOutline()
        destDoc.documentCatalog.documentOutline = outline

        val openedSources = mutableListOf<PDDocument>()
        var totalPages = 0
        var bookmarkCount = 0

        try {
            for (chap in chapters) {
                val startPageIdx = totalPages
                if (chap.imageFiles.isNotEmpty()) {
                    for (file in chap.imageFiles) {
                        if (file.exists() && appendImagePage(destDoc, file, qualityMode, optimizedWidth)) {
                            totalPages++
                        }
                    }
                } else if (chap.pdfUriOrPath.isNotBlank()) {
                    val srcDoc = openPdDocument(context, chap.pdfUriOrPath)
                    if (srcDoc != null) {
                        openedSources.add(srcDoc)
                        for (i in 0 until srcDoc.numberOfPages) {
                            destDoc.importPage(srcDoc.getPage(i))
                            totalPages++
                        }
                    }
                }

                if (totalPages > startPageIdx) {
                    val dest = PDPageFitDestination().apply {
                        page = destDoc.getPage(startPageIdx)
                    }
                    val bookmark = PDOutlineItem().apply {
                        title = chap.title.removeSuffix(".pdf")
                        destination = dest
                    }
                    outline.addLast(bookmark)
                    bookmarkCount++
                }
            }

            if (totalPages == 0) error("選取的任務中沒有可合併的頁面，請先完成下載")
            outline.openNode()
            outputPdfFile.parentFile?.mkdirs()
            destDoc.save(outputPdfFile)
        } finally {
            destDoc.close()
            openedSources.forEach { runCatching { it.close() } }
        }

        if (deleteTempFiles) {
            chapters.forEach { chap ->
                chap.imageFiles.forEach { runCatching { it.delete() } }
                if (chap.pdfUriOrPath.isNotBlank()) {
                    runCatching {
                        if (chap.pdfUriOrPath.startsWith("content://")) {
                            DocumentFile.fromSingleUri(context, Uri.parse(chap.pdfUriOrPath))?.delete()
                        } else {
                            val f = File(chap.pdfUriOrPath)
                            if (f.canonicalPath != outputPdfFile.canonicalPath) f.delete()
                        }
                    }
                }
            }
        }

        MergedPdfStats(outputPdfFile, totalPages, bookmarkCount)
    }

    suspend fun mergePdfsWithBookmarks(
        context: Context,
        items: List<PdfToolboxItem>,
        outputPdfFile: File,
        deleteOriginals: Boolean
    ): MergedPdfStats = withContext(Dispatchers.IO) {
        if (items.size < 2) error("請至少選取兩個 PDF 檔案進行合併")

        val destDoc = PDDocument()
        val outline = PDDocumentOutline()
        destDoc.documentCatalog.documentOutline = outline

        val openedSources = mutableListOf<PDDocument>()
        var totalPages = 0
        var bookmarkCount = 0

        try {
            for (item in items) {
                val srcDoc = openPdDocument(context, item.uriOrPath) ?: continue
                openedSources.add(srcDoc)
                val firstPageIndex = totalPages
                for (i in 0 until srcDoc.numberOfPages) {
                    destDoc.importPage(srcDoc.getPage(i))
                    totalPages++
                }
                if (totalPages > firstPageIndex) {
                    val dest = PDPageFitDestination()
                    dest.page = destDoc.getPage(firstPageIndex)
                    val bookmark = PDOutlineItem().apply {
                        title = item.name.removeSuffix(".pdf")
                        destination = dest
                    }
                    outline.addLast(bookmark)
                    bookmarkCount++
                }
            }

            outline.openNode()
            outputPdfFile.parentFile?.mkdirs()
            destDoc.save(outputPdfFile)
        } finally {
            destDoc.close()
            openedSources.forEach { runCatching { it.close() } }
        }

        if (deleteOriginals) {
            items.forEach { item ->
                runCatching {
                    if (item.uriOrPath.startsWith("content://")) {
                        DocumentFile.fromSingleUri(context, Uri.parse(item.uriOrPath))?.delete()
                    } else {
                        File(item.uriOrPath).delete()
                    }
                }
            }
        }

        MergedPdfStats(outputPdfFile, totalPages, bookmarkCount)
    }

    suspend fun inspectPdfInfo(context: Context, uriOrPath: String): Pair<Int, Long> =
        withContext(Dispatchers.IO) {
            runCatching {
                val pfd = openParcelFileDescriptor(context, uriOrPath) ?: return@withContext 0 to 0L
                pfd.use { fd ->
                    val size = fd.statSize.coerceAtLeast(0L)
                    PdfRenderer(fd).use { renderer ->
                        renderer.pageCount to size
                    }
                }
            }.getOrDefault(0 to 0L)
        }

    suspend fun renderPdfCoverBitmap(
        context: Context,
        uriOrPath: String,
        targetWidth: Int = 240
    ): Bitmap? = withContext(Dispatchers.IO) {
        val cacheKey = "$uriOrPath|$targetWidth"
        coverCache.get(cacheKey)?.let { cached ->
            if (!cached.isRecycled) return@withContext cached
        }

        runCatching {
            val pfd = openParcelFileDescriptor(context, uriOrPath) ?: return@withContext null
            pfd.use { fd ->
                PdfRenderer(fd).use { renderer ->
                    if (renderer.pageCount <= 0) return@withContext null
                    renderer.openPage(0).use { page ->
                        val w = targetWidth.coerceIn(120, 1080)
                        val h = ((page.height.toFloat() / page.width.coerceAtLeast(1)) * w)
                            .toInt().coerceIn(120, 1600)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        coverCache.put(cacheKey, bmp)
                        bmp
                    }
                }
            }
        }.getOrNull()
    }

    private fun appendImagePage(
        doc: PDDocument,
        file: File,
        qualityMode: PdfQualityMode,
        optimizedWidth: Int
    ): Boolean {
        val isJpeg = file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true)
        val pdImage = if (qualityMode == PdfQualityMode.LOSSLESS && isJpeg) {
            file.inputStream().use { JPEGFactory.createFromStream(doc, it) }
        } else {
            val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return false
            try {
                val processed = if (qualityMode == PdfQualityMode.OPTIMIZED && bmp.width > optimizedWidth) {
                    val ratio = optimizedWidth.toFloat() / bmp.width.toFloat()
                    val newH = (bmp.height * ratio).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(bmp, optimizedWidth, newH, true)
                } else {
                    bmp
                }
                try {
                    if (qualityMode == PdfQualityMode.OPTIMIZED) {
                        val baos = ByteArrayOutputStream()
                        processed.compress(Bitmap.CompressFormat.JPEG, 85, baos)
                        JPEGFactory.createFromStream(doc, ByteArrayInputStream(baos.toByteArray()))
                    } else {
                        LosslessFactory.createFromImage(doc, processed)
                    }
                } finally {
                    if (processed !== bmp) processed.recycle()
                }
            } finally {
                bmp.recycle()
            }
        }

        val rect = PDRectangle(pdImage.width.toFloat(), pdImage.height.toFloat())
        val page = PDPage(rect)
        doc.addPage(page)
        PDPageContentStream(doc, page).use { cs ->
            cs.drawImage(pdImage, 0f, 0f, rect.width, rect.height)
        }
        return true
    }

    private fun openPdDocument(context: Context, uriOrPath: String): PDDocument? {
        return runCatching {
            if (uriOrPath.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(uriOrPath))?.use { input ->
                    PDDocument.load(input)
                }
            } else {
                val f = File(uriOrPath)
                if (f.exists()) PDDocument.load(f) else null
            }
        }.getOrNull()
    }

    private fun openParcelFileDescriptor(context: Context, uriOrPath: String): ParcelFileDescriptor? {
        return if (uriOrPath.startsWith("content://")) {
            context.contentResolver.openFileDescriptor(Uri.parse(uriOrPath), "r")
        } else {
            val f = File(uriOrPath)
            if (f.exists()) ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY) else null
        }
    }
}
