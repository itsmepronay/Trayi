package com.onlinesimpletools.trayi.attachments

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class StagedCopyResult(
    val file: File,
    val bytesCopied: Long,
    val sha256Prefix: String,
)

data class PromotedAttachmentPaths(
    val managedFilePath: String?,
    val previewFilePath: String?,
    val derivedImagePaths: List<String>,
)

/**
 * Manages Trayi's app-private attachment workspace (`noBackupFilesDir/trayi_attachments/`).
 *
 * Privacy & reliability design:
 * - Never requests broad Android storage permissions; copies SAF streams into app-private storage.
 * - Uses `noBackupFilesDir` so attachment payloads are excluded from cloud Auto Backup.
 * - Streams with a strict byte cap so oversized files fail fast without loading into RAM.
 * - Promotes staged files to per-conversation directories on Send, and cleans up directories
 *   when conversations are deleted or staging is cleared.
 */
class AttachmentStorageManager(
    private val rootDir: File,
) {
    private val stagingDir: File get() = File(rootDir, "staging")
    private val conversationsDir: File get() = File(rootDir, "conversations")

    fun ensureDirectories() {
        stagingDir.mkdirs()
        conversationsDir.mkdirs()
    }

    /**
     * Copies [inputStream] into an isolated staging file while enforcing [maxBytes] and
     * computing a SHA-256 content prefix for duplicate detection.
     */
    fun stageStream(
        attachmentId: String,
        sanitizedFileName: String,
        inputStream: InputStream,
        maxBytes: Long,
        onCancelledCheck: () -> Unit = {},
    ): StagedCopyResult {
        ensureDirectories()
        val ext = AttachmentValidatorAndMimeDetector.extractExtension(sanitizedFileName)
            .filter { it.isLetterOrDigit() }
            .take(12)
        val safeId = sanitizeSegment(attachmentId)
        val destFile = File(
            stagingDir,
            if (ext.isNotEmpty()) "${safeId}_orig.$ext" else "${safeId}_orig.bin",
        )

        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L
        val buffer = ByteArray(16 * 1024)
        try {
            FileOutputStream(destFile).use { output ->
                while (true) {
                    onCancelledCheck()
                    val read = inputStream.read(buffer)
                    if (read == -1) break
                    if (read == 0) continue
                    totalBytes += read
                    if (totalBytes > maxBytes) {
                        throw AttachmentOversizedException(
                            "File exceeds Trayi's ${formatByteSize(maxBytes)} per-file limit.",
                        )
                    }
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        } catch (t: Throwable) {
            destFile.delete()
            throw t
        }

        val hashPrefix = digest.digest()
            .take(8)
            .joinToString("") { b -> String.format(Locale.US, "%02x", b.toInt() and 0xFF) }

        return StagedCopyResult(
            file = destFile,
            bytesCopied = totalBytes,
            sha256Prefix = hashPrefix,
        )
    }

    /**
     * Allocates a managed derived artifact file (normalized image, thumbnail preview, PDF raster,
     * or video keyframe) in the staging directory.
     */
    fun allocateStagingDerivedFile(attachmentId: String, suffix: String, extension: String): File {
        ensureDirectories()
        val safeId = sanitizeSegment(attachmentId)
        val safeSuffix = sanitizeSegment(suffix)
        val safeExt = extension.filter { it.isLetterOrDigit() }.lowercase(Locale.US).ifBlank { "bin" }
        return File(stagingDir, "${safeId}_${safeSuffix}.$safeExt")
    }

    /**
     * Moves staged attachment files into the durable conversation directory when a message is sent.
     */
    fun promoteToConversation(
        conversationId: String,
        managedFilePath: String?,
        previewFilePath: String?,
        derivedImagePaths: List<String>,
    ): PromotedAttachmentPaths {
        ensureDirectories()
        val convDir = File(conversationsDir, sanitizeSegment(conversationId))
        convDir.mkdirs()

        val newManaged = managedFilePath?.let { moveIntoDirectory(File(it), convDir) }
        val newPreview = previewFilePath?.let { moveIntoDirectory(File(it), convDir) }
        val newDerived = derivedImagePaths.mapNotNull { path ->
            moveIntoDirectory(File(path), convDir)
        }

        return PromotedAttachmentPaths(
            managedFilePath = newManaged,
            previewFilePath = newPreview,
            derivedImagePaths = newDerived,
        )
    }

    fun deleteManagedPaths(paths: Collection<String?>) {
        paths.filterNotNull().distinct().forEach { path ->
            val file = File(path)
            if (isWithinManagedRoot(file) && file.exists()) {
                file.delete()
            }
        }
    }

    fun deleteConversationFiles(conversationId: String) {
        val convDir = File(conversationsDir, sanitizeSegment(conversationId))
        if (isWithinManagedRoot(convDir) && convDir.exists()) {
            convDir.deleteRecursively()
        }
    }

    fun deleteAllConversationFiles() {
        if (isWithinManagedRoot(conversationsDir) && conversationsDir.exists()) {
            conversationsDir.deleteRecursively()
        }
        conversationsDir.mkdirs()
    }

    fun clearAllStagingFiles() {
        if (isWithinManagedRoot(stagingDir) && stagingDir.exists()) {
            stagingDir.listFiles()?.forEach { child ->
                if (isWithinManagedRoot(child)) {
                    child.deleteRecursively()
                }
            }
        }
    }

    fun sweepStaleStagingFiles(maxAgeMs: Long = 24L * 60 * 60 * 1000) {
        if (!stagingDir.exists()) return
        val cutoff = System.currentTimeMillis() - maxAgeMs
        stagingDir.listFiles()?.forEach { child ->
            if (isWithinManagedRoot(child) && child.lastModified() < cutoff) {
                child.deleteRecursively()
            }
        }
    }

    fun isFileAvailable(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val file = File(path)
        return isWithinManagedRoot(file) && file.exists() && file.isFile && file.length() > 0L
    }

    private fun moveIntoDirectory(source: File, targetDir: File): String? {
        if (!source.exists() || !isWithinManagedRoot(source)) return null
        val target = File(targetDir, source.name)
        if (source.canonicalPath == target.canonicalPath) {
            return target.absolutePath
        }
        if (target.exists()) {
            target.delete()
        }
        if (source.renameTo(target)) {
            return target.absolutePath
        }
        return try {
            source.copyTo(target, overwrite = true)
            source.delete()
            target.absolutePath
        } catch (_: IOException) {
            source.absolutePath
        }
    }

    private fun isWithinManagedRoot(file: File): Boolean {
        return try {
            val rootCanonical = rootDir.canonicalPath
            val fileCanonical = file.canonicalPath
            fileCanonical == rootCanonical || fileCanonical.startsWith(rootCanonical + File.separator)
        } catch (_: IOException) {
            false
        }
    }

    private fun sanitizeSegment(raw: String): String {
        val cleaned = raw.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(64)
        return cleaned.ifBlank { "item" }
    }
}

class AttachmentOversizedException(message: String) : IOException(message)
