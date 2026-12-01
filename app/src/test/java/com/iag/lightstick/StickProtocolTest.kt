package com.iag.lightstick

import org.junit.Assert.*
import org.junit.Test

class StickProtocolTest {
    @Test fun suppliedFirmwareVectorsAreExactIncludingLeadingZeroChecksums() {
        val vectors = listOf(
            StickProtocol.color(StickProtocol.CONNECT_COLOR) to "5A A5 04 00 01 FF 8C 00 8F",
            StickProtocol.color(StickProtocol.BIND_COLOR) to "5A A5 04 00 01 E0 03 8B 72",
            StickProtocol.color("#FF0000", 50) to "5A A5 04 00 01 80 00 00 84",
            StickProtocol.flash("#FF0000", 5) to "5A A5 05 00 03 FF 00 00 05 0B",
            StickProtocol.breathe("#0000FF", 10) to "5A A5 05 00 04 00 00 FF 0A 11",
            StickProtocol.areaCode(7) to "5A A5 02 00 02 07 0A",
        )
        for ((actual, expected) in vectors) {
            assertEquals(expected, StickProtocol.hex(actual))
            assertTrue(StickProtocol.validateFrame(actual))
        }
    }

    @Test fun lengthUsesTwoLittleEndianBytesAndChecksumIncludesHeaderAndLength() {
        val payload = ByteArray(260) { 0xFF.toByte() }
        val frame = StickProtocol.buildFrame(0x01, payload)
        assertEquals(0x05, frame[2].toInt() and 0xFF)
        assertEquals(0x01, frame[3].toInt() and 0xFF)
        assertEquals(266, frame.size)
        assertEquals((0x5A + 0xA5 + 0x05 + 0x01 + 0x01 + 260 * 0xFF) and 0xFF, frame.last().toInt() and 0xFF)
        assertTrue(StickProtocol.validateFrame(frame))
    }

    @Test fun shortColorsExpandAndBrightnessRoundsHalfUpWithoutSeparateCommand() {
        assertEquals("#AABBCC", StickProtocol.normalizeColor("#aBc"))
        assertEquals("#800000", StickProtocol.scaleColor("#F00", 50))
        assertEquals("#010102", StickProtocol.scaleColor("010203", 50))
        assertEquals("#4D0000", StickProtocol.scaleColor("#FF0000", 30))
        assertEquals("5A A5 04 00 01 00 00 00 04", StickProtocol.hex(StickProtocol.color("#FFF", 0)))
    }

    @Test fun invalidColorAndBrightnessNeverProduceAFrame() {
        for (bad in listOf("", "#12", "#1234", "#GG0000", "#00000000", " #FF0000", "#FF0000 ", "##FFF")) {
            assertThrows(IllegalArgumentException::class.java) { StickProtocol.color(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { StickProtocol.color("#FFF", -1) }
        assertThrows(IllegalArgumentException::class.java) { StickProtocol.color("#FFF", 101) }
    }

    @Test fun speedAndAreaBytesUseLowEightBitsIncludingZeroRatherThanClamping() {
        assertEquals("5A A5 05 00 03 FF 00 00 00 06", StickProtocol.hex(StickProtocol.flash("#F00", 256)))
        assertEquals(0xFF, StickProtocol.breathe("#00F", -1)[8].toInt() and 0xFF)
        assertArrayEquals(StickProtocol.areaCode(7), StickProtocol.areaCode(263))
        assertArrayEquals(StickProtocol.areaCode(255), StickProtocol.areaCode(-1))
    }

    @Test fun renameIsExplicitlyGatedAndLengthCountsUtf8BytesPlusTwoCommandBytes() {
        assertThrows(IllegalStateException::class.java) { StickProtocol.name("灯") }
        val frame = StickProtocol.name("灯", allowUnverified = true)
        assertEquals(5, frame[2].toInt() and 0xFF)
        assertEquals(0x10, frame[4].toInt() and 0xFF)
        assertEquals(0x1C, frame[5].toInt() and 0xFF)
        assertArrayEquals("灯".toByteArray(Charsets.UTF_8), frame.copyOfRange(6, frame.lastIndex))
        assertTrue(StickProtocol.validateFrame(frame))
        assertThrows(IllegalArgumentException::class.java) { StickProtocol.name(" ", allowUnverified = true) }
        assertThrows(IllegalArgumentException::class.java) { StickProtocol.name("a\u0000b", allowUnverified = true) }
    }

    @Test fun oversizedFramesBadCommandsTruncationAndChangedChecksumAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { StickProtocol.buildFrame(-1) }
        assertThrows(IllegalArgumentException::class.java) { StickProtocol.buildFrame(256) }
        assertThrows(IllegalArgumentException::class.java) { StickProtocol.buildFrame(1, ByteArray(65535)) }
        val maximum = StickProtocol.buildFrame(1, ByteArray(65534))
        assertTrue(StickProtocol.validateFrame(maximum))
        val good = StickProtocol.color("#FFF")
        assertFalse(StickProtocol.validateFrame(good.copyOf(good.size - 1)))
        assertFalse(StickProtocol.validateFrame(good.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }))
        assertFalse(StickProtocol.validateFrame(byteArrayOf()))
    }
}
