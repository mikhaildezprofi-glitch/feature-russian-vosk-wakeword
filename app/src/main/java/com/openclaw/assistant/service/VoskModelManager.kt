package com.openclaw.assistant.service

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Installs the compact Russian Vosk model without putting a ~45 MB archive
 * into the APK. Installation is staged and the previous valid model is kept
 * until the new model has passed structural validation.
 */
internal object VoskModelManager {
    const val RUSSIAN_LANGUAGE = "ru"
    const val ENGLISH_LANGUAGE = "en"

    private const val MODEL_URL =
        "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
    private const val ARCHIVE_ROOT = "vosk-model-small-ru-0.22"
    private const val MAX_ARCHIVE_BYTES = 90L * 1024L * 1024L
    private const val MAX_EXTRACTED_BYTES = 220L * 1024L * 1024L
    // SHA-256 of the published vosk-model-small-ru-0.22 archive.
    private const val EXPECTED_ARCHIVE_SHA256 =
        "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"

    @Synchronized
    @Throws(IOException::class)
    fun ensureRussianModel(filesDir: File): String {
        val target = File(filesDir, "vosk-model-ru")
        if (isValidModelDirectory(target)) return target.absolutePath

        val archive = File(filesDir, "vosk-model-ru.zip.part")
        val staging = File(filesDir, "vosk-model-ru.staging")
        val backup = File(filesDir, "vosk-model-ru.backup")

        archive.delete()
        staging.deleteRecursively()
        if (!staging.mkdirs() && !staging.isDirectory) {
            throw IOException("Cannot create model staging directory")
        }

        try {
            downloadArchive(archive)
            extractArchive(archive, staging)
            if (!isValidModelDirectory(staging)) {
                throw IOException("Downloaded Russian Vosk model is incomplete")
            }

            backup.deleteRecursively()
            val hadPreviousModel = target.exists()
            if (hadPreviousModel && !target.renameTo(backup)) {
                throw IOException("Cannot preserve the previous Russian model")
            }

            if (!staging.renameTo(target)) {
                if (hadPreviousModel) backup.renameTo(target)
                throw IOException("Cannot activate the downloaded Russian model")
            }

            backup.deleteRecursively()
            return target.absolutePath
        } catch (error: Exception) {
            staging.deleteRecursively()
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            if (error is IOException) throw error
            throw IOException("Russian Vosk model installation failed", error)
        } finally {
            archive.delete()
        }
    }

    internal fun isValidModelDirectory(directory: File): Boolean {
        if (!directory.isDirectory) return false
        val requiredFiles = listOf(
            "am/final.mdl",
            "conf/mfcc.conf",
            "conf/model.conf",
            "graph/Gr.fst",
            "graph/HCLr.fst",
            "graph/phones/word_boundary.int"
        )
        return requiredFiles.all { relative ->
            File(directory, relative).let { it.isFile && it.length() > 0L }
        }
    }

    /**
     * Returns the path inside the model archive, or null for an unsafe or
     * unrelated ZIP entry. The archive's single top-level directory is removed.
     */
    internal fun safeArchiveEntryPath(entryName: String): String? {
        val normalized = entryName.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.contains(':')) return null
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it == "." || it == ".." }) return null
        if (segments.first() != ARCHIVE_ROOT) return null
        return segments.drop(1).joinToString("/")
    }

    @Throws(IOException::class)
    private fun downloadArchive(destination: File) {
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }

        try {
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("Model download returned HTTP $status")
            val declaredLength = connection.contentLengthLong
            if (declaredLength > MAX_ARCHIVE_BYTES) {
                throw IOException("Russian model archive exceeds the download size limit")
            }

            val digest = java.security.MessageDigest.getInstance("SHA-256")
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_ARCHIVE_BYTES) {
                            throw IOException("Russian model archive exceeds the download size limit")
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            if (destination.length() == 0L) throw IOException("Downloaded model archive is empty")
            val actualHash = digest.digest().joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
            if (actualHash != EXPECTED_ARCHIVE_SHA256) {
                throw IOException("Russian Vosk model archive SHA-256 verification failed")
            }
        } finally {
            connection.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun extractArchive(archive: File, destination: File) {
        var extractedBytes = 0L
        ZipInputStream(BufferedInputStream(archive.inputStream())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val relativePath = safeArchiveEntryPath(entry.name)
                    ?: throw IOException("Unexpected or unsafe entry in Russian model archive")
                if (relativePath.isNotEmpty()) {
                    val outputFile = File(destination, relativePath)
                    val canonicalRoot = destination.canonicalFile
                    val canonicalOutput = outputFile.canonicalFile
                    if (!canonicalOutput.toPath().startsWith(canonicalRoot.toPath())) {
                        throw IOException("Model archive entry escapes the staging directory")
                    }

                    if (entry.isDirectory) {
                        if (!outputFile.exists() && !outputFile.mkdirs()) {
                            throw IOException("Cannot create model directory")
                        }
                    } else {
                        outputFile.parentFile?.let {
                            if (!it.exists() && !it.mkdirs()) throw IOException("Cannot create model folder")
                        }
                        BufferedOutputStream(FileOutputStream(outputFile)).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                extractedBytes += count
                                if (extractedBytes > MAX_EXTRACTED_BYTES) {
                                    throw IOException("Extracted Russian model exceeds the size limit")
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }
}
