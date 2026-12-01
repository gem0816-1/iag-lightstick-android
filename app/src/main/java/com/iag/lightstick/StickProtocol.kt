package com.iag.lightstick

/** Wire contract supplied for the fixed ED00/ED01 firmware. No brightness/CRC command exists. */
object StickProtocol {
    const val CONNECT_COLOR = "#FF8C00"
    const val BIND_COLOR = "#E0038B"

    fun buildFrame(command: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        require(command in 0..255) { "命令字必须在 0..255" }
        return buildFrame(byteArrayOf(command.toByte()), payload)
    }

    fun buildFrame(command: ByteArray, payload: ByteArray): ByteArray {
        require(command.isNotEmpty()) { "命令字不能为空" }
        val length = command.size.toLong() + payload.size.toLong()
        require(length <= 65535L) { "指令内容超过两字节长度字段" }
        val frame = byteArrayOf(0x5A, 0xA5.toByte(), length.toByte(), (length.toInt() ushr 8).toByte()) + command + payload
        return frame + checksum(frame).toByte()
    }

    fun normalizeColor(hex: String): String {
        val input = hex.removePrefix("#")
        val expanded = if (input.length == 3) input.flatMap { listOf(it, it) }.joinToString("") else input
        require(expanded.matches(Regex("^[0-9A-Fa-f]{6}$"))) { "颜色必须为 #RGB 或 #RRGGBB" }
        return "#${expanded.uppercase()}"
    }

    /** Positive components use half-up rounding, matching JavaScript Math.round rather than floor. */
    fun scaleColor(hex: String, brightness: Int): String {
        require(brightness in 0..100) { "亮度必须在 0..100" }
        val color = normalizeColor(hex).drop(1)
        return "#" + color.chunked(2).joinToString("") {
            val component = it.toInt(16)
            val scaled = ((component.toLong() * brightness + 50L) / 100L).toInt().coerceIn(0, 255)
            "%02X".format(scaled)
        }
    }

    fun color(hex: String, brightness: Int = 100): ByteArray =
        buildFrame(0x01, rgb(scaleColor(hex, brightness)))

    fun flash(hex: String, frequency: Int): ByteArray =
        buildFrame(0x03, rgb(normalizeColor(hex)) + (frequency and 0xFF).toByte())

    fun breathe(hex: String, frequency: Int): ByteArray =
        buildFrame(0x04, rgb(normalizeColor(hex)) + (frequency and 0xFF).toByte())

    fun areaCode(value: Int): ByteArray = buildFrame(0x02, byteArrayOf((value and 0xFF).toByte()))

    /** Length is UTF-8 byte count + two command bytes. Firmware acceptance remains unverified. */
    fun name(value: String, allowUnverified: Boolean = false): ByteArray {
        check(allowUnverified) { "改名指令未实机验证，必须显式启用" }
        require(value.isNotBlank() && '\u0000' !in value) { "设备名不能为空或包含 NUL" }
        return buildFrame(byteArrayOf(0x10, 0x1C), value.toByteArray(Charsets.UTF_8))
    }

    fun validateFrame(frame: ByteArray): Boolean {
        if (frame.size < 6 || (frame[0].toInt() and 0xFF) != 0x5A || (frame[1].toInt() and 0xFF) != 0xA5) return false
        val length = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
        return length > 0 && frame.size == length + 5 &&
            checksum(frame.copyOfRange(0, frame.lastIndex)) == (frame.last().toInt() and 0xFF)
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    private fun rgb(hex: String): ByteArray = hex.drop(1).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun checksum(bytes: ByteArray): Int = bytes.fold(0) { sum, byte -> (sum + (byte.toInt() and 0xFF)) and 0xFF }
}
