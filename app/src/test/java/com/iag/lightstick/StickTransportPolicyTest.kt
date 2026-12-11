package com.iag.lightstick

import org.junit.Assert.*
import org.junit.Test

class StickTransportPolicyTest {
    @Test fun connectionBudgetIs6000msWithTwoRetriesAtExactlyThreeSeconds() {
        assertEquals(6000L, StickConnectionPolicy.CONNECT_TIMEOUT_MS)
        val budget = StickReconnectBudget()
        assertEquals(3000L, budget.nextDelayMs() ?: -1L)
        assertEquals(3000L, budget.nextDelayMs() ?: -1L)
        assertNull(budget.nextDelayMs())
        assertEquals(2, budget.attempts)
        budget.reset()
        assertEquals(3000L, budget.nextDelayMs() ?: -1L)
    }

    @Test fun scanAcceptsOnlyExactEmbPrefixAndAdvertisedTailStartsAtByteSix() {
        val raw = byteArrayOf(0, 1, 2, 3, 4, 5, 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(), 0, 0x80.toByte(), 0xFF.toByte())
        val device = StickAdvertisement.parse("platform-id", "EMB_IAG0001", raw, -47)!!
        assertEquals("IAG0001", device.displayName)
        assertEquals("ABCDEF0080FF", device.mac)
        assertEquals("platform-id", device.deviceId)
        assertEquals(StickProtocol.hex(raw), device.advertisementHex)
        for (name in listOf(null, "IAG0001", "emb_IAG0001", "prefixEMB_IAG0001")) {
            assertNull(StickAdvertisement.parse("id", name, raw, -47))
        }
        assertEquals("", StickAdvertisement.parse("id", "EMB_IAG0001", ByteArray(6), -47)?.mac)
        assertEquals("", StickAdvertisement.parse("id", "EMB_IAG0001", null, -47)?.mac)
    }

    @Test fun advertisedMacRatherThanPlatformIdDeduplicatesRowsAndRefreshesSignal() {
        val catalog = StickDiscoveryCatalog()
        val raw = byteArrayOf(0, 1, 2, 3, 4, 5, 0xAB.toByte(), 0xCD.toByte())
        assertTrue(catalog.accept("old-id", "EMB_A", raw, -60))
        assertFalse(catalog.accept("new-id", "EMB_A", raw, -40))
        assertEquals(1, catalog.devices.size)
        assertEquals("new-id", catalog.devices.single().deviceId)
        assertEquals(-40, catalog.devices.single().rssi)
        assertTrue(catalog.accept("new-id", "EMB_B", raw + 1, -40))
        assertEquals(2, catalog.devices.size)
        catalog.clear()
        assertTrue(catalog.devices.isEmpty())
    }

    @Test fun namedStickWithoutAUsableManufacturerPayloadStillAppearsOnce() {
        // The captured EMB_4745 advertisement had an empty payload. A combined
        // advertisement and scan response had two entries, neither usable for binding.
        val catalog = StickDiscoveryCatalog()
        assertTrue(catalog.accept("scanned-address", "EMB_4745\u0005", byteArrayOf(), -63))
        assertFalse(catalog.accept("scanned-address", "EMB_4745\u0005", null, -62))
        assertFalse(catalog.accept("scanned-address", "EMB_4745\u0005", ByteArray(6), -60))

        val device = catalog.devices.single()
        assertEquals("scanned-address", device.deviceId)
        assertEquals("4745\u0005", device.displayName)
        assertEquals(-60, device.rssi)
        assertEquals("", device.mac)
        assertEquals("", device.advertisementHex)
    }

    @Test fun validPayloadReplacesAddressOnlyRowAndLaterPartialReportsKeepBindingMac() {
        val catalog = StickDiscoveryCatalog()
        val payload = byteArrayOf(0, 1, 2, 3, 4, 5, 0xAB.toByte(), 0xCD.toByte())
        assertTrue(catalog.accept("original-address", "EMB_IAG0001", null, -63))
        assertFalse(catalog.accept("original-address", "EMB_IAG0001", payload, -62))
        assertFalse(catalog.accept("original-address", "EMB_IAG0001", null, -61))
        assertEquals("ABCD", catalog.devices.single().mac)
        assertEquals(-61, catalog.devices.single().rssi)

        assertTrue(catalog.accept("new-address", "EMB_IAG0001", null, -60))
        assertFalse(catalog.accept("new-address", "EMB_IAG0001", payload, -59))
        assertFalse(catalog.accept("original-address", "EMB_IAG0001", null, -58))
        assertEquals("new-address", catalog.devices.single().deviceId)
        assertEquals("ABCD", catalog.devices.single().mac)
        assertEquals(StickProtocol.hex(payload), catalog.devices.single().advertisementHex)
        assertEquals(-59, catalog.devices.single().rssi)
    }

    @Test fun addressOnlyRowsStillRequireEmbPrefixAndDoNotMergeEqualNames() {
        val catalog = StickDiscoveryCatalog()
        assertFalse(catalog.accept("unrelated", "Other device", null, -40))
        assertFalse(catalog.accept("unnamed", null, null, -40))
        assertTrue(catalog.accept("first-address", "EMB_SAME", null, -60))
        assertTrue(catalog.accept("second-address", "EMB_SAME", null, -48))
        assertEquals(setOf("first-address", "second-address"), catalog.devices.map { it.deviceId }.toSet())
        catalog.clear()
        assertTrue(catalog.devices.isEmpty())
    }

