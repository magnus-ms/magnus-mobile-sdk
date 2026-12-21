package ms.magnus.sdk.core

import ms.magnus.sdk.support.FakeHTTP
import ms.magnus.sdk.support.ManualScheduler
import ms.magnus.sdk.support.http200
import ms.magnus.sdk.support.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.URI

class HttpErrorTests {
    @Test
    fun permanentIs4xxExcept408And429() {
        for (code in listOf(400, 401, 403, 404, 413, 422, 499)) assertTrue("$code", HttpError.Status(code).isPermanent)
        for (code in listOf(408, 429, 500, 502, 503, 399, 300, 304)) assertFalse("$code", HttpError.Status(code).isPermanent)
        assertFalse(HttpError.Transport("offline").isPermanent)
    }

    @Test
    fun backoffDoublesFrom8UpTo30() {
        assertEquals(listOf(8.0, 16.0, 30.0, 30.0, 30.0, 30.0), (1..6).map { Backoff.delay(it) })
        assertEquals(30.0, Backoff.delay(10_000), 0.0)
    }
}

class RetryingSenderTests {
    private lateinit var dir: File
    private lateinit var queue: FileQueue
    private lateinit var http: FakeHTTP
    private lateinit var sched: ManualScheduler
    private lateinit var sender: RetryingSender
    private val built = ArrayList<Long>()

    private fun b(s: String) = s.toByteArray(Charsets.UTF_8)

    @Before
    fun setUp() {
        dir = tempDir()
        queue = FileQueue(dir, 100)
        http = FakeHTTP()
        sched = ManualScheduler()
        built.clear()
        sender = makeSender(queue)
    }

    private fun makeSender(q: FileQueue) = RetryingSender(q, http, sched) { item ->
        built.add(item.id)
        val text = String(item.data, Charsets.UTF_8)
        if (text == "bad") null
        else HttpRequest("POST", "https://example.test/$text", emptyMap(), item.data, 30_000)
    }

    private val paths: List<String> get() = http.requests.map { URI(it.url).path.substringAfterLast('/') }

    private fun fail(error: HttpError) = HttpResult.Failure(error)

    @Test
    fun sendsOneItemAtATimeInOrderAndRemovesAfterSuccess() {
        queue.enqueue(b("a")); queue.enqueue(b("b"))
        sender.kick()
        assertEquals(listOf("a"), paths)
        sender.kick(); sched.advance(60.0)
        assertEquals("one request in flight at a time", listOf("a"), paths)
        assertEquals(2, queue.count)
        http.respond(0, http200)
        assertEquals("the next item goes right after a success", listOf("a", "b"), paths)
        assertEquals(1, queue.count)
        http.respond(1, http200)
        assertEquals(0, queue.count)
        sched.advance(60.0)
        assertEquals(listOf("a", "b"), paths)
    }

    @Test
    fun transientFailuresBackOff8_16_30AndResetOnSuccess() {
        queue.enqueue(b("a")); queue.enqueue(b("b"))
        sender.kick()
        http.respond(0, fail(HttpError.Status(500)))
        sched.advance(7.0); assertEquals(1, http.requests.size)
        sched.advance(1.0); assertEquals(listOf("a", "a"), paths)
        http.respond(1, fail(HttpError.Transport("offline")))
        sched.advance(15.0); assertEquals(2, http.requests.size)
        sched.advance(1.0); assertEquals(3, http.requests.size)
        http.respond(2, fail(HttpError.Status(408)))
        sched.advance(29.0); assertEquals(3, http.requests.size)
        sched.advance(1.0); assertEquals(4, http.requests.size)
        http.respond(3, fail(HttpError.Status(429)))
        sched.advance(29.0); assertEquals(4, http.requests.size)
        sched.advance(1.0); assertEquals(5, http.requests.size)
        assertEquals("nothing removed on transient failures", 2, queue.count)
        http.respond(4, http200)
        assertEquals("b", paths.last())
        http.respond(5, fail(HttpError.Status(503)))
        sched.advance(7.0); assertEquals(6, http.requests.size)
        sched.advance(1.0); assertEquals("the counter was reset by the success: 8 s again", 7, http.requests.size)
    }

    @Test
    fun permanentFailureDropsItemAndMovesOn() {
        queue.enqueue(b("a")); queue.enqueue(b("b"))
        sender.kick()
        http.respond(0, fail(HttpError.Status(400)))
        assertEquals(listOf("a", "b"), paths)
        assertEquals(1, queue.count)
        http.respond(1, fail(HttpError.Status(404)))
        assertEquals(0, queue.count)
    }

