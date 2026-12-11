package com.iag.lightstick

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.UUID

data class StickCandidate(val address: String, val name: String, val rssi: Int, val isKnownIag: Boolean,
    val advertisedMac: String = "", val advertisementHex: String = "")

/** Firmware bytes are built by StickProtocol; the UI never assembles a BLE frame. */
class LightStickController(context: Context, private val log: (String) -> Unit,
    private val onStateChanged: (State, String) -> Unit,
    private val onDevicesChanged: (List<StickCandidate>) -> Unit,
    private val onFrame: (String, ByteArray) -> Unit = { _, _ -> },
    private val allowUnverifiedRename: Boolean = false) {
    companion object {
        const val TARGET_NAME = StickConnectionPolicy.DEVICE_NAME_PREFIX
        val SERVICE_UUID: UUID = UUID.fromString(StickConnectionPolicy.SERVICE_UUID)
        val CHAR_UUID: UUID = UUID.fromString(StickConnectionPolicy.WRITE_UUID)
        val NOTIFY_UUID: UUID = UUID.fromString(StickConnectionPolicy.NOTIFY_UUID)
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val WRITE_TIMEOUT_MS = 6000L
    }
    enum class State { IDLE, SCANNING, CONNECTING, CONNECTED, DISCONNECTED }
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private val discovered = StickDiscoveryCatalog()
    private val reconnectBudget = StickReconnectBudget()
    private var gatt: BluetoothGatt? = null
    private var controlChar: BluetoothGattCharacteristic? = null
    private var scanTimeout: Runnable? = null
    private var activeScanCallback: ScanCallback? = null
    private var scanGeneration = 0L
    private var connectTimeout: Runnable? = null
    private var reconnectTask: Runnable? = null
    private var writeTimeout: Runnable? = null
    private var manuallyDisconnected = false
    private var closed = false
    private var legacyUpdatesEnabled = false
    private var shutdownGeneration = 0L
    private var servicesStarted = false
    private var subscriptionStarted = false
    @Volatile var state = State.IDLE
        private set
    @Volatile var currentColor = StickProtocol.CONNECT_COLOR
        private set
    var connectedCandidate: StickCandidate? = null
        private set
    internal val reconnecting get() = reconnectTask != null || state == State.CONNECTING
    private val writes = StickWriteQueue(::writeGatt, { failure -> failConnection(failure) })
    private fun onMain(action: () -> Unit) { if (Looper.myLooper() == handler.looper) action() else handler.post(action) }
    private fun publishState(value: State) {
        if (closed) return
        state = value
        val name = connectedCandidate?.name.orEmpty()
        handler.post { if (!closed) onStateChanged(value, name) }
        log("设备状态：$value")
    }
    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    private fun permitted() = Build.VERSION.SDK_INT < 31 || hasPermission(Manifest.permission.BLUETOOTH_CONNECT)

    @SuppressLint("MissingPermission")
    fun startScan() = onMain {
        if (closed) return@onMain
        val scanPermission = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
            else Manifest.permission.ACCESS_FINE_LOCATION
        if (!permitted() || !hasPermission(scanPermission)) { log("缺少荧光棒搜索权限"); return@onMain }
        val bt = adapter
        if (bt == null || !runCatching { bt.isEnabled }.getOrDefault(false)) {
            log("蓝牙不可用或未开启"); publishState(State.DISCONNECTED); return@onMain
        }
        if (state == State.CONNECTED || state == State.CONNECTING || reconnectTask != null) {
            log("请先断开当前荧光棒再搜索"); return@onMain
        }
        stopScan(); discovered.clear(); onDevicesChanged(emptyList()); publishState(State.SCANNING)
        try {
            val scanner = bt.bluetoothLeScanner ?: error("BLE 扫描器不可用")
            val callback = scanCallback(++scanGeneration)
            activeScanCallback = callback
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            scanTimeout = Runnable {
                stopScan(); if (state == State.SCANNING) publishState(State.IDLE)
                log(if (discovered.devices.isEmpty()) "搜索结束：未发现 EMB_ 荧光棒" else "搜索结束")
            }.also { handler.postDelayed(it, 60_000L) }
        } catch (e: Exception) { stopScan(); log("搜索失败：${e.message}"); publishState(State.DISCONNECTED) }
    }
    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanTimeout?.let(handler::removeCallbacks); scanTimeout = null
        scanGeneration++
        val callback = activeScanCallback; activeScanCallback = null
        if (callback != null) runCatching { adapter?.bluetoothLeScanner?.stopScan(callback) }
    }
    @SuppressLint("MissingPermission")
    private fun scanCallback(generation: Long) = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = onMain {
            if (closed || state != State.SCANNING || generation != scanGeneration) return@onMain
            val record = result.scanRecord
            val device = result.device
            val name = record?.deviceName ?: runCatching { device.name }.getOrNull()
            if (name == null || !name.startsWith(TARGET_NAME)) return@onMain
            // Seat binding requires one unambiguous manufacturer payload, excluding its ID.
            val payload = record?.manufacturerSpecificData?.takeIf { it.size() == 1 }?.valueAt(0)
            discovered.accept(device.address, name, payload, result.rssi)
            onDevicesChanged(discovered.devices.sortedByDescending { it.rssi }.map {
                StickCandidate(it.deviceId, it.displayName, it.rssi, true, it.mac, it.advertisementHex)
            })
        }
        override fun onScanFailed(errorCode: Int) = onMain {
            if (!closed && state == State.SCANNING && generation == scanGeneration) {
                stopScan(); publishState(State.DISCONNECTED); log("BLE 搜索失败，错误码 $errorCode")
            }
        }
    }
    fun connect(candidate: StickCandidate) = onMain {
        if (closed) return@onMain
        reconnectTask?.let(handler::removeCallbacks); reconnectTask = null
        stopScan(); manuallyDisconnected = false; reconnectBudget.reset(); connectedCandidate = candidate; openGatt()
    }
    @SuppressLint("MissingPermission")
    private fun openGatt() {
        closeGatt()
        if (closed || !permitted() || !runCatching { adapter?.isEnabled == true }.getOrDefault(false)) {
            failConnection("蓝牙不可用或权限已撤销"); return
        }
        publishState(State.CONNECTING)
        try {
            val device = adapter!!.getRemoteDevice(connectedCandidate?.address ?: error("没有选择设备"))
            gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK, handler) ?: error("无法创建 GATT 连接")
            connectTimeout = Runnable { if (state == State.CONNECTING) failConnection("连接超时（6000ms）") }
                .also { handler.postDelayed(it, StickConnectionPolicy.CONNECT_TIMEOUT_MS) }
        } catch (e: Exception) { failConnection("连接失败：${e.message}") }
    }
    private fun failConnection(message: String) {
        if (closed) return
        log(message); closeGatt(); publishState(State.DISCONNECTED)
        if (manuallyDisconnected || connectedCandidate == null || reconnectTask != null) return
        val delay = reconnectBudget.nextDelayMs()
        if (delay == null) { log("设备重连失败"); return }
        log("3 秒后重连（${reconnectBudget.attempts}/2）")
        reconnectTask = Runnable {
            reconnectTask = null
            if (!closed && !manuallyDisconnected && state == State.DISCONNECTED) openGatt()
        }.also { handler.postDelayed(it, delay) }
    }
    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = onMain {
            if (g !== gatt) { runCatching { g.close() }; return@onMain }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (state != State.CONNECTING || servicesStarted) return@onMain
                servicesStarted = true
                if (!g.discoverServices()) failConnection("无法发现 GATT 服务")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("BLE 连接中断（status=$status）")
            }
        }
        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = onMain {
            if (g !== gatt || state != State.CONNECTING || subscriptionStarted) return@onMain
            subscriptionStarted = true
            if (status != BluetoothGatt.GATT_SUCCESS) { failConnection("GATT 服务发现失败：$status"); return@onMain }
            val service = g.getService(SERVICE_UUID)
            controlChar = service?.getCharacteristic(CHAR_UUID)
            val notify = service?.getCharacteristic(NOTIFY_UUID)
            if (controlChar == null || notify == null) { failConnection("缺少 ED00/ED01/ED02"); return@onMain }
            try {
                check(g.setCharacteristicNotification(notify, true)) { "无法订阅 ED02" }
                val descriptor = notify.getDescriptor(CCCD_UUID) ?: error("ED02 缺少 CCCD")
                val value = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                val accepted = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
                else {
                    descriptor.value = value
                    @Suppress("DEPRECATION") val result = g.writeDescriptor(descriptor)
                    result
                }
                check(accepted) { "ED02 CCCD 写入未受理" }
            } catch (e: Exception) { failConnection("通知订阅失败：${e.message}") }
        }
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = onMain {
            if (g !== gatt || descriptor.uuid != CCCD_UUID || state != State.CONNECTING) return@onMain
            if (status != BluetoothGatt.GATT_SUCCESS) { failConnection("ED02 订阅失败：$status"); return@onMain }
            connectTimeout?.let(handler::removeCallbacks); connectTimeout = null
            writes.openSession(); state = State.CONNECTED
            currentColor = StickProtocol.CONNECT_COLOR
            enqueue(StickProtocol.color(StickProtocol.CONNECT_COLOR)) { reconnectBudget.reset() }
            if (g === gatt && writes.ready && state == State.CONNECTED) publishState(State.CONNECTED)
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = onMain {
            if (g !== gatt || characteristic.uuid != CHAR_UUID || !writes.awaitingSuccess) return@onMain
            writeTimeout?.let(handler::removeCallbacks); writeTimeout = null
            writes.complete(status == BluetoothGatt.GATT_SUCCESS)
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            received(g, characteristic, value.copyOf())
        }
        @Deprecated("Legacy callback for API 26-32")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") val bytes = characteristic.value?.copyOf() ?: return
            received(g, characteristic, bytes)
        }
    }
    private fun received(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, bytes: ByteArray) = onMain {
        if (g === gatt && characteristic.uuid == NOTIFY_UUID && !closed) {
            log("RX ${StickProtocol.hex(bytes)}"); onFrame("rx", bytes.copyOf())
        }
    }
    private fun enqueue(frame: ByteArray, complete: (() -> Unit)? = null) = onMain {
        shutdownGeneration++
        queueFrame(frame, complete)
    }
    private fun queueFrame(frame: ByteArray, complete: (() -> Unit)? = null) {
        require(StickProtocol.validateFrame(frame)) { "协议帧校验失败" }
        if (closed || state != State.CONNECTED || !writes.ready) return
        writes.offer(frame, complete)
    }
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeGatt(frame: ByteArray): Boolean {
        val g = gatt ?: return false
        val ch = controlChar ?: return false
        val type = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val accepted = try {
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(ch, frame, type) == BluetoothStatusCodes.SUCCESS
            else {
                ch.value = frame
                ch.writeType = type
                @Suppress("DEPRECATION") val result = g.writeCharacteristic(ch)
                result
            }
        } catch (_: Exception) { false }
        if (accepted) {
            log("TX ${StickProtocol.hex(frame)}"); onFrame("tx", frame.copyOf())
            writeTimeout = Runnable { writes.timeout() }.also { handler.postDelayed(it, WRITE_TIMEOUT_MS) }
        }
        return accepted
    }
    fun setColor(hex: String) { currentColor = StickProtocol.normalizeColor(hex); enqueue(StickProtocol.color(hex)) }
    fun setFlash(color: String, frequency: Int) = enqueue(StickProtocol.flash(color, frequency))
    fun setBreathe(color: String, frequency: Int) = enqueue(StickProtocol.breathe(color, frequency))
    fun setAreacode(value: Int) = enqueue(StickProtocol.areaCode(value))
    fun setName(value: String) = enqueue(StickProtocol.name(value, allowUnverifiedRename))
    fun setAreaAndConfirm(value: Int, complete: () -> Unit) = onMain {
        enqueue(StickProtocol.areaCode(value))
        enqueue(StickProtocol.color(StickProtocol.BIND_COLOR), complete)
    }
    // Adapters for the existing local arranger/music feature; static colors have no keepalive timer.
    internal fun setColor(red: Int, green: Int, blue: Int, offByte: Int = 0) {
        if (offByte != 0) legacyUpdatesEnabled = false
        setColor("#%02X%02X%02X".format(red.coerceIn(0, 255), green.coerceIn(0, 255), blue.coerceIn(0, 255)))
    }
    internal fun setColorHex(hex: String) = setColor(hex)
    internal fun sendColorFrame(red: Int, green: Int, blue: Int) = setColor(red, green, blue)
    internal fun sendRawFrame(frame: ByteArray) = enqueue(frame)
    internal fun sendTimelineFrame(frame: ByteArray) = onMain {
        if (!closed && state == State.CONNECTED && writes.ready) {
            shutdownGeneration++
            writes.offerLatestTimeline(frame)
        }
    }
    internal fun cancelTimelineFrames() = onMain { writes.cancelTimeline() }
    internal fun setHardwareEffect(command: Int, hex: String, frequency: Int) {
        legacyUpdatesEnabled = false
        when (command) { 3 -> setFlash(hex, frequency); 4 -> setBreathe(hex, frequency); else -> error("未知灯效命令") }
    }
    internal fun setKeepAlive(enabled: Boolean) { legacyUpdatesEnabled = enabled }
    internal fun updateKeepAliveColor(red: Int, green: Int, blue: Int) { if (legacyUpdatesEnabled) sendColorFrame(red, green, blue) }
    internal fun shutdownOff() = onMain {
        legacyUpdatesEnabled = false
        val generation = ++shutdownGeneration
        val session = gatt
        fun valid() = generation == shutdownGeneration && session === gatt && state == State.CONNECTED
        queueFrame(StageCompile.OFF) { handler.postDelayed({
            if (valid()) queueFrame(StageCompile.BLACK) {
                handler.postDelayed({ if (valid()) queueFrame(StageCompile.OFF) }, 200)
            }
        }, 200) }
    }
    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        shutdownGeneration++
        connectTimeout?.let(handler::removeCallbacks); connectTimeout = null
        writeTimeout?.let(handler::removeCallbacks); writeTimeout = null
        writes.closeSession(); legacyUpdatesEnabled = false; controlChar = null
        servicesStarted = false; subscriptionStarted = false
        val old = gatt; gatt = null
        if (old != null) { runCatching { old.disconnect() }; runCatching { old.close() } }
    }
    fun disconnect() = onMain {
        manuallyDisconnected = true; reconnectTask?.let(handler::removeCallbacks); reconnectTask = null
        stopScan(); closeGatt(); connectedCandidate = null; reconnectBudget.reset(); publishState(State.IDLE)
    }
    fun close() = onMain {
        manuallyDisconnected = true; stopScan(); closeGatt(); closed = true
        handler.removeCallbacksAndMessages(null); reconnectTask = null
    }
}
