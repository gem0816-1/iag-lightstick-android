package com.iag.lightstick

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class StickBackendTest {
    private val user = "fixture-owner"
    private val token = "fixture-token-only-for-local-tests"

    @Test fun loginPresetsAndLogoutUseTheDocumentedHeadersAndEnvelope() {
        val requests = CopyOnWriteArrayList<Request>()
        Fixture { request ->
            requests += request
            when (request.target) {
                "/app/loginByOpenId" -> {
                    assertEquals("POST", request.method)
                    assertEquals(user, request.json().getString("openId"))
                    assertEquals("fixture-secret-123", request.json().getString("secret"))
                    assertFalse(request.headers.containsKey("token"))
                    ok(JSONObject().put("token", token).put("openId", user).put("expires_at", 2000000000L))
                }
                "/api/index/getColor" -> {
                    assertEquals("GET", request.method)
                    assertEquals(token, request.headers["token"])
                    assertEquals(user, request.headers["openid"])
                    Response(body = """{"code":200,"data":{"colors":[{"id":1,"name":"固定橙","color":"#FF8C00","color_type":4,"interval":0,"value":"#FF8C00"},{"id":4,"name":"彩环","color":"#FF0000","color_type":5,"interval":500}]}}""")
                }
                "/app/logout" -> {
                    assertEquals("POST", request.method)
                    assertEquals(token, request.headers["token"])
                    ok(JSONObject())
                }
                else -> error("Unexpected fixture route")
            }
        }.use { fixture ->
            val client = fixture.client()
            val session = client.login("fixture-secret-123")
            assertEquals(token, session.token)
            assertEquals(user, session.openId)
            assertEquals(2000000000L, session.expiresAt)
            assertFalse(session.toString().contains(token))
            val presets = client.presets()
            assertEquals(listOf(StickColorType.SOLID, StickColorType.RAINBOW), presets.map { it.colorType })
            assertEquals("#FF8C00", presets[0].value)
            assertEquals(500, presets[1].interval)
            client.logout()
            val failure = assertThrows(StickBackendException::class.java) { client.presets() }
            assertEquals(401, failure.code)
            assertEquals(3, requests.size)
        }
    }

    @Test fun seatBindingAndAreaKeepDeviceIdSeparateFromTheFullAdvertisedMac() {
        val requests = CopyOnWriteArrayList<Request>()
        Fixture { request ->
            requests += request
            assertEquals("POST", request.method)
            assertEquals(token, request.headers["token"])
            val body = request.json()
            when (request.target) {
                "/api/index/stickBind" -> {
                    assertEquals("system-device-id", body.getString("id"))
                    assertEquals("0102030405060708", body.getString("mac"))
                    assertEquals("back-code", body.getString("code"))
                    assertEquals("01", body.getString("row"))
                    assertEquals("002", body.getString("site"))
                    ok(JSONObject().put("stick_id", 42))
                }
                "/api/index/getArea" -> {
                    assertEquals("zone-A", body.getString("nums"))
                    assertEquals("01", body.getString("row"))
                    assertEquals("002", body.getString("col"))
                    assertEquals(42L, body.getLong("stick_id"))
                    ok(JSONObject().put("stick_id", 42).put("glow_code", 7))
                }
                else -> error("Unexpected fixture route")
            }
        }.use { fixture ->
            val client = fixture.client(token)
            val candidate = StickCandidate("system-device-id", "display", -50, true, "0102030405060708")
            val id = client.bind(candidate, "back-code", "01", "002")
            assertEquals(42L, id)
            assertEquals(7, client.area("zone-A", "01", "002", id))
            assertEquals(2, requests.size)
        }
    }

    @Test fun rawNotificationAndUnknownExtensionsAreSentWithoutInterpretation() {
        Fixture { request ->
            assertEquals("/api/index/recordFrame", request.target)
            val body = request.json()
            assertEquals("rx", body.getString("direction"))
            assertEquals("00112233FF", body.getString("raw_hex"))
            assertEquals("device-fixture", body.getString("device_id"))
            val extensions = body.getJSONObject("extensions")
            assertEquals("preserve-this", extensions.getString("unknown_field"))
            assertTrue(extensions.isNull("notification_meaning"))
            ok(JSONObject().put("log_id", 1))
        }.use { fixture ->
            fixture.client(token).recordFrame("rx", "00112233ff", "device-fixture",
                JSONObject().put("unknown_field", "preserve-this").put("notification_meaning", JSONObject.NULL))
        }
    }

    @Test fun authenticatedReadHelpersEncodeQueriesWithoutPuttingCredentialsInUrls() {
        Fixture { request ->
            assertEquals("/api/index/getNum?stick_id=42&fixture=A+B%26C", request.target)
            assertEquals(token, request.headers["token"])
            assertEquals(user, request.headers["openid"])
            ok(JSONObject().put("fixture", "ok"))
        }.use { fixture ->
            assertEquals("ok", fixture.client(token).get("/api/index/getNum",
                linkedMapOf("stick_id" to "42", "fixture" to "A B&C")).getString("fixture"))
        }
    }

    @Test fun insecureOrCredentialBearingBaseUrlsAreRejectedBeforeAnyRequest() {
        for (url in listOf("http://example.invalid", "http://127.0.0.1", "https://user:secret@example.invalid",
            "https://example.invalid?token=secret", "https://example.invalid/#fragment", "https://example.invalid:0",
            "https://example.invalid:65536", " https://example.invalid", "https://example.invalid/../")) {
            assertThrows(IllegalArgumentException::class.java) { StickBackendClient(url, user) }
        }
        for (url in listOf("http://example.invalid", "http://127.0.0.1.example.invalid", "http://localhost.example.invalid",
            "http://0.0.0.0", "http://127.1")) {
            assertThrows(IllegalArgumentException::class.java) { StickBackendClient(url, user, allowLoopbackHttp = true) }
        }
        assertThrows(IllegalArgumentException::class.java) { StickBackendClient("https://example.invalid", "bad\r\nheader") }
        assertThrows(IllegalArgumentException::class.java) { StickBackendClient("https://example.invalid", user, "bad\nheader") }
    }

    @Test fun absentAuthenticationAndCredentialQueryParametersFailLocally() {
        val client = StickBackendClient("https://example.invalid", user)
        assertEquals(401, assertThrows(StickBackendException::class.java) { client.presets() }.code)
        for (key in listOf("token", "openId", "SECRET", "password")) {
            assertThrows(IllegalArgumentException::class.java) { client.get("/api/index/getNum", mapOf(key to "secret")) }
        }
        assertThrows(IllegalArgumentException::class.java) { client.get("//example.invalid") }
        assertThrows(IllegalArgumentException::class.java) { client.get("/api/index/getNum?token=secret") }
        assertThrows(IllegalArgumentException::class.java) { client.login(" ") }
    }

    @Test fun httpStatusAndEnvelopeCodeMustBothBeSuccessful() {
        for ((status, code) in listOf(401 to 401, 500 to 200, 200 to 403)) {
            Fixture { Response(status, """{"code":$code,"msg":"fixture denied","data":{}}""") }.use { fixture ->
                val failure = assertThrows(StickBackendException::class.java) { fixture.client(token).get("/api/index/getNum") }
                assertEquals(status, failure.httpStatus)
                assertEquals(code, failure.code)
                assertEquals("fixture denied", failure.message)
            }
        }
    }

    @Test fun redirectsAreNotFollowedWithAuthenticationHeaders() {
        val requests = CopyOnWriteArrayList<Request>()
        Fixture { request ->
            requests += request
            Response(302, "", mapOf("Location" to "/would-leak-token"))
        }.use { fixture ->
            val failure = assertThrows(StickBackendException::class.java) { fixture.client(token).get("/api/index/getNum") }
            assertEquals(302, failure.httpStatus)
            assertEquals(listOf("/api/index/getNum"), requests.map { it.target })
        }
    }

    @Test fun publicProjectsRefreshAndDownloadWithoutCredentials() {
        val id = "22345678-1234-5678-1234-567812345678"
        val project = JSONObject().put("timeline_name", "公开工程")
        val requests = CopyOnWriteArrayList<String>()
        Fixture { request ->
            assertEquals("GET", request.method)
            assertFalse(request.headers.keys.any { it in setOf("token", "openid", "cookie", "authorization") })
            requests += request.target
            when (request.target) {
                "/cloud/arrangements" -> Response(body = """{"code":200,"data":{"projects":[{"id":"$id","name":"公开工程","created_at":1700000000000}]}}""")
                "/cloud/arrangements/download?id=$id" -> ok(JSONObject().put("project", project))
                else -> error("Unexpected public route")
            }
        }.use { fixture ->
            val client = StickBackendClient(fixture.base, null, allowLoopbackHttp = true)
            assertEquals(listOf(CloudArrangement(id, "公开工程", 1700000000000L)), client.cloudArrangements())
            val download = client.downloadCloudArrangement(id)
            assertEquals("公开工程", JSONObject(download.projectJson).getString("timeline_name"))
            assertNull(download.videoUrl)
            assertEquals(listOf("/cloud/arrangements", "/cloud/arrangements/download?id=$id"), requests.toList())
        }
    }

    @Test fun publicDownloadReadsOnlyValidHttpsVideoMetadata() {
        val id = "22345678-1234-5678-1234-567812345678"
        val prefix = "HTTPS://video.example.test/"
        val longest = prefix + "🎬".repeat(2048 - prefix.length)
        for (value in listOf(longest, longest + "x", "", "http://video.example.test", "https:///video",
            "https://user:password@video.example.test", "https://@video.example.test", 123)) {
            Fixture { request ->
                assertEquals("/cloud/arrangements/download?id=$id", request.target)
                ok(JSONObject().put("project", JSONObject()).put("video_url", value))
            }.use { fixture ->
                val client = StickBackendClient(fixture.base, null, allowLoopbackHttp = true)
                if (value == longest) assertEquals(longest, client.downloadCloudArrangement(id).videoUrl)
                else assertThrows(StickBackendException::class.java) { client.downloadCloudArrangement(id) }
            }
        }
    }

    @Test fun updaterUsesOnlyTheSelectedChannelAndVerifiesTheApk() {
        for (channel in listOf("beta", "stable")) {
            val apk = "$channel apk fixture"
            val update = updateFor(apk)
            val announcements = listOf("$channel 更新公告", "第二条公告\n详情")
            Fixture { request ->
                assertEquals("GET", request.method)
                assertEquals("identity", request.headers["accept-encoding"])
                when (request.target) {
                    "/app/$channel/latest.json" -> Response(body = manifest(update).toString())
                    "/app/$channel/releases.json" -> Response(body = catalog(channel, update, announcements))
                    "/app/$channel/${update.filename}" -> Response(body = apk)
                    else -> error("Unexpected update route: ${request.target}")
                }
            }.use { fixture ->
                val source = fixture.updateSource(channel)
                assertEquals(AppUpdateCheck.Success(null, announcements), source.checkForUpdate(42))
                assertEquals(AppUpdateCheck.Success(null, announcements), source.checkForUpdate(43))
                val result = source.checkForUpdate(41) as AppUpdateCheck.Success
                assertEquals(AppUpdateCheck.Success(update, announcements), result)
                val next = requireNotNull(result.update)
                val dir = Files.createTempDirectory("iag-update-test").toFile()
                try {
                    var checked = false
                    val file = source.download(next, dir, {
                        assertEquals(apk, it.readText())
                        checked = true
                    }) {}
                    assertTrue(checked)
                    assertEquals(apk, file.readText())
                    for (invalid in listOf(next.copy(size = next.size + 1), next.copy(sha256 = "0".repeat(64)))) {
                        assertThrows(IllegalArgumentException::class.java) {
                            source.download(invalid, dir, { error("Must validate bytes before the APK") }) {}
                        }
                    }
                    assertThrows(IllegalStateException::class.java) {
                        source.download(next, dir, { error("Signature verification failed") }) {}
                    }
                    assertEquals(listOf("update.apk"), dir.list()?.toList())
                    assertEquals(apk, file.readText())
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    }

    @Test fun updaterStopsAtAnEmptyStableManifest() {
        val requests = CopyOnWriteArrayList<String>()
        Fixture { request ->
            requests += request.target
            Response(404, "")
        }.use { fixture ->
            assertEquals(AppUpdateCheck.NoStableRelease, fixture.updateSource("stable").checkForUpdate(41))
            assertThrows(IOException::class.java) { fixture.updateSource("beta").checkForUpdate(41) }
            assertEquals(listOf("/app/stable/latest.json", "/app/beta/latest.json"), requests.toList())
        }
    }

    @Test fun updaterReportsServiceFailureAndConnectionLossAsFailedChecks() {
        val source = Fixture { request ->
            assertEquals("/app/stable/latest.json", request.target)
            Response(503, "Unavailable")
        }.use { fixture ->
            fixture.updateSource("stable").also { updater ->
                assertThrows(IOException::class.java) { updater.checkForUpdate(41) }
            }
        }
        assertThrows(IOException::class.java) { source.checkForUpdate(41) }
    }

    @Test fun updaterRejectsUnavailableOrWrongChannelAnnouncements() {
        val update = updateFor("apk fixture")
        Fixture { request ->
            when (request.target) {
                "/app/stable/latest.json", "/app/beta/latest.json" -> Response(body = manifest(update).toString())
                "/app/stable/releases.json" -> Response(404, "")
                "/app/beta/releases.json" -> Response(body = catalog("stable", update, listOf("正式版公告")))
                else -> error("Unexpected update route: ${request.target}")
            }
        }.use { fixture ->
            assertThrows(IOException::class.java) { fixture.updateSource("stable").checkForUpdate(41) }
            assertThrows(IllegalArgumentException::class.java) { fixture.updateSource("beta").checkForUpdate(41) }
        }
    }

    @Test fun updaterRejectsRedirectsAndManifestPaths() {
        val update = updateFor("apk fixture")
        for (path in listOf("../stable/${update.filename}", "/app/stable/${update.filename}")) {
            Fixture { request ->
                assertEquals("/app/beta/latest.json", request.target)
                Response(body = manifest(update).put("file", path).toString())
            }.use { fixture ->
                assertThrows(IllegalArgumentException::class.java) { fixture.updateSource("beta").checkForUpdate(41) }
            }
        }
        Fixture { request ->
            assertEquals("/app/beta/latest.json", request.target)
            Response(302, "", mapOf("Location" to "/app/stable/latest.json"))
        }.use { fixture ->
            assertThrows(IOException::class.java) { fixture.updateSource("beta").checkForUpdate(41) }
        }
    }

    @Test fun updaterDiscardsFailedOrRedirectedDownloads() {
        val update = updateFor("apk fixture")
        val failures = listOf(Response(503, "Unavailable"),
            Response(307, "", mapOf("Location" to "/app/stable/${update.filename}")))
        val dir = Files.createTempDirectory("iag-update-failure-test").toFile()
        try {
            for (failure in failures) {
                Fixture { request ->
                    assertEquals("/app/beta/${update.filename}", request.target)
                    failure
                }.use { fixture ->
                    assertThrows(IOException::class.java) {
                        fixture.updateSource("beta").download(update, dir, { error("Unexpected APK verification") }) {}
                    }
                    assertTrue(dir.list().orEmpty().isEmpty())
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun malformedOrIncompatibleSuccessResponsesDoNotBecomeData() {
        for (body in listOf("<html>not json</html>", """{"code":"200","data":{}}""",
            """{"code":200.5,"data":{}}""", """{"code":200,"data":[]}""", """{"data":{}}""")) {
            Fixture { Response(body = body) }.use { fixture ->
                assertThrows(StickBackendException::class.java) { fixture.client(token).get("/api/index/getNum") }
            }
        }
        Fixture { ok(JSONObject().put("glow_code", 7.5)) }.use { fixture ->
            assertThrows(StickBackendException::class.java) { fixture.client(token).area("A", "1", "2", 1) }
        }
        Fixture { ok(JSONObject().put("glow_code", 256)) }.use { fixture ->
            assertThrows(StickBackendException::class.java) { fixture.client(token).area("A", "1", "2", 1) }
        }
    }

    @Test fun loginRejectsAnIdentityMismatchAndNeverExposesCredentialsInAnError() {
        Fixture { ok(JSONObject().put("token", token).put("openId", "other-user").put("expires_at", 2000000000L)) }.use { fixture ->
            assertThrows(StickBackendException::class.java) { fixture.client().login("fixture-secret-123") }
        }
        val secret = "fixture-secret-123"
        Fixture { Response(401, JSONObject().put("code", 401).put("msg", "$secret $token").put("data", JSONObject()).toString()) }.use { fixture ->
            val failure = assertThrows(StickBackendException::class.java) { fixture.client(token).login(secret) }
            assertFalse(failure.message.orEmpty().contains(secret))
            assertFalse(failure.message.orEmpty().contains(token))
        }
    }

    @Test fun oversizedResponsesAreBoundedEvenWithoutAContentLength() {
        Fixture { Response(body = " ".repeat(1024 * 1024 + 1), omitLength = true) }.use { fixture ->
            val failure = assertThrows(StickBackendException::class.java) { fixture.client(token).get("/api/index/getNum") }
            assertEquals("服务响应超过 1MiB", failure.message)
        }
        Fixture { Response(body = "{}", headers = mapOf("Content-Length" to "1048577")) }.use { fixture ->
            assertEquals("服务响应超过 1MiB", assertThrows(StickBackendException::class.java) {
                fixture.client(token).get("/api/index/getNum")
            }.message)
        }
    }

    @Test fun invalidFramesAndMissingAdvertisedIdentityFailBeforeNetworkIo() {
        val client = StickBackendClient("https://example.invalid", user, token)
        assertThrows(IllegalArgumentException::class.java) { client.bind(StickCandidate("system", "display", -50, true), "code", "row", "site") }
        for (hex in listOf("", "001", "00 GG", "0Z", "00".repeat(16385))) {
            assertThrows(IllegalArgumentException::class.java) { client.recordFrame("rx", hex, "fixture") }
        }
        assertThrows(IllegalArgumentException::class.java) { client.recordFrame("battery", "00", "fixture") }
    }

    private data class Request(val method: String, val target: String, val headers: Map<String, String>, val body: String) {
        fun json() = JSONObject(body)
    }
    private data class Response(val status: Int = 200, val body: String, val headers: Map<String, String> = emptyMap(), val omitLength: Boolean = false)
    private fun ok(data: JSONObject) = Response(body = JSONObject().put("code", 200).put("data", data).toString())

    private fun updateFor(apk: String): AppUpdate {
        val bytes = apk.toByteArray(Charsets.UTF_8)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return AppUpdate(42, "0.9.32", bytes.size.toLong(), hash, "iag-lightstick-42.apk")
    }

    private fun manifest(update: AppUpdate) = JSONObject()
        .put("versionCode", update.versionCode)
        .put("versionName", update.versionName)
        .put("bytes", update.size)
        .put("sha256", update.sha256)
        .put("file", update.filename)

    private fun catalog(channel: String, update: AppUpdate, announcements: List<String>) = JSONObject()
        .put("channel", channel)
        .put("latest", manifest(update))
        .put("versions", JSONArray().put(manifest(update).put("downloadPath", "/app/$channel/${update.filename}")))
        .put("announcements", JSONArray(announcements.map { JSONObject().put("text", it) }))
        .toString()

    /** Actual local TCP HTTP requests; no Android, original service, or external network is used. */
    private inner class Fixture(private val reply: (Request) -> Response) : Closeable {
        private val socket = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        private val error = AtomicReference<Throwable?>()
        @Volatile private var running = true
        private val thread = Thread {
            while (running) {
                try {
                    socket.accept().use { connection ->
                        connection.soTimeout = 3000
                        val input = BufferedInputStream(connection.getInputStream())
                        val first = line(input).split(' ')
                        check(first.size == 3)
                        val headers = linkedMapOf<String, String>()
                        while (true) {
                            val line = line(input)
                            if (line.isEmpty()) break
                            val index = line.indexOf(':')
                            check(index > 0)
                            headers[line.substring(0, index).lowercase()] = line.substring(index + 1).trim()
                        }
                        val size = headers["content-length"]?.toInt() ?: 0
                        val bytes = ByteArray(size)
                        var offset = 0
                        while (offset < size) {
                            val count = input.read(bytes, offset, size - offset)
                            check(count > 0)
                            offset += count
                        }
                        val response = reply(Request(first[0], first[1], headers, bytes.toString(Charsets.UTF_8)))
                        val responseBody = response.body.toByteArray(Charsets.UTF_8)
                        val responseHeaders = linkedMapOf("Connection" to "close", "Content-Type" to "application/json; charset=utf-8")
                        if (!response.omitLength) responseHeaders["Content-Length"] = responseBody.size.toString()
                        responseHeaders.putAll(response.headers)
                        val head = "HTTP/1.1 ${response.status} Fixture\r\n" + responseHeaders.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "\r\n"
                        try {
                            connection.getOutputStream().apply { write(head.toByteArray(Charsets.US_ASCII)); write(responseBody); flush() }
                        } catch (_: SocketException) { /* size-limit cases deliberately close before the fixture finishes */ }
                    }
                } catch (failure: Throwable) {
                    if (running) error.compareAndSet(null, failure)
                }
            }
        }.also { it.isDaemon = true; it.start() }

        val base get() = "http://127.0.0.1:${socket.localPort}"
        fun client(token: String = "") = StickBackendClient(base, user, token, allowLoopbackHttp = true)
        fun updateSource(channel: String) = AppUpdateSource("$base/app/$channel/", allowLoopbackHttp = true)
        override fun close() {
            running = false
            socket.close()
            thread.join(3000)
            error.get()?.let { throw AssertionError("Local HTTP fixture failed", it) }
        }
    }

    private fun line(input: BufferedInputStream): String {
        val bytes = ArrayList<Byte>()
        while (true) {
            val value = input.read()
            check(value >= 0 && bytes.size < 16384)
            if (value == 10) break
            bytes.add(value.toByte())
        }
        return bytes.toByteArray().toString(Charsets.US_ASCII).removeSuffix("\r")
    }
}