    @Test
    fun unbuildableItemIsRemoved() {
        queue.enqueue(b("bad")); queue.enqueue(b("bad")); queue.enqueue(b("c"))
        sender.kick()
        assertEquals(listOf("c"), paths)
        assertEquals(1, queue.count)
        assertEquals(3, built.size)
    }

    @Test
    fun kickDuringBackoffWaitsForTheTimer() {
        queue.enqueue(b("a"))
        sender.kick()
        http.respond(0, fail(HttpError.Status(500)))
        queue.enqueue(b("b"))
        sender.kick()
        assertEquals(1, http.requests.size)
        sched.advance(8.0)
        assertEquals(listOf("a", "a"), paths)
    }

    @Test
    fun requestIsBuiltAtSendTime() {
        queue.enqueue(b("a"))
        sender.kick()
        http.respond(0, fail(HttpError.Status(500)))
        assertEquals(1, built.size)
        sched.advance(8.0)
        assertEquals("each attempt builds the request again", 2, built.size)
    }

    @Test
    fun emptyQueueKickDoesNothing() {
        sender.kick()
        sched.advance(100.0)
        assertTrue(http.requests.isEmpty())
        assertEquals("no retry timer for an empty queue", 0, sched.pendingCount)
    }

    private fun itemFile(id: Long) = File(dir, String.format(java.util.Locale.ROOT, "%020d", id))

    /** While nothing can be read the queue is kept, nothing is dropped, and the sender retries on backoff. */
    @Test
    fun unreadableQueueIsKeptAndRetried() {
        queue.enqueue(b("a")); queue.enqueue(b("b"))
        for (id in 1L..2L) {
            assertTrue(itemFile(id).delete())
            assertTrue(itemFile(id).mkdir())
        }
        sender.kick()
        assertTrue(http.requests.isEmpty())
        assertEquals("nothing dropped", 2, queue.count)
        sched.advance(8.0)
        assertTrue("still unreadable", http.requests.isEmpty())

        for ((id, t) in listOf(1L to "a", 2L to "b")) {
            assertTrue(itemFile(id).delete())
            itemFile(id).writeBytes(b(t))
        }
        sched.advance(15.9)
        assertTrue("the second try is 16 s after the first", http.requests.isEmpty())
        sched.advance(0.1)
        assertEquals(listOf("a"), paths)
        http.respond(0, http200)
        assertEquals(listOf("a", "b"), paths)
    }

    /** An unreadable head does not block the item behind it: that one is sent and the head is dropped. */
    @Test
    fun unreadableHeadIsDroppedAndTheNextItemIsSent() {
        queue.enqueue(b("a")); queue.enqueue(b("b"))
        assertTrue(itemFile(1).delete())
        assertTrue(itemFile(1).mkdir())
        sender.kick()
        assertEquals(listOf("b"), paths)
        assertFalse(itemFile(1).exists())
        assertEquals(1, queue.count)
        http.respond(0, http200)
        assertEquals(0, queue.count)
        assertEquals("no retry timer", 0, sched.pendingCount)
    }

    @Test
    fun unconfirmedItemSurvivesRestart() {
        queue.enqueue(b("a"))
        sender.kick()
        assertEquals(1, http.requests.size)
        // The process dies with the request in flight: a new queue and sender on the same directory send it again.
        val reopened = FileQueue(dir, 100)
        assertEquals(1, reopened.count)
        val again = makeSender(reopened)
        again.kick()
        assertEquals(listOf("a", "a"), paths)
        http.respond(1, http200)
        assertEquals(0, FileQueue(dir, 100).count)
    }

    @Test
    fun synchronousCompletionDoesNotBreakOrdering() {
        val seen = ArrayList<String>()
        val sync = object : HttpClient {
            override fun send(request: HttpRequest, completion: (HttpResult) -> Unit) {
                seen.add(URI(request.url).path.substringAfterLast('/'))
                completion(HttpResult.Success(ByteArray(0)))
            }
        }
        val q = FileQueue(tempDir(), 100)
        q.enqueue(b("a")); q.enqueue(b("b")); q.enqueue(b("c"))
        val s = RetryingSender(q, sync, sched) { item ->
            HttpRequest("POST", "https://example.test/${String(item.data, Charsets.UTF_8)}", emptyMap(), null, 30_000)
        }
        s.kick()
        assertEquals(listOf("a", "b", "c"), seen)
        assertEquals(0, q.count)
    }
}
