package com.iag.lightstick

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetiredLibraryDemoTest {
    private val demo = LightingArrangement(
        version = 1,
        name = "I AM GLORIA 广州跨年 · 演示时间轴（重建版）",
        videoUrl = "https://www.bilibili.com/video/BV1otha6wEZc",
        durationMs = 2_000L,
        bpm = 120.0,
        snapMs = 50,
        snapToBeat = false,
        tracks = emptyList(),
        events = emptyList(),
    )

    @Test fun retiredDemoRecognizesTheCatalogAndOlderTitles() {
        assertTrue(LibrarySync.isRetiredDemo(demo))
        assertTrue(LibrarySync.isRetiredDemo(demo.copy(name = "IAMGLORIA广州跨年")))
    }

    @Test fun otherArrangementsUsingTheTitleOrVideoRemainVisible() {
        assertFalse(LibrarySync.isRetiredDemo(demo.copy(name = "我的广州跨年编排")))
        assertFalse(LibrarySync.isRetiredDemo(demo.copy(videoUrl = "https://www.bilibili.com/video/BV1NqHe6aEd9")))
        assertFalse(LibrarySync.isRetiredDemo(demo.copy(videoUrl = "https://example.org/video/BV1otha6wEZc")))
    }

    @get:Rule val root = TemporaryFolder()

    private fun document(project: LightingArrangement) = JSONObject().apply {
        put("version", 1)
        put("name", project.name)
        put("video_url", project.videoUrl)
        put("duration_ms", project.durationMs)
        put("bpm", project.bpm)
        put("snap_ms", 50)
        put("snap_to_beat", false)
        put("tracks", JSONArray().put(JSONObject().apply {
            put("id", "lights")
            put("name", "灯光")
            put("priority", 0)
        }))
        put("events", JSONArray())
    }.toString()

    @Test fun removesTheSavedDemoAndPreservesOtherProjectsForTheSameVideo() {
        val storage = ArrangementStorage(root.root)
        val retired = File(root.root, "d29fe9cc-dbe4-4f06-82ba-99adab1580fd.json")
        retired.writeText(document(demo))
        val personal = storage.importJson(document(demo.copy(name = "我的广州跨年编排")))
        val failures = mutableListOf<ArrangementStorage.ReadFailure>()

        repeat(2) {
            assertEquals(listOf(personal.id), storage.listAndRemoveRetiredDemo(failures::add).map { it.id })
            assertFalse(retired.exists())
        }
        assertTrue(failures.isEmpty())
        assertEquals(document(personal.arrangement), storage.rawJson(personal.id))
    }

    @Test fun aRetiredDemoCannotReplaceAnExistingOfflineProject() {
        val storage = ArrangementStorage(root.root)
        val original = document(demo.copy(name = "我的广州跨年编排"))
        val personal = storage.importJson(original)
        val error = runCatching { storage.importJson(document(demo), personal.id, replaceExisting = true) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("已下架"))
        assertEquals(original, storage.rawJson(personal.id))
    }
}
