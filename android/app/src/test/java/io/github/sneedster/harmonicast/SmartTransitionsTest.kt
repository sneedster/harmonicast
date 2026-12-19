package io.github.sneedster.harmonicast

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SmartTransitionsTest {
    private val settings = TransitionSettings()
    private fun track(album: String = "1", number: Int = 1, disc: Int = 1, intro: List<Int> = emptyList(), outro: List<Int> = emptyList()): TrackSound {
        val curve = (intro + List(1800 - intro.size - outro.size) { -13 } + outro).joinToString("\r\n")
        return TrackSound(180_000, album, disc, number, edges = SmartTransitions.analyze(curve, 180_000))
    }

    @Test fun preservesContiguousAlbumsAcrossDiscChangesAndIncompleteNumbering() {
        val a = track(outro = List(40) { -40 })
        val b = track(number = 2)
        assertNull(SmartTransitions.plan(a, b, settings))
        assertNull(SmartTransitions.plan(a, track(disc = 2), settings))
        assertNull(SmartTransitions.plan(a, b.copy(number = null), settings))
        assertNotNull(SmartTransitions.plan(a, track(number = 5), settings))
        assertNotNull(SmartTransitions.plan(a, track(album = "2", number = 2), settings))
        val ordered = Song("1", "Song", "Artist", albumSequenceId = "album")
        assertEquals(ordered, decodeSong(encodeSong(ordered)))
    }

    @Test fun alignsOnlyTheMeasuredQuietRegionsOnHardCuts() {
        val a = track(outro = List(30) { -40 })
        val b = track("2", intro = List(10) { -40 })
        val join = SmartTransitions.plan(a, b, settings)!!
        assertEquals(4000L, join.overlapMs)
        assertTrue(join.protectAttack)
        assertTrue(join.protectEnding)
        assertEquals(1f to 1f, join.gains(1000))
        assertEquals(3000L, SmartTransitions.plan(a, track("2"), settings)!!.overlapMs)
        assertNull(SmartTransitions.plan(track(), track("2"), settings))
    }

    @Test fun softTailsGetAnAdaptiveEqualPowerFade() {
        val tail = List(20) { -24 } + List(10) { -40 }
        val a = track(outro = tail)
        val b = track("2", intro = tail.reversed())
        val join = SmartTransitions.plan(a, b, settings)!!
        assertEquals(4400L, join.overlapMs)
        assertEquals(1f to 0f, join.gains(-50))
        assertEquals(0f, join.gains(4500).first, .0001f)
        assertEquals(1f, join.gains(4500).second, .0001f)
        val (left, right) = join.gains(2200)
        assertEquals(left, right, .0001f)
        assertEquals(1f, left * left + right * right, .0001f)
        assertEquals(2000L, SmartTransitions.plan(a, b, settings.copy(maxSeconds = 2))!!.overlapMs)
        assertNull(SmartTransitions.plan(a, b, settings.copy(mode = TransitionMode.GAPLESS)))
        assertNull(SmartTransitions.plan(a, b, settings.copy(mode = TransitionMode.OFF)))
    }

    @Test fun protectsALateDrumHitAndRejectsIncompleteCurves() {
        val tail = List(50) { -40 } + listOf(-8) + List(3) { -40 }
        assertNull(SmartTransitions.plan(track(outro = tail), track("2"), settings))
        assertNull(SmartTransitions.plan(null, track(), settings))
        assertNull(SmartTransitions.analyze("-11\n".repeat(300), 180_000))
        assertNull(SmartTransitions.analyze("-11\n".repeat(1800) + "NaN", 180_000))
        assertNull(SmartTransitions.analyze("-11\n".repeat(1800) + "invalid", 180_000))
        assertNull(SmartTransitions.analyze("-40\n".repeat(1800), 180_000))
        assertNull(SmartTransitions.analyze("-10\n".repeat(100), 10_000))
        assertNull(SmartTransitions.analyze("-10\n".repeat(1800), Long.MAX_VALUE))
    }

    @Test fun levelingIsOptInAndNeverBoostsOrClips() {
        val sound = track().copy(gainDb = -6.0, albumGainDb = -3.0)
        assertEquals(.5012f, sound.level(false), .0001f)
        assertEquals(.7079f, sound.level(true), .0001f)
        assertEquals(1f, sound.copy(gainDb = 10.0).level(false))
        assertEquals(.5f, sound.copy(gainDb = 0.0, peak = 2.0).level(false))
        assertEquals(1f, sound.copy(gainDb = Double.NaN).level(false))
        val storage = Memory()
        assertEquals(settings, TransitionSettings.read(storage))
        settings.copy(maxSeconds = 200, levelVolume = true, mode = TransitionMode.GAPLESS).save(storage)
        assertEquals(TransitionSettings(TransitionMode.GAPLESS, 12, true), TransitionSettings.read(storage))
    }

    @Test fun usesOnlyThisLibrarysSelectedAudioStreamAndReusesItsAnalysis() = runBlocking {
        val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Library")
        val storage = Memory()
        var streamId = "333"
        var section = "7"
        val calls = mutableListOf<String>()
        val http = object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                calls += url
                assertEquals("GET", method)
                assertEquals("token", headers["X-Plex-Token"])
                if (url.endsWith("/loudness")) {
                    assertEquals("text/plain", headers["Accept"])
                    return "-12.7\n".repeat(1790) + "-40.0\n".repeat(10)
                }
                return """{"MediaContainer":{"Metadata":[{"type":"track","ratingKey":"1","librarySectionID":"$section","duration":180012,"parentRatingKey":"42","index":4,"parentIndex":1,
                    "Media":[{"Part":[{"key":"/file","Stream":[{"streamType":1,"id":1},{"streamType":2,"id":2},{"streamType":2,"id":"$streamId","selected":true,"gain":"-4.73","albumGain":"-7.2","peak":0.98}]}]}]}]}}"""
            }
        }
        val client = LocalPlexClient(storage, http)
        val core = LocalHarmonicastCore(source, storage, client)
        val song = Song("plex:machine:1", "Track", "Artist")
        val data = core.soundFor(song, true)!!
        assertEquals(1000, data.edges!!.outro.quietMs)
        assertEquals(-4.73, data.gainDb!!, .0001)
        assertEquals("42", data.albumId)
        assertEquals(data, core.soundFor(song, true))
        assertEquals(listOf("https://plex/library/metadata/1", "https://plex/library/streams/333/loudness"), calls)
        calls.clear()
        streamId = "../other"
        assertNull(client.trackSound(source, song.id, true)!!.edges)
        section = "bad"
        assertNull(client.trackSound(source, song.id, true))
        assertTrue(calls.all { it.endsWith("metadata/1") })
        calls.clear()
        storage.write(mapOf("local.offlinePlayback" to "true"))
        assertNull(core.soundFor(song.copy(id = "plex:machine:2"), true))
        assertTrue(calls.isEmpty())
    }

    private class Memory : ProfileStorage {
        private val values = mutableMapOf<String, String>()
        override fun read(key: String) = values[key]
        override fun write(values: Map<String, String>) { this.values.putAll(values) }
    }
}
