package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VfxFileTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun media(uri: String, name: String, seconds: Int) =
        MediaInfo(uri, name, seconds * 1_000_000L, 1920, 1080, hasVideo = true, hasAudio = true)

    /** Two main clips, one graded with an imported LUT, plus music and a precomposed overlay. */
    private fun project(): Project {
        var p = Project.create("Trip", Canvas.PORTRAIT_9_16, 0)
        p = TimelineEditor.insertMedia(p, listOf(media("content://media/7", "Beach", 6), media("content://media/8", "Sunset", 4)), null, ids).first
        val first = p.mainLayer.clips.first().id
        p = TimelineEditor.updateClip(p, first) { it.withGrade(ColorGrade(lutId = LutRef.file("abc"), lutIntensity = 0.8f)) }
        val second = p.mainLayer.clips[1].id
        p = TimelineEditor.updateClip(p, second) { it.withGrade(ColorGrade(lutId = LutRef.builtin(BuiltInLut.entries.first()))) }
        val song = AudioClip("song", "file:///data/user/0/com.vvfx/files/imports/x/Song%20One.mp3", "Song One", 0, 9_000_000)
        p = TimelineEditor.addClip(p, LayerType.AUDIO, song, ids)
        p = TimelineEditor.insertOverlays(p, listOf(media("content://media/9", "Logo", 2)), 1_000_000, ids).first
        val overlay = p.layers.first { it.type == LayerType.VIDEO && !it.isMain }
        val r = Precompose.precompose(p, emptySet(), setOf(overlay.id), "Logo comp", leaveAttributes = false, newId = ids)
        return (r as Precompose.Result.Done).project
    }

    private fun save(p: Project, luts: List<VfxFile.LutFile> = emptyList(), names: (String) -> String? = { null }): ByteArray {
        val out = ByteArrayOutputStream()
        VfxFile.write(out, p, VfxFile.media(p, names), luts)
        return out.toByteArray()
    }

    @Test
    fun mediaListsEveryFileOnceIncludingInsideCompositions() {
        val p = project()
        val media = VfxFile.media(p) { uri -> if (uri == "content://media/7") "IMG_2041.mp4" else null }
        assertEquals(setOf("content://media/7", "content://media/8", "content://media/9", "file:///data/user/0/com.vvfx/files/imports/x/Song%20One.mp3"), media.map { it.uri }.toSet())
        assertEquals("IMG_2041.mp4", media.first { it.uri == "content://media/7" }.fileName)
        // No name from the phone: a file reference gives its own, otherwise the clip's name.
        assertEquals("Song%20One.mp3", media.first { it.uri.startsWith("file:") }.fileName)
        assertEquals("Sunset", media.first { it.uri == "content://media/8" }.fileName)
        assertEquals(false, media.first { it.uri.startsWith("file:") }.video)
        assertEquals(6_000_000L, media.first { it.uri == "content://media/7" }.durationUs)
    }

    @Test
    fun soundExtractedFromAVideoStillCountsAsVideo() {
        var p = project()
        p = TimelineEditor.addClip(p, LayerType.AUDIO, AudioClip("x", "content://media/8", "Sunset", 0, 4_000_000), ids)
        assertEquals(true, VfxFile.media(p).first { it.uri == "content://media/8" }.video)
    }

    @Test
    fun onlyImportedLutsAreCarried() {
        assertEquals(listOf(LutRef.file("abc")), VfxFile.lutRefs(project()))
    }

    @Test
    fun roundTripKeepsTheEditAndTheLuts() {
        val p = project()
        val cube = "LUT_3D_SIZE 2\n0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n"
        val bytes = save(p, listOf(VfxFile.LutFile(LutRef.file("abc"), "Teal", cube)))
        val c = VfxFile.read(ByteArrayInputStream(bytes))
        assertEquals(p, c.project)
        assertEquals("Trip", c.manifest.name)
        assertEquals(VfxFile.FORMAT, c.manifest.format)
        assertEquals(4, c.manifest.media.size)
        assertEquals("Teal", c.manifest.luts.single().name)
        assertEquals(cube, c.lutTexts[LutRef.file("abc")])
    }

    @Test
    fun remapSwapsMediaAndLutsEverywhere() {
        val p = project()
        val q = VfxFile.remap(
            p,
            uris = mapOf("content://media/7" to "content://new/1", "content://media/9" to "content://new/3"),
            luts = mapOf(LutRef.file("abc") to LutRef.file("def")),
        )
        val main = q.mainLayer.clips.map { it as MediaClip }
        assertEquals("content://new/1", main[0].uri)
        assertEquals("content://media/8", main[1].uri)
        assertEquals(LutRef.file("def"), main[0].grade.lutId)
        assertEquals(0.8f, main[0].grade.lutIntensity, 0f)
        // Built-in LUTs are left alone.
        assertEquals(LutRef.builtin(BuiltInLut.entries.first()), main[1].grade.lutId)
        // Inside the composition too.
        val inComp = q.compositions.single().layers.flatMap { it.clips }.filterIsInstance<MediaClip>().single()
        assertEquals("content://new/3", inComp.uri)
        // Nothing else changes.
        assertEquals(VfxFile.remap(q, mapOf("content://new/1" to "content://media/7", "content://new/3" to "content://media/9"), mapOf(LutRef.file("def") to LutRef.file("abc"))), p)
    }

    @Test
    fun aLutThatCouldNotBeAddedIsDropped() {
        val q = VfxFile.remap(project(), emptyMap(), mapOf(LutRef.file("abc") to null))
        assertNull((q.mainLayer.clips[0] as MediaClip).grade.lutId)
    }

    @Test
    fun otherFilesAreRefused() {
        fun refused(bytes: ByteArray, message: String) {
            try {
                VfxFile.read(ByteArrayInputStream(bytes))
                fail("read should fail")
            } catch (e: VfxFile.FormatException) {
                assertTrue("${e.message}", e.message!!.contains(message))
            }
        }
        refused("not a zip at all".toByteArray(), "isn't a VVFX project")
        refused(zipOf("readme.txt" to "hello"), "isn't a VVFX project")
        refused(zipOf("vvfx.json" to "{}"), "missing")
        refused(zipOf("vvfx.json" to "{}", "project.json" to "{\"id\":1"), "damaged")
        refused(zipOf("vvfx.json" to "{\"format\":99}", "project.json" to "{\"id\":1"), "newer VVFX")
    }

    @Test
    fun newerFilesStillOpenWhenTheyOnlyAddThings() {
        val p = project()
        val json = ProjectJson.encode(p).replaceFirst("{", "{\"someNewThing\":[1,2],")
        val c = VfxFile.read(ByteArrayInputStream(zipOf("vvfx.json" to "{\"format\":2,\"extra\":true}", "project.json" to json)))
        assertEquals(p, c.project)
    }

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            entries.forEach { (name, text) ->
                z.putNextEntry(ZipEntry(name))
                z.write(text.toByteArray())
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    // region Relinking

    private fun m(uri: String, name: String, seconds: Double) = VfxFile.Media(uri, name, (seconds * 1e6).toLong())
    private fun pick(uri: String, name: String, seconds: Double = 0.0) = VfxRelink.Picked(uri, name, (seconds * 1e6).toLong())

    @Test
    fun relinkMatchesByFileNameIgnoringCase() {
        val got = VfxRelink.match(
            listOf(m("a", "IMG_2041.mp4", 6.0), m("b", "IMG_2042.mp4", 4.0)),
            listOf(pick("new2", "img_2042.MP4", 4.0), pick("new1", "IMG_2041.mp4", 6.0)),
        )
        assertEquals(mapOf("a" to "new1", "b" to "new2"), got)
    }

    @Test
    fun relinkSetsAsideCopySuffixesAndExtensions() {
        assertEquals("img_2041", VfxRelink.stem("IMG_2041 (1).MP4"))
        assertEquals("clip", VfxRelink.stem("clip - Copy.mov"))
        val got = VfxRelink.match(listOf(m("a", "IMG_2041.mp4", 6.0)), listOf(pick("x", "IMG_2041 (2).mp4", 6.0), pick("y", "other.mp4", 6.0)))
        assertEquals(mapOf("a" to "x"), got)
    }

    @Test
    fun relinkPicksTheClosestLengthAmongSameNames() {
        val got = VfxRelink.match(listOf(m("a", "clip.mp4", 6.0)), listOf(pick("short", "clip.mp4", 2.0), pick("right", "clip.mp4", 6.01)))
        assertEquals(mapOf("a" to "right"), got)
    }

    @Test
    fun relinkFallsBackToAUniqueLength() {
        // Messaging apps rename videos; the length still tells them apart.
        val got = VfxRelink.match(
            listOf(m("a", "IMG_2041.mp4", 6.0), m("b", "IMG_2042.mp4", 4.0)),
            listOf(pick("w1", "VID-20261212-WA0003.mp4", 4.02), pick("w2", "VID-20261212-WA0004.mp4", 6.0)),
        )
        assertEquals(mapOf("a" to "w2", "b" to "w1"), got)
    }

    @Test
    fun relinkLeavesAmbiguousLengthsAlone() {
        val got = VfxRelink.match(
            listOf(m("a", "one.mp4", 5.0), m("b", "two.mp4", 5.0)),
            listOf(pick("x", "x.mp4", 5.0), pick("y", "y.mp4", 5.0)),
        )
        assertTrue(got.isEmpty())
    }

    @Test
    fun relinkMatchesTheLastFileLeftWhenItIsLongEnough() {
        assertEquals(mapOf("a" to "x"), VfxRelink.match(listOf(m("a", "one.mp4", 5.0)), listOf(pick("x", "renamed.mp4", 7.0))))
        assertEquals(mapOf("a" to "x"), VfxRelink.match(listOf(m("a", "one.mp4", 5.0)), listOf(pick("x", "renamed.mp4"))))
        assertTrue(VfxRelink.match(listOf(m("a", "one.mp4", 5.0)), listOf(pick("x", "renamed.mp4", 2.0))).isEmpty())
    }

    @Test
    fun relinkUsesEachPickedFileOnce() {
        val got = VfxRelink.match(listOf(m("a", "clip.mp4", 5.0), m("b", "clip.mp4", 5.0)), listOf(pick("x", "clip.mp4", 5.0)))
        assertEquals(1, got.size)
        assertEquals(setOf("x"), got.values.toSet())
    }

    // endregion
}
