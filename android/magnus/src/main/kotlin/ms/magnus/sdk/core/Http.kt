package ms.magnus.sdk.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean

internal class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
    /** Connect and read timeout, milliseconds. */
    val timeoutMs: Int,
)

internal sealed class HttpError {
    /** The server answered with a non-2xx status. */
    data class Status(val code: Int) : HttpError()

    /** No HTTP answer: offline, DNS, TLS, timeout, connection reset. */
    data class Transport(val message: String) : HttpError()

    /**
     * The server rejected the request for good: HTTP 400..499 except 408 (timeout) and 429 (rate limit).
     * Such an item is dropped instead of retried, as in the Magnus Web SDK.
     */
    val isPermanent: Boolean
        get() = this is Status && code in 400..499 && code != 408 && code != 429
}

internal sealed class HttpResult {
    class Success(val body: ByteArray) : HttpResult()
    class Failure(val error: HttpError) : HttpResult()
}

internal interface HttpClient {
    /** Calls [completion] exactly once, on the core thread. */
    fun send(request: HttpRequest, completion: (HttpResult) -> Unit)
}

/** The network threads: a cached pool of daemon threads named `ms.magnus.net`. */
internal object NetExecutor {
    const val THREAD_NAME = "ms.magnus.net"

    fun create(): ExecutorService {
        val factory = ThreadFactory { r ->
            val t = Thread(r, THREAD_NAME)
            t.isDaemon = true
            t
        }
        return Executors.newCachedThreadPool(factory)
    }
}

/**
 * `HttpURLConnection` without cache; redirects are not followed (a 3xx is a retryable [HttpError.Status]).
 * The SDK installs no `CookieHandler`, so cookies are not used unless the host app installed a default one. Each request runs on
 * [netExecutor]; the completion is posted to [coreExecutor] through [CoreExecutor.wrap].
 */
internal class HttpUrlConnectionClient(
    private val netExecutor: Executor,
    private val coreExecutor: Executor,
) : HttpClient {
    override fun send(request: HttpRequest, completion: (HttpResult) -> Unit) {
        val delivered = AtomicBoolean(false)
        try {
            netExecutor.execute {
                val result = try {
                    perform(request)
                } catch (t: Throwable) {
                    // OOM, LinkageError, ...: the completion must still be delivered.
                    HttpResult.Failure(HttpError.Transport(t.message ?: t.javaClass.simpleName))
                }
                post(result, completion, delivered)
            }
        } catch (t: Throwable) {
            // Rejected (executor shut down), `OutOfMemoryError: pthread_create failed` or any other failure to
            // start: the completion still runs once.
            post(HttpResult.Failure(HttpError.Transport("cannot start request: $t")), completion, delivered)
        }
    }

    private fun post(result: HttpResult, completion: (HttpResult) -> Unit, delivered: AtomicBoolean) {
        if (!delivered.compareAndSet(false, true)) return
        try {
            coreExecutor.execute(CoreExecutor.wrap { completion(result) })
        } catch (e: RejectedExecutionException) {
            Log.warn("http completion rejected: $e")
        }
    }

    private fun perform(r: HttpRequest): HttpResult {
        var connection: HttpURLConnection? = null
        try {
            val opened = URL(r.url).openConnection() as? HttpURLConnection
                ?: return HttpResult.Failure(HttpError.Transport("not an HTTP URL"))
            connection = opened
            opened.requestMethod = r.method
            opened.connectTimeout = r.timeoutMs
            opened.readTimeout = r.timeoutMs
            opened.useCaches = false
            opened.instanceFollowRedirects = false
            for ((name, value) in r.headers) opened.setRequestProperty(name, value)
            val body = r.body
            if (body != null) {
                opened.doOutput = true
                opened.setFixedLengthStreamingMode(body.size)
                opened.outputStream.use { it.write(body) }
            }
            val code = opened.responseCode
            if (code < 0) return HttpResult.Failure(HttpError.Transport("no HTTP response"))
            if (code in 200..299) {
                val bytes = opened.inputStream.use { readAll(it) }
                return HttpResult.Success(bytes)
            }
            // Read and close the error body so the connection is released.
            try {
                opened.errorStream?.use { readAll(it) }
            } catch (e: IOException) {
                // not needed
            }
            return HttpResult.Failure(HttpError.Status(code))
        } catch (e: Exception) {
            return HttpResult.Failure(HttpError.Transport(e.message ?: e.javaClass.simpleName))
        } finally {
            try {
                connection?.disconnect()
            } catch (e: Exception) {
                // nothing to do
            }
        }
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
