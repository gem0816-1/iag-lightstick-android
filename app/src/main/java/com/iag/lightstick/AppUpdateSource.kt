package com.iag.lightstick

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

internal data class AppUpdate(
    val versionCode: Long,
    val versionName: String,
    val size: Long,
    val sha256: String,
    val filename: String,
) {
    init {
        require(filename == "iag-lightstick-$versionCode.apk")
    }
}

internal sealed interface AppUpdateCheck {
    data object NoStableRelease : AppUpdateCheck
    data class Success(val update: AppUpdate?, val announcements: List<String>) : AppUpdateCheck
}

internal class AppUpdateSource(baseUrl: String, allowLoopbackHttp: Boolean = false) {
    private val base = URI(baseUrl).also { uri ->
        val host = uri.host?.trim('[', ']')
        require(host != null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawUserInfo == null && (uri.scheme == "https" ||
                (allowLoopbackHttp && uri.scheme == "http" && host in setOf("127.0.0.1", "localhost", "::1"))))
    }
    private val channel = when (base.rawPath) {
        "/app/beta/" -> "beta"
        "/app/stable/" -> "stable"
        else -> throw IllegalArgumentException("无效的直装更新渠道")
    }

    fun checkForUpdate(currentCode: Long): AppUpdateCheck {
        val info = try {
            parse(readJson("latest.json", 4096))
        } catch (failure: UpdateHttpException) {
            if (channel == "stable" && failure.status == HttpURLConnection.HTTP_NOT_FOUND) {
                return AppUpdateCheck.NoStableRelease
            }
            throw failure
        }
        val catalog = readJson("releases.json", 4 * 1024 * 1024)
        require(catalog.opt("channel") == channel)
        val notes = catalog.getJSONArray("announcements")
        val announcements = List(notes.length()) { index ->
            val text = notes.getJSONObject(index).get("text")
            require(text is String && text.isNotBlank())
            text
        }
        return AppUpdateCheck.Success(info.takeIf { it.versionCode > currentCode }, announcements)
    }

    fun download(update: AppUpdate, directory: File, verifyApk: (File) -> Unit, progress: (Int) -> Unit): File {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法准备更新文件")
        val target = File(directory, "update.apk")
        val temporary = File.createTempFile("download-", ".apk", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            get(update.filename) { conn ->
                val declared = conn.contentLengthLong
                require(declared < 0 || declared == update.size)
                conn.inputStream.use { input ->
                    temporary.outputStream().buffered().use { output ->
                        val bytes = ByteArray(64 * 1024)
                        var received = 0L
                        var lastProgress = -1
                        while (true) {
                            val size = input.read(bytes)
                            if (size < 0) break
                            received += size
                            require(received <= update.size)
                            digest.update(bytes, 0, size)
                            output.write(bytes, 0, size)
                            val percentage = (received * 100 / update.size).toInt()
                            if (percentage != lastProgress) {
                                lastProgress = percentage
                                progress(percentage)
                            }
                        }
                        require(received == update.size)
                    }
                }
            }
            require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == update.sha256)
            verifyApk(temporary)
            java.nio.file.Files.move(temporary.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun <T> get(name: String, read: (HttpURLConnection) -> T): T {
        val connection = base.resolve(name).toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Accept-Encoding", "identity")
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw UpdateHttpException(status)
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun readJson(name: String, limit: Int): JSONObject = get(name) { connection ->
        require(connection.contentLengthLong <= limit)
        val out = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val bytes = ByteArray(8192)
            while (true) {
                val size = input.read(bytes)
                if (size < 0) break
                require(out.size() + size <= limit)
                out.write(bytes, 0, size)
            }
        }
        JSONObject(out.toString("UTF-8"))
    }

    private class UpdateHttpException(val status: Int) : IOException("请求更新失败")

    companion object {
        private val version = Regex("[0-9]{1,7}(\\.[0-9]{1,7}){1,3}")
        private val digest = Regex("[0-9a-f]{64}")

        private fun parse(data: JSONObject): AppUpdate {
            val code = (data.get("versionCode") as? Number)?.toString()?.toLongOrNull()
            val size = (data.get("bytes") as? Number)?.toString()?.toLongOrNull()
            val name = data.get("versionName") as? String
            val hash = data.get("sha256") as? String
            val filename = data.get("file") as? String
            require(code != null && code in 1..2_100_000_000L && size != null && size in 1..(128L * 1024 * 1024) &&
                name != null && version.matches(name) && hash != null && digest.matches(hash) && filename != null)
            return AppUpdate(code, name, size, hash, filename)
        }
    }
}
