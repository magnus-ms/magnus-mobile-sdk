package ms.magnus.sdk.evtruck

import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.core.KeyValueStore
import ms.magnus.sdk.core.Scheduler
import ms.magnus.sdk.core.getJson
import ms.magnus.sdk.core.putJson
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * A session is a process; it begins at the process's first foreground (see `AppLifecycle`), not at `start`.
 * Per session: user property `session_number` (from 1) and event `session_started`; the first session also
 * event `session_first` with `cohort_date` and user property `cohort_date` (UTC `YYYY-MM-DD`).
 * Core thread only.
 */
internal class Session(
    private val store: KeyValueStore,
    private val evtruck: EvTruck,
    private val scheduler: Scheduler,
) {
    /**
     * Starts the session of this process and returns its number (1 for the first one ever).
     * The number is persisted before anything is tracked, so a crash right after does not reuse it.
     */
    fun begin(): Int {
        val stored = (store.getJson(NUMBER_KEY) as? JsonValue.Number)?.value
        val previous = if (stored != null && stored.isFinite() && stored == Math.floor(stored)) stored.toLong() else 0L
        val number = maxOf(previous, 0L) + 1
        store.putJson(JsonValue.Number(number.toDouble()), NUMBER_KEY)
        evtruck.setUserProperty("session_number", JsonValue.Str(number.toString()))

        if (number == 1L) {
            val day = utcDay(scheduler.now())
            store.putJson(JsonValue.Str(day), COHORT_DATE_KEY)
            evtruck.setUserProperty("cohort_date", JsonValue.Str(day))
            evtruck.track("session_first", mapOf("cohort_date" to JsonValue.Str(day)))
        }
        evtruck.track("session_started", emptyMap())
        return number.toInt()
    }

    companion object {
        const val NUMBER_KEY = "session/number"
        const val COHORT_DATE_KEY = "session/cohort_date"

        /** UTC `yyyy-MM-dd` of a millisecond timestamp. ASCII digits whatever the default locale. */
        fun utcDay(ms: Double): String {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.ROOT)
            cal.timeInMillis = if (ms.isFinite()) ms.toLong() else 0L
            return String.format(
                Locale.ROOT, "%04d-%02d-%02d",
                cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
            )
        }
    }
}
