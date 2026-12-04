package com.iag.lightstick

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StickEffectsTest {
    private class Clock : StickScheduler {
        data class Task(val due: Long, val action: () -> Unit, var cancelled: Boolean = false)
        var now = 0L
        val tasks = mutableListOf<Task>()
        override fun schedule(delayMs: Long, task: () -> Unit): StickCancellation {
            require(delayMs > 0)
            val pending = Task(now + delayMs, task)
            tasks += pending
            return StickCancellation { pending.cancelled = true }
        }
        fun advance(milliseconds: Long) {
            val target = now + milliseconds
            while (true) {
                val next = tasks.filter { !it.cancelled && it.due <= target }.minByOrNull { it.due } ?: break
                next.cancelled = true
                now = next.due
                next.action()
            }
            now = target
        }
    }
    private class Rig(color: String = "#FF0000", brightness: Int = 100, choice: Int = 0) {
        val clock = Clock()
        val frames = mutableListOf<Pair<Long, String>>()
        var manualOperations = 0
        val effects = StickEffects(clock, { frames += clock.now to StickProtocol.hex(it) }, color, brightness,
            onManualOperation = { manualOperations++ }, chooseIndex = { choice })
    }
    private fun preset(type: StickColorType, color: String = "#0000FF", interval: Int? = null, value: String? = null) =
        StickPreset(type.name, color, type, interval, value)

    @Test fun solidUsesOptionalValueOrCurrentPickerAndSendsOnlyOnce() {
        val rig = Rig(brightness = 50)
        rig.effects.select(preset(StickColorType.SOLID, color = "#FFFFFF"))
        assertEquals(listOf(0L to "5A A5 04 00 01 80 00 00 84"), rig.frames)
        rig.clock.advance(10000)
        assertEquals(1, rig.frames.size)
        rig.effects.select(preset(StickColorType.SOLID, value = "#0F0"))
        assertEquals("5A A5 04 00 01 00 80 00 84", rig.frames.last().second)
        assertEquals("#FF0000", rig.effects.currentColor)
    }

    @Test fun flashAndBreatheAlwaysUsePresetRawColorAndSpeedByte() {
        val rig = Rig(brightness = 0)
        rig.effects.select(preset(StickColorType.FLASH, "#F00", 5))
        rig.effects.select(preset(StickColorType.BREATHE, "#00F", 10))
        assertEquals(listOf("5A A5 05 00 03 FF 00 00 05 0B", "5A A5 05 00 04 00 00 FF 0A 11"), rig.frames.map { it.second })
        rig.clock.advance(10000)
        assertEquals(2, rig.frames.size)
    }

    @Test fun rainbowWaitsForFirst500msAndCyclesSevenExactRawColorsWithoutBrightness() {
        val rig = Rig(brightness = 0)
        rig.effects.select(preset(StickColorType.RAINBOW))
        rig.clock.advance(499)
        assertTrue(rig.frames.isEmpty())
        rig.clock.advance(3501)
        assertEquals((1L..8L).map { it * 500L }, rig.frames.map { it.first })
        assertEquals((StickEffects.RAINBOW_COLORS + "#FF0000").map { StickProtocol.hex(StickProtocol.color(it)) }, rig.frames.map { it.second })
    }

    @Test fun configuredRainbowPeriodIsMillisecondsAndManualColorCancelsEveryFutureTick() {
        val rig = Rig()
        rig.effects.select(preset(StickColorType.RAINBOW, interval = 123))
        val obsolete = rig.clock.tasks.single().action
        rig.clock.advance(246)
        assertEquals(listOf(123L, 246L), rig.frames.map { it.first })
        rig.effects.setColor("#0F0")
        val count = rig.frames.size
        obsolete() // Even an already-dispatched cancelled callback must not resurrect the timer.
        rig.clock.advance(10000)
        assertEquals(count, rig.frames.size)
        assertEquals(StickProtocol.hex(StickProtocol.color("#0F0")), rig.frames.last().second)
    }

    @Test fun colorDragSamplesLatestColorEvery100msAndReleaseAddsOneFinalFrame() {
        val rig = Rig(brightness = 50)
        rig.effects.startColorDrag("#F00")
        rig.clock.advance(99)
        rig.effects.updateColorDrag("#0F0")
        assertTrue(rig.frames.isEmpty())
        rig.clock.advance(1)
        assertEquals(100L to StickProtocol.hex(StickProtocol.color("#0F0", 50)), rig.frames.single())
        rig.effects.updateColorDrag("#00F")
        rig.clock.advance(100)
        rig.effects.endColorDrag("#ABC")
        assertEquals(listOf(100L, 200L, 200L), rig.frames.map { it.first })
        assertEquals(StickProtocol.hex(StickProtocol.color("#ABC", 50)), rig.frames.last().second)
        val count = rig.frames.size
        rig.clock.advance(1000)
        assertEquals(count, rig.frames.size)
        assertFalse(rig.effects.dragging)
    }

    @Test fun repeatedDragUpdatesDoNotCreateExtraTimersAndCancelRainbowImmediately() {
        val rig = Rig()
        rig.effects.select(preset(StickColorType.RAINBOW))
        rig.effects.startColorDrag()
        repeat(50) { rig.effects.updateColorDrag("#00F") }
        assertEquals(1, rig.clock.tasks.count { !it.cancelled })
        rig.clock.advance(100)
        assertEquals(1, rig.frames.size)
        rig.effects.endColorDrag()
        rig.clock.advance(1000)
        assertEquals(2, rig.frames.size)
    }

    @Test fun brightnessSliderSendsNothingUntilReleaseThenOneRoundedSolidFrame() {
        val rig = Rig()
        rig.effects.select(preset(StickColorType.RAINBOW))
        repeat(71) { rig.effects.setBrightness(100 - it, finished = false) }
        rig.clock.advance(1000)
        assertTrue(rig.frames.isEmpty())
        rig.effects.setBrightness(30, finished = true)
        assertEquals(listOf(1000L to "5A A5 04 00 01 4D 00 00 51"), rig.frames)
        assertEquals(30, rig.effects.brightness)
    }

    @Test fun randomSelectsAnotherNonRandomPresetAndExecutesItsOwnTypeOnce() {
        val rig = Rig(brightness = 0, choice = 1)
        val random = preset(StickColorType.RANDOM)
        val all = listOf(random, preset(StickColorType.RANDOM, "#FFF"),
            preset(StickColorType.SOLID), preset(StickColorType.BREATHE, "#00F", 10))
        rig.effects.select(random, all)
        assertEquals(StickColorType.BREATHE, rig.effects.activePreset?.colorType)
        assertEquals(listOf(0L to "5A A5 05 00 04 00 00 FF 0A 11"), rig.frames)
        rig.clock.advance(1000)
        assertEquals(1, rig.frames.size)
    }

    @Test fun randomWithoutAnEligibleOtherItemFailsWithoutRecursionOrFrames() {
        val rig = Rig()
        val random = preset(StickColorType.RANDOM)
        assertThrows(IllegalArgumentException::class.java) { rig.effects.select(random, listOf(random)) }
        assertTrue(rig.frames.isEmpty())
    }

    @Test fun restoreDoesNotSendAndDisconnectMakesAllOldCallbacksInert() {
        val rig = Rig()
        rig.effects.restore("#ABC", 45)
        assertEquals("#AABBCC", rig.effects.currentColor)
        assertEquals(45, rig.effects.brightness)
        assertTrue(rig.frames.isEmpty())
        rig.effects.startColorDrag()
        val preview = rig.clock.tasks.last().action
        rig.effects.disconnect()
        preview()
        rig.clock.advance(1000)
        assertTrue(rig.frames.isEmpty())
        rig.effects.select(preset(StickColorType.RAINBOW))
        val rainbow = rig.clock.tasks.last().action
        rig.effects.disconnect()
        rainbow()
        rig.clock.advance(1000)
        assertTrue(rig.frames.isEmpty())
    }

    @Test fun invalidManualInputNeverEnqueuesAFrame() {
        val rig = Rig()
        assertThrows(IllegalArgumentException::class.java) { rig.effects.setColor("wat") }
        assertThrows(IllegalArgumentException::class.java) { rig.effects.startColorDrag("#12345") }
        assertThrows(IllegalArgumentException::class.java) { rig.effects.setBrightness(101) }
        assertTrue(rig.frames.isEmpty())
    }

    @Test fun responseCodecSupportsOptionalValueAndDefaultRainbowInterval() {
        val response = """{"code":200,"data":{"colors":[{"name":"固定绿","color":"#000000","color_type":4,"interval":0,"value":"#0f0","id":4},{"name":"彩环","color":"#f00","color_type":5}]}}"""
        val values = StickPreset.parseResponse(response)
        assertEquals(2, values.size)
        assertEquals(StickColorType.SOLID, values[0].colorType)
        assertEquals("#00FF00", values[0].value)
        assertEquals("4", values[0].id)
        assertNull(values[1].interval)
        assertEquals(values[0], StickPreset.fromJson(values[0].toJson()))
        assertThrows(IllegalArgumentException::class.java) { StickPreset.parseResponse("""{"code":401,"message":"denied"}""") }
    }

    @Test fun badServerTypesAndUnsafeRainbowIntervalsAreRejectedBeforeExecution() {
        fun item(type: String, interval: String = "0") = JSONObject("""{"name":"test","color":"#fff","color_type":$type,"interval":$interval}""")
        assertThrows(IllegalStateException::class.java) { StickPreset.fromJson(item("6")) }
        assertThrows(IllegalStateException::class.java) { StickPreset.fromJson(item("\"1\"")) }
        assertThrows(IllegalArgumentException::class.java) { StickPreset.fromJson(item("1.5")) }
        assertThrows(IllegalArgumentException::class.java) { StickPreset.fromJson(item("5", "0")) }
        assertThrows(IllegalArgumentException::class.java) { StickPreset.fromJson(item("5", "-1")) }
        assertThrows(IllegalArgumentException::class.java) { StickPreset.fromJson(item("1", "2147483648")) }
    }

    @Test fun pickedColorPreservesFlashBreatheAndTheResolvedRandomPreset() {
        val rig = Rig()
        val flash = preset(StickColorType.FLASH, "#F00", 19)
        val breathe = preset(StickColorType.BREATHE, "#0F0", 7)
        val random = preset(StickColorType.RANDOM)
        rig.effects.select(flash, wheelColor = "#ABC")
        rig.effects.select(breathe, wheelColor = "#123456")
        rig.effects.select(random, listOf(random, flash), wheelColor = "#00F")
        assertEquals(listOf(
            StickProtocol.hex(StickProtocol.flash("#ABC", 19)),
            StickProtocol.hex(StickProtocol.breathe("#123456", 7)),
            StickProtocol.hex(StickProtocol.flash("#00F", 19)),
        ), rig.frames.map { it.second })
        assertEquals(StickColorType.FLASH, rig.effects.activePreset?.colorType)
    }

    @Test fun pickedRainbowColorShowsImmediatelyAndRetainsThePaletteCycle() {
        val rig = Rig()
        val rainbow = preset(StickColorType.RAINBOW, interval = 150)
        rig.effects.select(rainbow)
        rig.clock.advance(75)
        rig.effects.select(rainbow, wheelColor = "#123")
        assertEquals(75L to StickProtocol.hex(StickProtocol.color("#123")), rig.frames.single())
        rig.clock.advance(7 * 150L)
        assertEquals(8, rig.frames.size)
        val actual = rig.frames.map { it.second }
        assertEquals(7, actual.take(7).toSet().size)
        assertEquals(actual.first(), actual.last())
        assertEquals(StickColorType.RAINBOW, rig.effects.activePreset?.colorType)
    }

    @Test fun pickedSolidColorOverridesPresetValueAndUsesCurrentBrightness() {
        val rig = Rig(brightness = 50)
        rig.effects.select(preset(StickColorType.SOLID, value = "#0F0"), wheelColor = "#00F")
        assertEquals(StickProtocol.hex(StickProtocol.color("#00F", 50)), rig.frames.single().second)
    }
}
