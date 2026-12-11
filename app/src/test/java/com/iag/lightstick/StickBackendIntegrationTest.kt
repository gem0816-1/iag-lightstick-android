package com.iag.lightstick

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Actual Kotlin client -> Python service -> temporary SQLite. No Android/BLE or real account. */
class StickBackendIntegrationTest {
    @Test fun ownBackendAndFirmwareQueueCompleteTheBindingAndRawNotificationContract() {
        val backend = findBackend()
        val temporary = Files.createTempDirectory("iag-backend-integration-").toRealPath()
        val owner = "android-integration-fixture"
        val secret = "fixture-" + UUID.randomUUID()
        val startup = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "iag-python-fixture-startup").apply { isDaemon = true } }
        var process: Process? = null
        try {
            val python = System.getenv("IAG_TEST_PYTHON")?.takeIf { it.isNotBlank() } ?: "python"
            // Windows ProcessBuilder can strip embedded quotes from a multiline -c argument.
            // Keep the fixture in this test, but execute its exact UTF-8 bytes from an owned file.
            val script = temporary.resolve("fixture.py")
            Files.write(script, PYTHON_FIXTURE.toByteArray(Charsets.UTF_8))
            val stderr = temporary.resolve("python-stderr.txt")
            val builder = ProcessBuilder(python, "-u", script.toString(), backend.toString(),
                temporary.resolve("fixture.sqlite3").toString())
            builder.environment()["IAG_FIXTURE_OPEN_ID"] = owner
            builder.environment()["IAG_FIXTURE_SECRET"] = secret
            builder.environment()["PYTHONUTF8"] = "1"
            builder.redirectError(stderr.toFile())
            val active = try { builder.start() } catch (_: Exception) {
                throw AssertionError("Python 后端集成 fixture 无法启动；请设置 IAG_TEST_PYTHON 为 Python 3.10+ 可执行文件")
            }
            process = active
            val ready = startup.submit(Callable {
                val line = active.inputStream.bufferedReader(Charsets.UTF_8).readLine()
                    ?: throw AssertionError("Python 后端 fixture 在报告端口前退出")
                check(line.startsWith("IAG_TEST_PORT:")) { "Python 后端 fixture 未返回预期就绪标记" }
                line.substringAfter(':').toInt().also { check(it in 1..65535) }
            })
            val port = try { ready.get(15, TimeUnit.SECONDS) } catch (failure: Exception) {
                val cause = failure.cause ?: failure
                val stage = if (failure is TimeoutException) "Python 后端 fixture 未在 15 秒内就绪"
                    else "Python 后端 fixture 在就绪前失败"
                val exit = if (active.isAlive) "still-running" else active.exitValue().toString()
                val errorText = if (Files.isRegularFile(stderr)) Files.newInputStream(stderr).use { input ->
                    val buffer = ByteArray(8192)
                    val count = input.read(buffer)
                    if (count < 0) "" else String(buffer, 0, count, Charsets.UTF_8)
                } else ""
                val diagnostic = "$stage; exit=$exit; cause=${cause.javaClass.simpleName}: ${cause.message.orEmpty()}; stderr=$errorText"
                    .replace(secret, "<redacted>")
                // XML keeps this sanitized diagnostic after finally removes the private fixture.
                throw AssertionError(diagnostic)
            }
            val client = StickBackendClient("http://127.0.0.1:$port", owner, allowLoopbackHttp = true)
            val session = client.login(secret)
            assertEquals(owner, session.openId)
            assertTrue(session.token.length >= 16)
            assertTrue(session.expiresAt > System.currentTimeMillis() / 1000L)
            assertFalse(session.toString().contains(session.token))

            verifyCloudDownload(client, port, owner, secret, temporary)

            val presets = client.presets()
            assertEquals(5, presets.size)
            assertEquals(StickColorType.entries.toSet(), presets.map { it.colorType }.toSet())
            assertEquals(500, presets.single { it.colorType == StickColorType.RAINBOW }.interval)

            // Six raw payload bytes are skipped. The eight-byte tail is kept in full, not truncated
            // to a six-byte Bluetooth address and never replaced with the platform connection ID.
            val prefix = byteArrayOf(1, 2, 3, 4, 5, 6)
            val advertisedTail = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(),
                0xEE.toByte(), 0xFF.toByte(), 0x07, 0x08)
            val advertisement = StickAdvertisement.parse("android-system-connect-id", "EMB_fixture-stick",
                prefix + advertisedTail, -42) ?: throw AssertionError("合成广播应可解析")
            assertEquals("fixture-stick", advertisement.displayName)
            assertEquals("AABBCCDDEEFF0708", advertisement.mac)
            val candidate = StickCandidate(advertisement.deviceId, advertisement.displayName, advertisement.rssi,
                true, advertisement.mac, advertisement.advertisementHex)
            val stickId = client.bind(candidate, "fixture-back-code", "1", "2")
            val saved = client.get("/api/index/stickInfo", mapOf("id" to stickId.toString()))
            assertEquals("android-system-connect-id", saved.getString("device_id"))
            assertEquals("AABBCCDDEEFF0708", saved.getString("mac"))
            assertEquals("1", saved.getString("row"))
            assertEquals("2", saved.getString("site"))

            val submitted = mutableListOf<ByteArray>()
            val writes = StickWriteQueue(write = { frame -> submitted.add(frame.copyOf()); true },
                onFailure = { fail("合成成功写回调不应触发队列失败") })
            writes.openSession()
            val missing = assertThrows(StickBackendException::class.java) { client.area("unconfigured", "1", "2", stickId) }
            assertEquals(404, missing.httpStatus)
            assertTrue(submitted.isEmpty())
            val area = client.area("A", "1", "2", stickId)
            assertEquals(7, area)
            assertTrue(writes.offer(StickProtocol.areaCode(area)))
            assertTrue(writes.offer(StickProtocol.color(StickProtocol.BIND_COLOR)))
            assertEquals(listOf("5A A5 02 00 02 07 0A"), submitted.map(StickProtocol::hex))
            assertTrue(writes.awaitingSuccess)
            writes.complete(true)
            assertEquals(listOf("5A A5 02 00 02 07 0A", "5A A5 04 00 01 E0 03 8B 72"), submitted.map(StickProtocol::hex))
            writes.complete(true)
            assertFalse(writes.awaitingSuccess)
            assertEquals(0, writes.queuedCount)

            for (frame in submitted) {
                client.recordFrame("tx", continuousHex(frame), advertisement.deviceId, JSONObject().put("fixture", true))
            }
            val rawNotification = byteArrayOf(0x5A, 0xA5.toByte(), 0, 1, 2, 3, 4, 5, 0xE1.toByte(), 0xFF.toByte())
            client.recordFrame("rx", continuousHex(rawNotification), advertisement.deviceId,
                JSONObject().put("fixture_unknown_field", "kept-unchanged").put("notification_meaning", JSONObject.NULL))
            val logs = client.get("/api/index/getLogs").getJSONArray("logs")
            assertEquals(3, logs.length())
            val received = logs.getJSONObject(0)
            assertEquals("rx", received.getString("direction"))
            assertEquals(continuousHex(rawNotification), received.getString("raw_hex"))
            assertEquals(advertisement.deviceId, received.getString("device_id"))
            assertTrue(received.isNull("stick_id"))
            val extensions = received.getJSONObject("extensions")
            assertEquals("kept-unchanged", extensions.getString("fixture_unknown_field"))
            assertEquals(0xE1, extensions.getInt("observed_byte_index_8"))
            assertTrue(extensions.isNull("notification_meaning"))
            assertEquals("5AA5040001E0038B72", logs.getJSONObject(1).getString("raw_hex"))
            assertEquals("5AA5020002070A", logs.getJSONObject(2).getString("raw_hex"))
            client.logout()
            assertEquals(401, assertThrows(StickBackendException::class.java) { client.presets() }.code)
        } finally {
            process?.let { child ->
                child.destroy()
                if (!child.waitFor(5, TimeUnit.SECONDS)) {
                    child.destroyForcibly()
                    check(child.waitFor(5, TimeUnit.SECONDS)) { "Python fixture 未能停止" }
                }
                child.inputStream.close()
                child.outputStream.close()
                child.errorStream.close()
            }
            startup.shutdownNow()
            // Only remove this newly created fixture directory, after the owned process exited.
            val configuredTemp = Paths.get(System.getProperty("java.io.tmpdir")).toRealPath()
            check(temporary.parent.toRealPath() == configuredTemp && temporary.fileName.toString().startsWith("iag-backend-integration-"))
            Files.walk(temporary).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { path -> Files.deleteIfExists(path) } }
        }
    }

    private fun continuousHex(bytes: ByteArray) = StickProtocol.hex(bytes).replace(" ", "")

    private fun verifyCloudDownload(client: StickBackendClient, port: Int, owner: String, secret: String, temporary: Path) {
        assertTrue(client.cloudArrangements().isEmpty())
        val cues = JSONArray()
        repeat(13_000) { index ->
            cues.put(JSONObject().put("start_frame", index * 3).put("end_frame", index * 3 + 1)
                .put("mode", "fast_flash").put("speed", 255).put("brightness", 50).put("color", "#00BFFF"))
        }
        val project = JSONObject().put("version", 1).put("timeline_name", "跨端编排 🌟")
            .put("fps", JSONObject().put("numerator", 60_000).put("denominator", 1001))
            .put("duration_frames", 39_000).put("cues", cues)
        // The backend in this checkout uses the original Cue upload contract.
        val payload = JSONObject().put("openId", owner).put("secret", secret).put("project", project)
            .toString().toByteArray(Charsets.UTF_8)
        assertTrue(payload.size > 1024 * 1024)
        val connection = URI("http://127.0.0.1:$port/api/arrangements/upload").toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            assertEquals(200, connection.responseCode)
            connection.inputStream.use { it.readBytes() }
        } finally { connection.disconnect() }
        val row = client.cloudArrangements().single()
        assertEquals("跨端编排 🌟", row.name)
        val download = client.downloadCloudArrangement(row.id)
        assertNull(download.videoUrl)
        assertFalse(JSONObject(download.projectJson).has("video_url"))
        val storage = ArrangementStorage(temporary.resolve("downloaded").toFile())
        val imported = storage.saveCloudDownload(row.id, download)
        val resolve = checkNotNull(imported.resolve)
        val expected = ResolveCueSheet.fromJson(project.toString())
        assertEquals(13_000, resolve.cues.size)
        assertEquals(expected.name, resolve.name)
        assertEquals(expected.durationMs, resolve.durationMs)
        assertTrue(expected.cues == resolve.cues)
        assertEquals(255, resolve.sample(0).state.speed)
        assertEquals(ResolveLightState.BLACK, resolve.sample(20).state)
        assertEquals(imported.id, storage.saveCloudDownload(row.id, download).id)
        val reloaded = ArrangementStorage(temporary.resolve("downloaded").toFile())
        assertEquals("", reloaded.list().single().arrangement.videoUrl)
        assertEquals(download.projectJson, reloaded.rawJson(imported.id))
    }

    private fun findBackend(): Path {
        var directory: Path? = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
        repeat(5) {
            val current = directory ?: return@repeat
            for (candidate in listOf(current.resolve("backend/server.py"), current.resolve("app-android/backend/server.py"))) {
                if (Files.isRegularFile(candidate)) return candidate.toRealPath()
            }
            directory = current.parent
        }
        throw AssertionError("找不到本项目 backend/server.py；集成测试不能跳过")
    }

    companion object {
        private val PYTHON_FIXTURE = """
            import importlib.util
            import os
            from pathlib import Path
            import sys

            sys.dont_write_bytecode = True
            sys.path.insert(0, str(Path(sys.argv[1]).parent))
            spec = importlib.util.spec_from_file_location("iag_android_integration_backend", sys.argv[1])
            module = importlib.util.module_from_spec(spec)
            sys.modules[spec.name] = module
            spec.loader.exec_module(module)
            store = module.Store(sys.argv[2])
            store.initialize()
            store.seed_presets()
            store.create_user(os.environ["IAG_FIXTURE_OPEN_ID"], os.environ["IAG_FIXTURE_SECRET"], "Android test fixture")
            store.set_area("A", "1", "2", 7)
            with module.Server(("127.0.0.1", 0), module.Application(store)) as server:
                print("IAG_TEST_PORT:" + str(server.server_address[1]), flush=True)
                server.serve_forever(poll_interval=0.05)
        """.trimIndent()
    }
}
