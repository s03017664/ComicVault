package com.s03017664.comicvault.output

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class SafStorageManager(private val context: Context) {

    fun sanitizeName(raw: String, fallback: String = "ComicVault_Task"): String {
        val cleaned = raw.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim('.', ' ')
        return cleaned.take(72).ifBlank { fallback }
    }

    suspend fun saveImagesToDestination(
        files: List<File>,
        title: String,
        safTreeUri: String,
        createSubfolder: Boolean
    ): String = withContext(Dispatchers.IO) {
        val folderName = sanitizeName(title)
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
                return@withContext "SAF/${targetDir.name ?: folderName} (${files.size} 張)"
            }
        }

        // Fallback to app external Downloads/ComicVault folder if SAF not yet chosen
        val baseDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            "ComicVault"
        ).apply { mkdirs() }
        val targetDir = if (createSubfolder) File(baseDir, folderName).apply { mkdirs() } else baseDir
        files.forEach { file ->
            file.copyTo(File(targetDir, file.name), overwrite = true)
        }
        targetDir.absolutePath
    }

    suspend fun savePdfToDestination(
        pdfFile: File,
        title: String,
        safTreeUri: String
    ): String = withContext(Dispatchers.IO) {
        val pdfName = "${sanitizeName(title)}.pdf"
        if (safTreeUri.isNotBlank()) {
            val tree = DocumentFile.fromTreeUri(context, Uri.parse(safTreeUri))
            if (tree != null && tree.canWrite()) {
                tree.findFile(pdfName)?.delete()
                val doc = tree.createFile("application/pdf", pdfName)
                if (doc != null) {
                    context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                        pdfFile.inputStream().use { it.copyTo(out) }
                    }
                    return@withContext "SAF/$pdfName"
                }
            }
        }
        val baseDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            "ComicVault"
        ).apply { mkdirs() }
        val out = File(baseDir, pdfName)
        pdfFile.copyTo(out, overwrite = true)
        out.absolutePath
    }

    private fun mimeForFile(name: String): String = when {
        name.endsWith(".png", true) -> "image/png"
        name.endsWith(".webp", true) -> "image/webp"
        name.endsWith(".gif", true) -> "image/gif"
        else -> "image/jpeg"
    }
}
