package io.github.sneedster.harmonicast

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PersonalSearchTest {
    private val source = PersonalPlexSource("token", "https://plex", "machine", "Server", "7", "Library")
    private val storage = object : ProfileStorage {
        override fun read(key: String) = "client"
        override fun write(values: Map<String, String>) = Unit
    }

    @Test fun rawPlexOffsetSkipsMissingAndRepeatedRowsAndFindsSongsPastForty() = runBlocking {
        val calls = mutableListOf<String>()
        val client = LocalPlexClient(storage, object : PlexHttp {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, form: Map<String, String>): String {
                calls += url
                val offset = if ("Start=40" in url) 40 else 0
                val rows = (offset until minOf(42, offset + 40)).joinToString(",") { i ->
                    val id = if (i == 25) 1 else i + 1
                    if (i == 17) """{"type":"album","ratingKey":"42","title":"Wrong type"}"""
                    else """{"type":"track","ratingKey":"$id","title":"Song $id","librarySectionID":"${if (i == 15) 5 else 7}","Media":[{"Part":[{"key":"/part/$id"}]}]}"""
                }
                return """{"MediaContainer":{"totalSize":42,"offset":$offset,"Metadata":[$rows]}}"""
            }
        })
        val matches = PersonalSearch(this, Song::id)
        matches.start { offset ->
            val result = client.findTracks(source, "Moon & Sun", offset)
            ResultPage(result.songs, result.nextOffset, result.total)
        }
        yield()
        assertEquals(37, matches.items.size)
        assertEquals(42, matches.total)
        assertTrue(matches.hasMore)
        matches.more()
        matches.more()
        yield()
        assertEquals(39, matches.items.size)
        assertEquals("Song 42", matches.items.last().title)
        assertFalse(matches.hasMore)
        assertEquals(2, calls.size)
        assertTrue(calls.last().contains("X-Plex-Container-Start=40"))
        assertTrue(calls.first().contains("query=Moon+%26+Sun"))
    }

    @Test fun failedPageCanRetryWithoutErasingEarlierHits() = runBlocking {
        val results = PersonalSearch<String>(this) { it }
        var attempt = 0
        results.start { offset ->
            if (offset == 0) ResultPage(listOf("1"), 17)
            else if (++attempt == 1) error("Server down")
            else ResultPage(listOf("1", "2"), null)
        }
        yield()
        results.more()
        yield()
        assertTrue(results.failed)
        assertEquals(listOf("1"), results.items)
        results.more()
        yield()
        assertEquals(listOf("1", "2"), results.items)
        assertFalse(results.loading || results.failed || results.hasMore)
    }

    @Test fun slowOldRequestCannotOverwriteNewSearchOrClearItsBusyFlag() = runBlocking {
        val results = PersonalSearch<String>(this) { it }
        val obsolete = CompletableDeferred<Unit>()
        val current = CompletableDeferred<Unit>()
        results.start { withContext(NonCancellable) { obsolete.await() }; ResultPage(listOf("old"), null) }
        yield()
        results.start { current.await(); ResultPage(listOf("new"), null) }
        obsolete.complete(Unit)
        yield()
        assertTrue(results.loading)
        assertTrue(results.items.isEmpty())
        current.complete(Unit)
        yield()
        assertEquals(listOf("new"), results.items)
        results.clear()
        assertFalse(results.hasMore)
        assertTrue(results.items.isEmpty())
    }

    @Test fun malformedServerCursorDoesNotLoop() = runBlocking {
        val results = PersonalSearch<String>(this) { it }
        results.start { ResultPage(listOf("1"), 0) }
        yield()
        assertTrue(results.failed)
        assertTrue(results.items.isEmpty())
    }
}
