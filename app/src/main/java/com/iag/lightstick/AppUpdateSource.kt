package com.iag.lightstick

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

internal data class AppUpdate(val versionCode: Long, val versionName: String, val size: Long, val sha256: String) {
    val filename get() = "iag-lightstick-$versionCode.apk"
}

internal class AppUpdateSource(baseUrl: String, allowLoopbackHttp: Boolean = false) {
    private val base = URI(baseUrl).also { uri ->
        val host = uri.host?.trim('[', ']')
        require(host != null && uri.path.endsWith("/") && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawUserInfo == null && (uri.scheme == "https" ||
                (allowLoopbackHttp && uri.scheme == "http" && host in setOf("127.0.0.1", "localhost", "::1"))))
    }

    fun latest(currentCode: Long): AppUpdate? {
        val info = get("latest.json") { conn ->
            checkLength(conn, 4096)
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val bytes = ByteArray(1024)
                while (true) {
                    val size = input.read(bytes)
                    if (size < 0) break
                    require(out.size() + size <= 4096)
                    out.write(bytes, 0, size)
                }
            }
            parse(JSONObject(out.toString("UTF-8")))
        }
        return info.takeIf { it.versionCode > currentCode }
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
            if (connection.responseCode != 200) throw IOException("请求更新失败")
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun checkLength(connection: HttpURLConnection, limit: Long) {
        require(connection.contentLengthLong <= limit)
    }

    companion object {
        private val version = Regex("[0-9]{1,7}(\\.[0-9]{1,7}){1,3}")
        private val digest = Regex("[0-9a-f]{64}")

        private fun parse(data: JSONObject): AppUpdate {
            val code = (data.get("versionCode") as? Number)?.toString()?.toLongOrNull()
            val size = (data.get("bytes") as? Number)?.toString()?.toLongOrNull()
            val name = data.get("versionName") as? String
            val hash = data.get("sha256") as? String
            require(code != null && code in 1..2_100_000_000L && size != null && size in 1..(128L * 1024 * 1024) &&
                name != null && version.matches(name) && hash != null && digest.matches(hash))
            return AppUpdate(code, name, size, hash).also { require(data.get("file") == it.filename) }
        }
    }
}
