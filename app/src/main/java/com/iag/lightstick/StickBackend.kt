package com.iag.lightstick

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/** Credentials stay in memory. A session's default diagnostic text never exposes its token. */
data class StickBackendSession(val token: String, val openId: String, val expiresAt: Long) {
    override fun toString() = "StickBackendSession(token=<redacted>, openId=<redacted>, expiresAt=$expiresAt)"
}

class StickBackendException(val httpStatus: Int?, val code: Int?, message: String) : IOException(message)

internal data class CloudArrangement(val id: String, val name: String, val createdAtMs: Long)

internal data class CloudArrangementDownload(val projectJson: String, val videoUrl: String?)

/** Blocking IO client for the owner's service. Call from Dispatchers.IO, never the UI thread. */
class StickBackendClient(
    baseUrl: String,
    private val openId: String?,
    token: String = "",
    allowLoopbackHttp: Boolean = false,
) {
    private val base: String
    @Volatile private var sessionToken: String = token

    init {
        require(baseUrl == baseUrl.trim() && baseUrl.none { it.isISOControl() }) { "服务地址格式错误" }
        val uri = try { URI(baseUrl) } catch (_: Exception) { throw IllegalArgumentException("服务地址格式错误") }
        val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.ROOT)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val loopback = host in setOf("127.0.0.1", "localhost", "::1")
        require(host != null && (scheme == "https" || (scheme == "http" && allowLoopbackHttp && loopback))) {
            "服务地址必须使用 HTTPS；开发测试仅可显式允许本机 HTTP"
        }
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535) && !uri.isOpaque &&
            uri.rawPath.orEmpty().split('/').none { it == "." || it == ".." }) { "服务地址不能含凭据、查询串或片段" }
        require(openId == null || (validHeader(openId) && openId.length <= 128)) { "openId 格式错误" }
        require(openId != null || token.isEmpty()) { "公开编排连接不接受登录令牌" }
        require(token.isEmpty() || (validHeader(token) && token.length <= 256)) { "登录令牌格式错误" }
        base = baseUrl.trimEnd('/')
    }

    fun login(secret: String): StickBackendSession {
        val openId = requireNotNull(openId) { "此连接用于读取公开编排" }
        require(secret.isNotBlank()) { "请输入管理员预置的登录密钥" }
        val data = request("POST", "/app/loginByOpenId", JSONObject().put("openId", openId).put("secret", secret),
            authenticated = false, sensitive = listOf(secret))
        val session = responseValue {
            val receivedToken = data.get("token") as? String ?: error("token")
            val receivedOpenId = data.get("openId") as? String ?: error("openId")
            val expires = integer(data, "expires_at")
            check(validHeader(receivedToken) && receivedToken.length in 16..256 && receivedOpenId == openId && expires > 0)
            StickBackendSession(receivedToken, receivedOpenId, expires)
        }
        sessionToken = session.token
        return session
    }

    fun presets(): List<StickPreset> {
        val data = get("/api/index/getColor")
        return responseValue { StickPreset.parseResponse(JSONObject().put("code", 200).put("data", data)) }
    }

    fun bind(candidate: StickCandidate, code: String, row: String, site: String): Long {
        require(candidate.address.isNotBlank() && candidate.address.length <= 160) { "设备标识不可为空" }
        require(validHex(candidate.advertisedMac, 256)) { "缺少有效的广播 MAC，不能使用系统连接地址替代" }
        require(listOf(code, row, site).all { it.isNotBlank() && it.length <= 80 }) { "请填写棒子编号与座位" }
        val data = request("POST", "/api/index/stickBind", JSONObject().put("id", candidate.address)
            .put("mac", candidate.advertisedMac.uppercase(Locale.ROOT)).put("code", code).put("row", row).put("site", site))
        return responseValue { integer(data, "stick_id").also { check(it > 0) } }
    }

    fun area(nums: String, row: String, col: String, stickId: Long): Int {
        require(stickId > 0 && listOf(nums, row, col).all { it.isNotBlank() && it.length <= 80 }) { "区域或座位信息不完整" }
        val data = request("POST", "/api/index/getArea", JSONObject().put("nums", nums).put("row", row)
            .put("col", col).put("stick_id", stickId))
        return responseValue { integer(data, "glow_code").also { check(it in 0L..255L) }.toInt() }
    }

    fun recordFrame(direction: String, rawHex: String, deviceId: String, extensions: JSONObject = JSONObject()) {
        require(direction == "tx" || direction == "rx") { "控制帧方向错误" }
        require(validHex(rawHex, 16384)) { "原始控制帧必须为完整十六进制字节" }
        require(deviceId.length <= 160) { "设备标识过长" }
        request("POST", "/api/index/recordFrame", JSONObject().put("direction", direction)
            .put("raw_hex", rawHex.uppercase(Locale.ROOT)).put("device_id", deviceId).put("extensions", extensions))
    }

    fun logout() {
        try { request("POST", "/app/logout", JSONObject()) }
        finally { sessionToken = "" }
    }

    internal fun cloudArrangements(): List<CloudArrangement> {
        val data = request("GET", if (openId == null) "/cloud/arrangements" else "/api/arrangements",
            authenticated = openId != null)
        return responseValue {
            val projects = data.getJSONArray("projects")
            check(projects.length() <= 200)
            (0 until projects.length()).map { index ->
                val row = projects.getJSONObject(index)
                val id = row.get("id") as String
                val name = row.get("name") as String
                val createdAtMs = integer(row, "created_at")
                check(CLOUD_PROJECT_ID.matches(id) && name.isNotBlank() && name.length <= 320 && createdAtMs > 0)
                CloudArrangement(id, name, createdAtMs)
            }.also { rows -> check(rows.distinctBy(CloudArrangement::id).size == rows.size) }
        }
    }

    internal fun downloadCloudArrangement(id: String): CloudArrangementDownload {
        require(CLOUD_PROJECT_ID.matches(id)) { "云端工程标识无效" }
        val data = request("GET", if (openId == null) "/cloud/arrangements/download" else "/api/arrangements/download",
            query = mapOf("id" to id), authenticated = openId != null,
            responseLimit = InputLimits.PROJECT_BYTES + 4096 + 4 * MAX_CLOUD_VIDEO_URL_CHARS)
        return responseValue {
            val project = data.getJSONObject("project").toString()
            check(project.toByteArray(Charsets.UTF_8).size <= InputLimits.PROJECT_BYTES)
            val videoUrl = if (data.isNull("video_url")) null else requireCloudVideoUrl(data.get("video_url") as String)
            CloudArrangementDownload(project, videoUrl)
        }
    }

    /** Authenticated read helpers return data only, keeping credentials out of query parameters. */
    fun get(path: String, query: Map<String, String> = emptyMap()): JSONObject = request("GET", path, query = query)

    private fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        query: Map<String, String> = emptyMap(),
        authenticated: Boolean = true,
        sensitive: List<String> = emptyList(),
        responseLimit: Int = MAX_RESPONSE_BYTES,
    ): JSONObject {
        require(path.matches(Regex("/[A-Za-z0-9/_-]+")) && !path.startsWith("//")) { "接口路径格式错误" }
        require(query.keys.none { it.lowercase(Locale.ROOT) in setOf("token", "openid", "secret", "password") }) {
            "凭据不能放入查询串"
        }
        val authToken = sessionToken
        if (authenticated && (openId == null || authToken.isEmpty())) {
            throw StickBackendException(null, 401, "请先登录自己的服务")
        }
        val suffix = if (query.isEmpty()) "" else query.entries.joinToString("&", "?") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }
        val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
        require(payload == null || payload.size <= MAX_REQUEST_BYTES) { "请求超过 64KiB" }
        val connection = try { URI(base + path + suffix).toURL().openConnection() as HttpURLConnection }
        catch (_: Exception) { throw StickBackendException(null, null, "无法建立服务连接") }
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            if (authenticated) {
                connection.setRequestProperty("token", authToken)
                connection.setRequestProperty("openId", openId)
            }
            if (payload != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
            }
            val status = connection.responseCode
            if (status in 300..399) throw StickBackendException(status, null, "服务返回重定向，已停止请求")
            val sizeError = if (responseLimit == MAX_RESPONSE_BYTES) "服务响应超过 1MiB" else "工程响应超过下载大小限制"
            if (connection.contentLengthLong > responseLimit) throw StickBackendException(status, null, sizeError)
            val input = if (status in 200..299) connection.inputStream else connection.errorStream
            val raw = input?.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count == -1) break
                    if (output.size() + count > responseLimit) throw StickBackendException(status, null, sizeError)
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }.orEmpty()
            val response = try { JSONObject(raw) } catch (_: Exception) {
                throw StickBackendException(status, null, "服务返回的 JSON 格式错误")
            }
            val code = try { integer(response, "code").also { check(it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) }.toInt() }
            catch (_: Exception) { throw StickBackendException(status, null, "服务响应缺少有效状态码") }
            if (status != 200 || code != 200) {
                val message = (response.opt("msg") as? String) ?: "服务请求失败"
                val redacted = (sensitive + authToken).filter { it.isNotEmpty() }.fold(message) { text, value ->
                    text.replace(value, "<redacted>")
                }.replace(Regex("[\\p{Cntrl}]"), " ").take(240)
                throw StickBackendException(status, code, redacted.ifBlank { "服务请求失败" })
            }
            return try { response.getJSONObject("data") } catch (_: Exception) {
                throw StickBackendException(status, code, "服务响应的 data 格式错误")
            }
        } catch (failure: StickBackendException) { throw failure }
        catch (_: IOException) { throw StickBackendException(null, null, "服务连接失败或超时") }
        catch (_: Exception) { throw StickBackendException(null, null, "服务请求失败") }
        finally { connection.disconnect() }
    }

    private fun <T> responseValue(read: () -> T): T = try { read() }
        catch (_: Exception) { throw StickBackendException(200, 200, "服务响应数据格式错误") }

    companion object {
        private const val TIMEOUT_MS = 10_000
        private const val MAX_REQUEST_BYTES = 64 * 1024
        private const val MAX_RESPONSE_BYTES = 1024 * 1024
        private val CLOUD_PROJECT_ID = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private fun validHeader(value: String) = value.isNotEmpty() && value.all { it.code in 0x21..0x7E }
        private fun validHex(value: String, maximumBytes: Int) = value.isNotEmpty() && value.length <= maximumBytes * 2 &&
            value.length % 2 == 0 && value.matches(Regex("[0-9A-Fa-f]+"))
        private fun integer(objectValue: JSONObject, key: String): Long {
            val number = objectValue.get(key)
            check(number is Number)
            return number.toString().toLongOrNull() ?: error("整数格式错误")
        }
    }
}
