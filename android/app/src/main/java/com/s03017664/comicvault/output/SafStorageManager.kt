package com.s03017664.comicvault.output

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class SavedOutput(
    val displaySummary: String,
    val openableUriOrPath: String,
    val fileSizeBytes: Long
)

class SafStorageManager(private val context: Context) {

    fun sanitizeName(raw: String, fallback: String = "ComicVault_Task"): String {
        val cleaned = raw.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim('.', ' ')
        return cleaned.take(80).ifBlank { fallback }
    }

    suspend fun saveImagesToDestination(
        files: List<File>,
        title: String,
        safTreeUri: String,
        createSubfolder: Boolean
    ): SavedOutput = withContext(Dispatchers.IO) {
        val folderName = sanitizeName(title)
        val totalBytes = files.sumOf { it.length() }

        if (safTreeUri.isNotBlank()) {
            val tree = DocumentFile.fromTreeUri(context, Uri.parse(safTreeUri))
            if (tree != null && tree.canWrite()) {
                val targetDir = if (createSubfolder) {
                    tree.findFile(folderName) ?: tree.createDirectory(folderName) ?: tree
                } else {
                    tree
                }
                files.forEach { file ->
                    val mime = mimeForFile(file.name)
                    targetDir.findFile(file.name)?.delete()
                    val doc = targetDir.createFile(mime, file.name) ?: return@forEach
                    context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                        file.inputStream().use { it.copyTo(out) }
                    }
                }
                return@withContext SavedOutput(
                    displaySummary = "SAF/${targetDir.name ?: folderName} (${files.size} 張)",
                    openableUriOrPath = targetDir.uri.toString(),
                    fileSizeBytes = totalBytes
                )
            }
        }

        val baseDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            "ComicVault"
        ).apply { mkdirs() }
        val targetDir = if (createSubfolder) File(baseDir, folderName).apply { mkdirs() } else baseDir
        files.forEach { file ->
            file.copyTo(File(targetDir, file.name), overwrite = true)
        }
        SavedOutput(
            displaySummary = targetDir.absolutePath,
            openableUriOrPath = targetDir.absolutePath,
            fileSizeBytes = totalBytes
        )
    }

    suspend fun savePdfToDestination(
        pdfFile: File,
        title: String,
        safTreeUri: String
    ): SavedOutput = withContext(Dispatchers.IO) {
        val cleanBase = sanitizeName(title).removeSuffix(".pdf")
        val pdfName = "$cleanBase.pdf"
        val size = pdfFile.length()

        if (safTreeUri.isNotBlank()) {
            val tree = DocumentFile.fromTreeUri(context, Uri.parse(safTreeUri))
            if (tree != null && tree.canWrite()) {
                tree.findFile(pdfName)?.delete()
                val doc = tree.createFile("application/pdf", pdfName)
                if (doc != null) {
                    context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                        pdfFile.inputStream().use { it.copyTo(out) }
                    }
                    return@withContext SavedOutput(
                        displaySummary = "SAF/$pdfName",
                        openableUriOrPath = doc.uri.toString(),
                        fileSizeBytes = size
                    )
                }
            }
        }

        val baseDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            "ComicVault"
        ).apply { mkdirs() }
        val out = File(baseDir, pdfName)
        pdfFile.copyTo(out, overwrite = true)
        SavedOutput(
            displaySummary = out.absolutePath,
            openableUriOrPath = out.absolutePath,
            fileSizeBytes = out.length()
        )
    }

    private fun mimeForFile(name: String): String = when {
        name.endsWith(".png", true) -> "image/png"
        name.endsWith(".webp", true) -> "image/webp"
        name.endsWith(".gif", true) -> "image/gif"
        else -> "image/jpeg"
    }
}
