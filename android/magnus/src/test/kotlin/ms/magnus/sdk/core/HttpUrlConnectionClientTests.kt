package ms.magnus.sdk.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpUrlConnectionClientTests {
    private lateinit var server: LocalServer
    private val core = CoreExecutor.create()
    private val net = NetExecutor.create()
    private lateinit var client: HttpUrlConnectionClient
    private val received get() = server.received

    private class Received(val method: String, val headers: Map<String, String>, val body: ByteArray)

    private class Route(val code: Int, val body: String, val delayMs: Long, val location: String? = null)

    /**
     * A tiny HTTP/1.1 server on `127.0.0.1:0` (one thread per connection, `Connection: close`). The JDK's
     * `com.sun.net.httpserver` is not visible to the Android test compile classpath, so a socket stands in for it.
     */
    private class LocalServer {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val routes = java.util.concurrent.ConcurrentHashMap<String, Route>()
        val received = java.util.Collections.synchronizedList(ArrayList<Received>())

        fun start() {
            val t = Thread {
                while (!socket.isClosed) {
                    val c = try { socket.accept() } catch (e: java.io.IOException) { return@Thread }
                    Thread { serve(c) }.also { it.isDaemon = true }.start()
                }
            }
            t.isDaemon = true
            t.start()
        }

        fun stop() {
            socket.close()
        }

        private fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
                if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
                out.write(b)
            }
        }

        private fun serve(c: Socket) {
            try {
                c.use {
                    val input = it.getInputStream()
                    val line = readLine(input) ?: return
                    val parts = line.split(' ')
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val h = readLine(input) ?: break
                        if (h.isEmpty()) break
                        val i = h.indexOf(':')
                        headers[h.substring(0, i).trim().lowercase(java.util.Locale.ROOT)] = h.substring(i + 1).trim()
                    }
                    val len = headers["content-length"]?.toInt() ?: 0
                    val body = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(body, read, len - read)
                        if (n < 0) break
                        read += n
                    }
                    received.add(Received(parts[0], headers, body))
                    val route = routes[parts[1]] ?: Route(404, "", 0)
                    if (route.delayMs > 0) Thread.sleep(route.delayMs)
                    val bytes = route.body.toByteArray(Charsets.UTF_8)
                    val out = it.getOutputStream()
                    val loc = route.location?.let { l -> "Location: $l\r\n" } ?: ""
                    out.write("HTTP/1.1 ${route.code} X\r\n${loc}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(bytes)
                    out.flush()
                }
            } catch (e: java.io.IOException) {
                // the client gave up (timeout test)
            }
        }
    }

    private val base: String get() = "http://127.0.0.1:${server.port}"

    @Before
    fun setUp() {
        server = LocalServer()
        client = HttpUrlConnectionClient(net, core)
        server.start()
    }

    @After
    fun tearDown() {
        server.stop()
        core.shutdownNow()
    }

    private fun reply(path: String, code: Int, body: String, delayMs: Long = 0) {
        server.routes[path] = Route(code, body, delayMs)
    }

    private class Outcome(val result: HttpResult, val thread: String)

    private fun call(request: HttpRequest, c: HttpClient = client): Outcome {
        val latch = CountDownLatch(1)
        var out: Outcome? = null
        val calls = AtomicInteger()
        c.send(request) { r ->
            calls.incrementAndGet()
            out = Outcome(r, Thread.currentThread().name)
            latch.countDown()
        }
        assertTrue("completion not called", latch.await(10, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals("completion exactly once", 1, calls.get())
        return out!!
    }

    private fun req(path: String, method: String = "POST", timeoutMs: Int = 5000, body: ByteArray? = "{}".toByteArray()) =
        HttpRequest(method, base + path, mapOf("Content-Type" to "application/json"), body, timeoutMs)

    @Test
    fun okWithBody() {
        reply("/ok", 200, "{\"a\":1}")
        val o = call(req("/ok"))
        val r = o.result as HttpResult.Success
        assertEquals("{\"a\":1}", String(r.body, Charsets.UTF_8))
        assertEquals("completion on the core thread", CoreExecutor.THREAD_NAME, o.thread)
    }

    @Test
    fun okWithoutBodyIsEmptySuccess() {
        reply("/empty", 204, "")
        val r = call(req("/empty")).result as HttpResult.Success
        assertEquals(0, r.body.size)
    }

    @Test
    fun notFoundIsPermanentStatus() {
        reply("/nf", 404, "no such thing")
        val e = (call(req("/nf")).result as HttpResult.Failure).error
        assertEquals(HttpError.Status(404), e)
        assertTrue(e.isPermanent)
    }

    @Test
    fun tooManyRequestsIsNotPermanent() {
        reply("/rl", 429, "slow down")
        val e = (call(req("/rl")).result as HttpResult.Failure).error
        assertEquals(HttpError.Status(429), e)
        assertFalse(e.isPermanent)
    }

    @Test
    fun serverErrorIsStatus() {
        reply("/err", 503, "x")
        assertEquals(HttpError.Status(503), (call(req("/err")).result as HttpResult.Failure).error)
    }

    @Test
    fun slowServerGivesTransport() {
        reply("/slow", 200, "late", delayMs = 1500)
        val started = System.nanoTime()
        val o = call(req("/slow", timeoutMs = 300))
        assertTrue((o.result as HttpResult.Failure).error is HttpError.Transport)
        assertTrue("fast timeout", (System.nanoTime() - started) / 1_000_000 < 1400)
        assertEquals(CoreExecutor.THREAD_NAME, o.thread)
    }

    @Test
    fun connectionRefusedGivesTransport() {
        val port = server.port
        server.stop()
        val e = (call(HttpRequest("POST", "http://127.0.0.1:$port/x", emptyMap(), "{}".toByteArray(), 2000)).result as HttpResult.Failure).error
        assertTrue(e is HttpError.Transport)
    }

    @Test
    fun badUrlGivesTransport() {
        val e = (call(HttpRequest("GET", "not a url", emptyMap(), null, 2000)).result as HttpResult.Failure).error
        assertTrue(e is HttpError.Transport)
    }

    @Test
    fun methodHeadersAndBodyArriveAsIs() {
        reply("/echo", 200, "ok")
        val body = "{\"é\":\"ü\"}".toByteArray(Charsets.UTF_8)
        val request = HttpRequest("POST", "$base/echo", mapOf("Authorization" to "Bearer T", "Content-Type" to "application/json", "X-Custom" to "v"), body, 5000)
        call(request)
        val got = received.single()
        assertEquals("POST", got.method)
        assertEquals("Bearer T", got.headers["authorization"])
        assertEquals("application/json", got.headers["content-type"])
        assertEquals("v", got.headers["x-custom"])
        assertTrue(body.contentEquals(got.body))
    }

    @Test
    fun getWithoutBodyStaysGet() {
        reply("/g", 200, "ok")
        call(req("/g", method = "GET", body = null))
        assertEquals("GET", received.single().method)
    }

    @Test
    fun rejectedNetExecutorStillCompletesOnceWithTransport() {
        val rejecting = Executor { throw RejectedExecutionException("shut down") }
        val c = HttpUrlConnectionClient(rejecting, core)
        val o = call(req("/x"), c)
        assertTrue((o.result as HttpResult.Failure).error is HttpError.Transport)
        assertEquals(CoreExecutor.THREAD_NAME, o.thread)
    }

    @Test
    fun netThreadIsNamedDaemon() {
        var name = ""
        var daemon = false
        val latch = CountDownLatch(1)
        net.execute { name = Thread.currentThread().name; daemon = Thread.currentThread().isDaemon; latch.countDown() }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals("ms.magnus.net", name)
        assertTrue(daemon)
    }

    @Test
    fun redirectIsNotFollowedAndIsRetryableStatus() {
        reply("/target", 200, "{}")
        server.routes["/moved"] = Route(302, "", 0, "$base/target")
        val e = (call(req("/moved")).result as HttpResult.Failure).error
        assertEquals(HttpError.Status(302), e)
        assertFalse("a 3xx is kept and retried", e.isPermanent)
        assertEquals("the redirect target is never requested", 1, received.size)
    }

    @Test
    fun nonExceptionThrowableOnNetThreadStillCompletesOnce() {
        val exploding = object : java.util.AbstractMap<String, String>() {
            override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
                get() = throw LinkageError("boom")
        }
        val o = call(HttpRequest("POST", "$base/x", exploding, "{}".toByteArray(), 2000))
        assertTrue((o.result as HttpResult.Failure).error is HttpError.Transport)
        assertEquals(CoreExecutor.THREAD_NAME, o.thread)
    }

    @Test
    fun throwingCompletionIsInvokedExactlyOnce() {
        reply("/ok", 200, "{}")
        val calls = AtomicInteger()
        client.send(req("/ok")) {
            calls.incrementAndGet()
            throw IllegalStateException("app bug")
        }
        Thread.sleep(500)
        assertEquals(1, calls.get())
    }

    @Test
    fun errorWhenStartingNetThreadStillCompletesOnce() {
        val oom = Executor { throw OutOfMemoryError("pthread_create failed") }
        val o = call(req("/x"), HttpUrlConnectionClient(oom, core))
        assertTrue((o.result as HttpResult.Failure).error is HttpError.Transport)
    }
}
