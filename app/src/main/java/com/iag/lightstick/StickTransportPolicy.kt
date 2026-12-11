package com.iag.lightstick

/** The full connection attempt, including discovering/subscribing the control channel, is bounded. */
object StickConnectionPolicy {
    const val DEVICE_NAME_PREFIX = "EMB_"
    const val CONNECT_TIMEOUT_MS = 6000L
    const val RECONNECT_DELAY_MS = 3000L
    const val MAX_RECONNECT_ATTEMPTS = 2
    const val SERVICE_UUID = "0000ED00-0000-1000-8000-00805F9B34FB"
    const val WRITE_UUID = "0000ED01-0000-1000-8000-00805F9B34FB"
    const val NOTIFY_UUID = "0000ED02-0000-1000-8000-00805F9B34FB"
}

class StickReconnectBudget {
    var attempts: Int = 0
        private set
    fun nextDelayMs(): Long? {
        if (attempts >= StickConnectionPolicy.MAX_RECONNECT_ATTEMPTS) return null
        attempts++
        return StickConnectionPolicy.RECONNECT_DELAY_MS
    }
    fun reset() { attempts = 0 }
}

data class StickAdvertisement(
    val deviceId: String,
    val displayName: String,
    val mac: String,
    val advertisementHex: String,
    val rssi: Int,
) {
    companion object {
        fun parse(deviceId: String, name: String?, advertisement: ByteArray?, rssi: Int): StickAdvertisement? {
            val prefix = StickConnectionPolicy.DEVICE_NAME_PREFIX
            if (name == null || !name.startsWith(prefix)) return null
            val payload = advertisement?.takeIf { it.size > 6 }
            val mac = payload?.let { StickProtocol.hex(it.copyOfRange(6, it.size)).replace(" ", "") }.orEmpty()
            return StickAdvertisement(deviceId, name.removePrefix(prefix), mac, payload?.let(StickProtocol::hex).orEmpty(), rssi)
        }
    }
}

class StickDiscoveryCatalog {
    private val byMac = linkedMapOf<String, StickAdvertisement>()
    private val withoutMacByAddress = linkedMapOf<String, StickAdvertisement>()
    private val knownMacByAddress = mutableMapOf<String, String>()
    val devices: List<StickAdvertisement> get() = byMac.values + withoutMacByAddress.values

    /** Return true when a new row is added. A scan address can be used locally until a binding MAC is observed. */
    fun accept(deviceId: String, name: String?, advertisement: ByteArray?, rssi: Int): Boolean {
        val device = StickAdvertisement.parse(deviceId, name, advertisement, rssi) ?: return false
        if (device.mac.isNotEmpty()) {
            val hadAddressOnlyRow = withoutMacByAddress.remove(deviceId) != null
            knownMacByAddress[deviceId] = device.mac
            return byMac.put(device.mac, device) == null && !hadAddressOnlyRow
        }
        val mac = knownMacByAddress[deviceId] ?: return withoutMacByAddress.put(deviceId, device) == null
        val known = byMac.getValue(mac)
        // A partial report from an earlier address cannot replace the latest complete report.
        if (known.deviceId == deviceId) {
            byMac[mac] = known.copy(displayName = device.displayName, rssi = device.rssi)
        }
        return false
    }

    fun clear() {
        byMac.clear()
        withoutMacByAddress.clear()
        knownMacByAddress.clear()
    }
}

/** byteAt8 is an uninterpreted extension, never a battery level or a verified CRC. */
data class StickNotificationSnapshot(val receivedAtMs: Long, val rawHex: String, val byteAt8: Int?) {
    companion object {
        fun fromRaw(bytes: ByteArray, receivedAtMs: Long): StickNotificationSnapshot =
            StickNotificationSnapshot(receivedAtMs, StickProtocol.hex(bytes), bytes.getOrNull(8)?.toInt()?.and(0xFF))
    }
}

/**
 * One acknowledged GATT write at a time. Discrete commands stay ordered, while only the
 * latest waiting timeline state is useful after the pending write completes.
 */
class StickWriteQueue(
    private val write: (ByteArray) -> Boolean,
    private val onFailure: (String) -> Unit = {},
    private val capacity: Int = 256,
) {
    init { require(capacity > 0) }
    private class Write(val frame: ByteArray, val onSuccess: (() -> Unit)? = null)
    private val queued = ArrayDeque<Write>()
    private var latestTimeline: Write? = null
    private var pending: Write? = null
    var ready: Boolean = false
        private set
    val queuedCount: Int get() = queued.size + (if (pending == null) 0 else 1) +
        (if (latestTimeline == null) 0 else 1)
    val awaitingSuccess: Boolean get() = pending != null

    @Synchronized fun openSession() {
        queued.clear()
        latestTimeline = null
        pending = null
        ready = true
    }

    @Synchronized fun closeSession() {
        ready = false
        queued.clear()
        latestTimeline = null
        pending = null
    }

    fun offer(frame: ByteArray): Boolean = offer(frame, null)

    @Synchronized internal fun offer(frame: ByteArray, onSuccess: (() -> Unit)?): Boolean {
        require(StickProtocol.validateFrame(frame)) { "拒绝发送无效协议帧" }
        if (!ready) return false
        if (queued.size + (if (pending == null) 0 else 1) >= capacity) {
            fail("发送队列已满，控制会话已停止")
            return false
        }
        queued.addLast(Write(frame.copyOf(), onSuccess))
        pump()
        return ready
    }

    @Synchronized internal fun offerLatestTimeline(frame: ByteArray): Boolean {
        require(StickProtocol.validateFrame(frame)) { "拒绝发送无效协议帧" }
        if (!ready) return false
        latestTimeline = Write(frame.copyOf())
        pump()
        return ready
    }

    @Synchronized internal fun cancelTimeline() { latestTimeline = null }

    @Synchronized fun complete(success: Boolean) {
        val finished = pending ?: return
        if (!ready) return
        if (!success) { fail("荧光棒写入失败，控制会话已停止"); return }
        try {
            finished.onSuccess?.invoke()
        } finally {
            if (pending === finished) {
                pending = null
                pump()
            }
        }
    }

    @Synchronized fun timeout() {
        if (ready && pending != null) fail("荧光棒写入回调超时，控制会话已停止")
    }

    private fun pump() {
        if (!ready || pending != null) return
        val next = queued.removeFirstOrNull() ?: latestTimeline?.also { latestTimeline = null } ?: return
        pending = next
        val accepted = try { write(next.frame.copyOf()) } catch (_: Exception) { false }
        if (!accepted && pending === next) fail("GATT 未接受写入，控制会话已停止")
    }

    private fun fail(message: String) {
        closeSession()
        onFailure(message)
    }
}
