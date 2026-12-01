package com.openclaw.assistant.service

import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Downloads the local speaker embedding model on first enrollment.
 * The official release artifact is pinned by byte size and SHA-256.
 */
internal object OwnerVoiceModelManager {
    private const val MODEL_FILE_NAME = "3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx"
    private const val MODEL_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/$MODEL_FILE_NAME"
    private const val EXPECTED_SIZE = 26_485_263L
    private const val EXPECTED_SHA256 =
        "c59158379255ad66e161679cca6af8d52d51e389e3224ab7d7a7baae295c2db5"

    @Synchronized
    @Throws(IOException::class)
    fun ensureModel(filesDir: File): File {
        val target = File(File(filesDir, "owner-voice"), MODEL_FILE_NAME)
        if (isValidModelFile(target)) return target

        val directory = target.parentFile ?: throw IOException("Invalid model directory")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Cannot create owner voice model directory")
        }

        val temporary = File(directory, "$MODEL_FILE_NAME.part")
        val backup = File(directory, "$MODEL_FILE_NAME.backup")
        temporary.delete()

        try {
            downloadAndVerify(temporary)
            backup.delete()
            val hadPrevious = target.exists()
            if (hadPrevious && !target.renameTo(backup)) {
                throw IOException("Cannot preserve previous owner voice model")
            }
            if (!temporary.renameTo(target)) {
                if (hadPrevious) backup.renameTo(target)
                throw IOException("Cannot activate owner voice model")
            }
            backup.delete()
            return target
        } catch (error: Exception) {
            temporary.delete()
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            if (error is IOException) throw error
            throw IOException("Owner voice model download failed", error)
        }
    }

    internal fun isValidModelFile(file: File): Boolean {
        return file.isFile &&
            file.length() == EXPECTED_SIZE &&
            runCatching { sha256(file) == EXPECTED_SHA256 }.getOrDefault(false)
    }

    @Throws(IOException::class)
    private fun downloadAndVerify(destination: File) {
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }

        try {
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("Speaker model download returned HTTP $status")
            val contentLength = connection.contentLengthLong
            if (contentLength > 0L && contentLength != EXPECTED_SIZE) {
                throw IOException("Speaker model has an unexpected content length")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > EXPECTED_SIZE) {
                            throw IOException("Speaker model exceeds the expected size")
                        }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }

            if (total != EXPECTED_SIZE) throw IOException("Speaker model download is incomplete")
            val actualHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (actualHash != EXPECTED_SHA256) {
                throw IOException("Speaker model SHA-256 verification failed")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