    @Test fun notificationRetainsAllBytesAndOnlyExposesUninterpretedNinthByte() {
        val raw = ByteArray(11) { it.toByte() }
        val snapshot = StickNotificationSnapshot.fromRaw(raw, 1234L)
        assertEquals("00 01 02 03 04 05 06 07 08 09 0A", snapshot.rawHex)
        assertEquals(8, snapshot.byteAt8 ?: -1)
        assertEquals(1234L, snapshot.receivedAtMs)
        raw[8] = 99
        assertEquals(8, snapshot.byteAt8 ?: -1)
        assertNull(StickNotificationSnapshot.fromRaw(byteArrayOf(0xFF.toByte()), 0).byteAt8)
        assertEquals("FF", StickNotificationSnapshot.fromRaw(byteArrayOf(0xFF.toByte()), 0).rawHex)
    }

    @Test fun fifoCannotSendSecondFrameUntilFirstSuccessfulCallback() {
        val writes = mutableListOf<String>()
        val queue = StickWriteQueue({ writes += StickProtocol.hex(it); true })
        queue.openSession()
        val first = StickProtocol.color("#F00")
        val second = StickProtocol.areaCode(7)
        queue.offer(first)
        queue.offer(second)
        queue.offer(StickProtocol.color("#0F0"))
        assertEquals(listOf(StickProtocol.hex(first)), writes)
        assertEquals(3, queue.queuedCount)
        queue.complete(true)
        assertEquals(listOf(StickProtocol.hex(first), StickProtocol.hex(second)), writes)
        queue.complete(true)
        queue.complete(true)
        assertEquals(3, writes.size)
        assertEquals(0, queue.queuedCount)
        assertFalse(queue.awaitingSuccess)
    }

    @Test fun failureAndTimeoutAbortQueuedWritesAndNeverRetryConcurrently() {
        for (timeout in listOf(false, true)) {
            val writes = mutableListOf<ByteArray>()
            val failures = mutableListOf<String>()
            val queue = StickWriteQueue({ writes += it; true }, { failures += it })
            queue.openSession()
            queue.offer(StickProtocol.color("#F00"))
            queue.offer(StickProtocol.color("#0F0"))
            if (timeout) queue.timeout() else queue.complete(false)
            queue.complete(true)
            assertFalse(queue.offer(StickProtocol.color("#00F")))
            assertEquals(1, writes.size)
            assertEquals(1, failures.size)
            assertEquals(0, queue.queuedCount)
            assertFalse(queue.ready)
        }
    }

    @Test fun slowGattWritesOnlyTheNewestWaitingCueAfterDiscreteCommands() {
        val sent = mutableListOf<String>()
        var bound = false
        val queue = StickWriteQueue({ sent += StickProtocol.hex(it); true }, capacity = 3)
        val first = StickProtocol.color("#F00")
        val latest = StickProtocol.flash("#0F0", 6)
        val area = StickProtocol.areaCode(7)
        queue.openSession()
        queue.offerLatestTimeline(first)
        queue.offer(area) { bound = true }
        repeat(100) { queue.offerLatestTimeline(StickProtocol.color("#00F")) }
        queue.offerLatestTimeline(latest)
        assertEquals(listOf(StickProtocol.hex(first)), sent)
        assertEquals(3, queue.queuedCount)

        queue.complete(true)
        assertFalse(bound)
        assertEquals(listOf(first, area).map(StickProtocol::hex), sent)
        queue.complete(true)
        assertTrue(bound)
        assertEquals(listOf(first, area, latest).map(StickProtocol::hex), sent)
        queue.complete(true)
        assertFalse(queue.awaitingSuccess)
    }

    @Test fun stoppingPlaybackDropsItsPendingCueAndRetainsManualWrites() {
        val sent = mutableListOf<String>()
        val queue = StickWriteQueue({ sent += StickProtocol.hex(it); true })
        val first = StickProtocol.color("#F00")
        val manual = StickProtocol.color("#000")
        queue.openSession()
        queue.offerLatestTimeline(first)
        queue.offerLatestTimeline(StickProtocol.breathe("#00F", 5))
        queue.cancelTimeline()
        queue.offer(manual)
        queue.complete(true)
        queue.complete(true)
        assertEquals(listOf(first, manual).map(StickProtocol::hex), sent)
    }

    @Test fun immediateGattRejectionAndCapacityOverflowCloseSession() {
        val failures = mutableListOf<String>()
        val rejected = StickWriteQueue({ false }, { failures += it })
        rejected.openSession()
        assertFalse(rejected.offer(StickProtocol.color("#F00")))
        assertFalse(rejected.ready)
        assertEquals(1, failures.size)
        val writes = mutableListOf<ByteArray>()
        val full = StickWriteQueue({ writes += it; true }, capacity = 2)
        full.openSession()
        assertTrue(full.offer(StickProtocol.color("#F00")))
        assertTrue(full.offer(StickProtocol.color("#0F0")))
        assertFalse(full.offer(StickProtocol.color("#00F")))
        assertEquals(1, writes.size)
        assertFalse(full.ready)
    }

    @Test fun inputFramesAreCopiedAndInvalidFramesNeverReachGatt() {
        val writes = mutableListOf<ByteArray>()
        val queue = StickWriteQueue({ writes += it; true })
        assertFalse(queue.offer(StickProtocol.color("#F00")))
        queue.openSession()
        queue.offer(StickProtocol.color("#F00"))
        val frame = StickProtocol.color("#0F0")
        val expected = frame.copyOf()
        queue.offer(frame)
        frame.fill(0)
        queue.complete(true)
        assertArrayEquals(expected, writes.last())
        assertThrows(IllegalArgumentException::class.java) { queue.offer(byteArrayOf(0)) }
        queue.closeSession()
        queue.complete(true)
        assertEquals(2, writes.size)
    }
}
