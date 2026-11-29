package com.sirrlevi.guardian.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Firebase Storage REST transport using the same Firebase Auth ID token as Guardian's Realtime Database client.
 *
 * Original photos/videos stay as binary objects in Cloud Storage; only their small preview/metadata lives in RTDB.
 * Upload sessions are short-lived bearer capabilities and are never persisted or logged.
 */
class FirebaseStorageRest(private val bucket: String) {
    companion object {
        const val MAX_ORIGINAL_BYTES = 250L * 1024L * 1024L
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 120_000
        private const val BUFFER_SIZE = 256 * 1024
        private const val STORAGE_HOST = "firebasestorage.googleapis.com"
    }

    fun isConfigured(): Boolean =
        bucket.matches(Regex("^[a-z0-9][a-z0-9._-]{2,222}$"))

    /** Uploads one original file through Firebase Storage's resumable-upload protocol. */
    fun upload(
        session: GuardianSession,
        objectPath: String,
        contentType: String,
        sizeBytes: Long,
        source: InputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ) {
        requireConfigured()
        requireValidPath(objectPath)
        require(sizeBytes in 1..MAX_ORIGINAL_BYTES) { "The original file exceeds Guardian's 250 MB backup limit." }
        require(contentType.startsWith("image/") || contentType.startsWith("video/")) { "Only image and video files can be backed up." }

        val start = URL("$BASE?uploadType=resumable&name=${encode(objectPath)}").openConnection() as HttpURLConnection
        val uploadUrl: String
        try {
            start.requestMethod = "POST"
            start.connectTimeout = CONNECT_TIMEOUT_MS
            start.readTimeout = READ_TIMEOUT_MS
            start.setRequestProperty("Authorization", "Firebase ${session.idToken}")
            start.setRequestProperty("X-Goog-Upload-Protocol", "resumable")
            start.setRequestProperty("X-Goog-Upload-Command", "start")
            start.setRequestProperty("X-Goog-Upload-Header-Content-Type", contentType)
            start.setRequestProperty("X-Goog-Upload-Header-Content-Length", sizeBytes.toString())
            start.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            start.doOutput = true
            val metadata = com.google.gson.JsonObject().apply {
                addProperty("name", objectPath)
                addProperty("contentType", contentType)
            }.toString().toByteArray(Charsets.UTF_8)
            start.setFixedLengthStreamingMode(metadata.size)
            start.outputStream.use { it.write(metadata); it.flush() }

            val code = start.responseCode
            if (code !in 200..299) throw IOException("Firebase Storage could not start the upload (HTTP $code).")
            val uploadStatus = start.getHeaderField("X-Goog-Upload-Status")
            if (!uploadStatus.isNullOrBlank() && !uploadStatus.equals("active", ignoreCase = true)) {
                throw IOException("Firebase Storage did not activate the resumable upload (status $uploadStatus).")
            }
            uploadUrl = start.getHeaderField("X-Goog-Upload-URL")
                ?: start.getHeaderField("Location")
                ?: throw IOException("Firebase Storage did not return an upload session.")
            val parsed = URL(uploadUrl)
            if (parsed.protocol != "https" || !parsed.host.equals(STORAGE_HOST, ignoreCase = true)) {
                throw IOException("Firebase Storage returned an unexpected upload host.")
            }
        } finally {
            start.disconnect()
        }

        val upload = URL(uploadUrl).openConnection() as HttpURLConnection
        try {
            upload.requestMethod = "POST"
            upload.doOutput = true
            upload.connectTimeout = CONNECT_TIMEOUT_MS
            upload.readTimeout = READ_TIMEOUT_MS
            upload.setFixedLengthStreamingMode(sizeBytes)
            upload.setRequestProperty("Content-Type", "application/octet-stream")
            upload.setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
            upload.setRequestProperty("X-Goog-Upload-Offset", "0")

            var sent = 0L
            source.use { input ->
                upload.outputStream.use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        sent += read
                        if (sent > sizeBytes) throw IOException("The original file changed while it was being uploaded.")
                        output.write(buffer, 0, read)
                        onProgress(sent, sizeBytes)
                    }
                    output.flush()
                }
            }
            if (sent != sizeBytes) throw IOException("The original file changed while it was being uploaded.")
            val code = upload.responseCode
            if (code !in 200..299) throw IOException("Firebase Storage could not finish the upload (HTTP $code).")
        } finally {
            upload.disconnect()
        }
    }

    /** Downloads an authenticated original to a temporary file without loading a large video into memory. */
    fun downloadToFile(
        session: GuardianSession,
        objectPath: String,
        destination: File,
        expectedBytes: Long = 0L
    ): File {
        requireConfigured()
        requireValidPath(objectPath)
        if (expectedBytes > MAX_ORIGINAL_BYTES) throw IOException("This original is larger than Guardian's 250 MB download limit.")

        val url = URL("$BASE/${encode(objectPath)}?alt=media")
        val connection = url.openConnection() as HttpURLConnection
        val temporary = File(destination.parentFile ?: destination.absoluteFile.parentFile, destination.name + ".part")
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Authorization", "Firebase ${session.idToken}")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("Firebase Storage could not download the original (HTTP $code).")

            val declared = connection.getHeaderFieldLong("Content-Length", -1L)
            if (declared > MAX_ORIGINAL_BYTES || (expectedBytes > 0L && declared > 0L && declared != expectedBytes)) {
                throw IOException("The stored original has an unexpected file size.")
            }

            temporary.parentFile?.mkdirs()
            var received = 0L
            connection.inputStream.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        received += read
                        if (received > MAX_ORIGINAL_BYTES || (expectedBytes > 0L && received > expectedBytes)) {
                            throw IOException("The downloaded original exceeds its expected size.")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            if (expectedBytes > 0L && received != expectedBytes) throw IOException("The downloaded original is incomplete.")
            if (destination.exists() && !destination.delete()) throw IOException("Could not replace the previous temporary download.")
            if (!temporary.renameTo(destination)) throw IOException("Could not prepare the downloaded original.")
            return destination
        } catch (e: Exception) {
            temporary.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    fun delete(session: GuardianSession, objectPath: String) {
        requireConfigured()
        requireValidPath(objectPath)
        val connection = URL("$BASE/${encode(objectPath)}").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "DELETE"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Authorization", "Firebase ${session.idToken}")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_NO_CONTENT && code != HttpURLConnection.HTTP_NOT_FOUND) {
                throw IOException("Firebase Storage could not delete the original (HTTP $code).")
            }
        } finally {
            connection.disconnect()
        }
    }

    private val BASE: String get() = "https://$STORAGE_HOST/v0/b/${encode(bucket)}/o"

    private fun requireConfigured() {
        if (!isConfigured()) throw IOException("Original-quality backup needs FIREBASE_STORAGE_BUCKET and a configured Firebase Storage bucket.")
    }

    private fun requireValidPath(path: String) {
        require(path.isNotBlank() && path.length <= 1024 && !path.contains('\n') && !path.contains('\r')) {
            "The original file path is invalid."
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
