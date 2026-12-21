package ms.magnus.sdk.core

/** Retry delay shared by the durable senders: exponential backoff up to 30 s. */
internal object Backoff {
    /** After the N-th consecutive failure the next attempt is in `min(30, 4 x 2^N)` s: 8, 16, 30, 30... */
    fun delay(afterFailures: Int): Double {
        val exponent = minOf(maxOf(afterFailures, 0), 10) // 4 x 2^10 is already far above the cap
        return minOf(30.0, 4.0 * Math.pow(2.0, exponent.toDouble()))
    }
}

/**
 * Drains a durable [FileQueue] one item at a time, oldest first (experiment variants, SubTruck transactions).
 *
 * An item leaves the queue only when the server accepted it or rejected it for good ([HttpError.isPermanent]),
 * so a process killed mid-request sends it again on the next launch (at-least-once). Any other failure keeps the
 * item and retries after [Backoff.delay]; a success resets the counter. A head item that cannot be read now
 * ([FileQueue.peekOne]) is dropped once a later item reads; while nothing can be read (or [LOOK_AHEAD] or more
 * head items are unreadable) the queue is kept and retried the same way. `build` makes the request at send time (so identifiers
 * set later apply); `null` drops the item with a warning. Not thread-safe: core thread only; the HTTP completion
 * must arrive there too.
 */
internal class RetryingSender(
    private val queue: FileQueue,
    private val http: HttpClient,
    private val scheduler: Scheduler,
    private val build: (QueuedItem) -> HttpRequest?,
) {
    private companion object {
        /** How many head items one send may look at: an unreadable head is skipped (and dropped) if a later one reads. */
        const val LOOK_AHEAD = 8
    }

    private var inFlight = false
    private var retryTimer: Cancellable? = null
    private var failures = 0

    /**
     * Starts sending if idle. No-op while a request is in flight or a retry is scheduled (the queue is FIFO: the
     * head item is the one waiting for its retry).
     */
    fun kick() {
        if (inFlight || retryTimer != null) return
        sendNext()
    }

    private fun sendNext() {
        while (true) {
            val item = queue.peekOne(LOOK_AHEAD) ?: break
            val request = build(item)
            if (request == null) {
                Log.warn("sender: dropping queued item ${item.id} that cannot be sent")
                queue.remove(listOf(item.id))
                continue
            }
            inFlight = true
            http.send(request) { result -> finished(item.id, result) }
            return
        }
        if (queue.count > 0) {
            // Nothing near the head can be read now: kept, tried again later.
            retryLater("sender: queued item cannot be read now")
        }
    }

    private fun finished(id: Long, result: HttpResult) {
        inFlight = false
        when (result) {
            is HttpResult.Success -> {
                failures = 0
                queue.remove(listOf(id))
                sendNext()
            }
            is HttpResult.Failure -> {
                if (result.error.isPermanent) {
                    Log.warn("sender: item $id rejected by the server (${result.error}), dropped")
                    failures = 0
                    queue.remove(listOf(id))
                    sendNext()
                } else {
                    retryLater("sender: item $id failed (${result.error})")
                }
            }
        }
    }

    private fun retryLater(why: String) {
        failures += 1
        val delay = Backoff.delay(failures)
        Log.debug("$why, retry in $delay s")
        retryTimer = scheduler.after(delay) {
            retryTimer = null
            kick()
        }
    }
}
