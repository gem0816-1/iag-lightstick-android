package com.iag.lightstick

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ResolveDocumentsTest {
    @get:Rule val folder = TemporaryFolder()
    private fun raw() = javaClass.getResourceAsStream("/resolve/three-cues.json")!!.bufferedReader().use { it.readText() }

    @Test fun originalCueJsonAndBomSurviveImportReloadExport() {
        val store = ArrangementStorage(folder.root)
        val original = "\uFEFF" + raw()
        val first = store.importJson(original)
        assertNotNull(first.resolve)
        assertNull(first.rrnn)
        assertEquals(original, store.rawJson(first.id))
        val loaded = store.list().single()
        assertFalse(launchArrangementVideo(loaded.arrangement.videoUrl) { fail("Standalone cue has no video") })
        assertEquals(108000L, loaded.resolve!!.startFrame)
        assertEquals(30L, loaded.resolve.numerator)
        assertEquals(ResolveLightState("breathing", "#AA55FF", 5), loaded.resolve.sample(5000).state)
    }

    @Test fun linkedCloudProjectReloadsOpensVideoAndSharesStrictCueJson() {
        val directory = folder.newFolder("projects")
        val id = UUID.randomUUID().toString()
        val original = raw()
        val url = "https://video.example.test/show?p=2&label=%40#t=30"
        val store = ArrangementStorage(directory)
        val downloaded = store.saveCloudDownload(id, CloudArrangementDownload(original, url))
        val reopened = ArrangementStorage(directory)
        val loaded = reopened.list().single()
        assertEquals(id, loaded.id)
        assertEquals(url, downloaded.arrangement.videoUrl)
        assertEquals(url, loaded.arrangement.videoUrl)
        val launched = mutableListOf<String>()
        assertTrue(launchArrangementVideo(loaded.arrangement.videoUrl) { launched.add(it) })
        assertEquals(listOf(url), launched)
        assertEquals(downloaded.resolve?.cues, loaded.resolve?.cues)
        val exported = ArrangementShareFiles.prepare(folder.newFolder("shared"), loaded, reopened.rawJson(id))
        assertTrue(exported.name.endsWith(".iagcue.json"))
        assertEquals(original, exported.readText())
        assertThrows(IllegalStateException::class.java) {
            reopened.importJson(JSONObject(original).put("video_url", url).toString())
        }

        val revision = JSONObject(original).put("timeline_name", "replacement").toString()
        val replacementUrl = "https://video.example.test/replacement"
        assertThrows(IllegalStateException::class.java) {
            reopened.saveCloudDownload(id, CloudArrangementDownload("{broken", replacementUrl))
        }
        assertEquals(url, ArrangementStorage(directory).list().single().arrangement.videoUrl)
        assertEquals(original, reopened.rawJson(id))
        reopened.saveCloudDownload(id, CloudArrangementDownload(revision, replacementUrl))
        val updated = ArrangementStorage(directory).list().single()
        assertEquals("replacement", updated.arrangement.name)
        assertEquals(replacementUrl, updated.arrangement.videoUrl)
        assertEquals(revision, reopened.rawJson(id))
        reopened.delete(id)
        assertTrue(reopened.list().isEmpty())
    }

    @Test fun onlineLibrarySyncCannotOverwriteALinkedCloudProject() {
        val store = ArrangementStorage(folder.root)
        val id = UUID.randomUUID().toString()
        val url = "https://video.example.test/show"
        val downloaded = store.saveCloudDownload(id, CloudArrangementDownload(raw(), url))
        val libraryEntry = store.upsertRaw(downloaded.arrangement.toJson())
        assertNotEquals(id, libraryEntry.id)
        assertNotNull(store.list().single { it.id == id }.resolve)
        assertEquals(raw(), store.rawJson(id))
    }

    @Test fun newImportsAreCopiesAndInvalidImportsLeaveExistingFilesAlone() {
        val store = ArrangementStorage(folder.root)
        val original = raw()
        val a = store.importJson(original)
        val b = store.importJson(original)
        assertNotEquals(a.id, b.id)
        assertThrows(IllegalStateException::class.java) { store.importJson(JSONObject(original).put("fps", 0).toString()) }
        assertEquals(2, store.list().size)
        assertEquals(original, store.rawJson(a.id))
    }

    @Test fun restoredShareRequestDoesNotDuplicateOrOverwriteItsFirstImport() {
        val store = ArrangementStorage(folder.root)
        val id = UUID.randomUUID().toString()
        val first = store.importJson(raw(), id)
        val retry = store.importJson(JSONObject(raw()).put("timeline_name", "Changed outside").toString(), id)
        assertEquals(first.id, retry.id)
        assertEquals(first.arrangement.name, retry.arrangement.name)
        assertEquals(1, store.list().size)
        assertEquals(raw(), store.rawJson(id))
        assertThrows(IllegalArgumentException::class.java) { store.importJson(raw(), "../../escape") }
    }

    @Test fun sharingWritesAnOriginalPrivateCopyWithThePortableCueExtension() {
        val store = ArrangementStorage(folder.newFolder("projects"))
        val original = "\uFEFF" + raw()
        val entry = store.importJson(original)
        val cache = folder.newFolder("shared")
        val shared = ArrangementShareFiles.prepare(cache, entry, store.rawJson(entry.id))
        assertTrue(shared.canonicalPath.startsWith(cache.canonicalPath + File.separator))
        assertTrue(shared.name.endsWith(".iagcue.json"))
        assertArrayEquals(original.toByteArray(Charsets.UTF_8), shared.readBytes())
        val second = ArrangementShareFiles.prepare(cache, entry, original)
        assertNotEquals(shared, second)
        assertEquals(original, shared.readText(Charsets.UTF_8))
        assertEquals(original, store.rawJson(entry.id))
    }

    @Test fun userTitlesCannotEscapeTheSharingDirectory() {
        val store = ArrangementStorage(folder.newFolder("projects"))
        val hostile = JSONObject(raw()).put("timeline_name", "../../bad/\nshow\\:*?<>|")
        val entry = store.importJson(hostile.toString())
        val name = ArrangementShareFiles.fileName(entry)
        assertFalse(name.contains('/'))
        assertFalse(name.contains('\\'))
        assertFalse(name.contains('\n'))
        val cache = folder.newFolder("shared")
        val shared = ArrangementShareFiles.prepare(cache, entry, hostile.toString())
        assertTrue(shared.canonicalPath.startsWith(cache.canonicalPath + File.separator))
    }

    @Test fun singleCueLibraryEntryUsesTheSameDecoderAndKeepsItsRawDocument() {
        val prepared = LibrarySync.prepare(raw())
        assertEquals(1, prepared.entries.size)
        assertEquals("IAG native timeline example", prepared.entries.single().project.name)
        assertEquals(JSONObject(raw()).toString(), prepared.entries.single().raw)
    }

    @Test fun longEmojiTitlesRemainValidUtf8FileNames() {
        val store = ArrangementStorage(folder.newFolder("projects"))
        val entry = store.importJson(JSONObject(raw()).put("timeline_name", "灯" + "🌈".repeat(40)).toString())
        val name = ArrangementShareFiles.fileName(entry)
        assertEquals(name, name.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8))
        assertTrue(name.toByteArray(Charsets.UTF_8).size < 255)
    }
}
