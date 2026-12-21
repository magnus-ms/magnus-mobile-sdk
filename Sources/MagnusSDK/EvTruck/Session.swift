import Foundation

/// A session is a process; it begins at the process's first foreground (see `AppLifecycle`), not at `start`.
/// Per session: user property `session_number` (from 1) and event `session_started`; the first session also
/// event `session_first` with `cohort_date` and user property `cohort_date` (UTC `YYYY-MM-DD`).
/// Core queue only.
final class Session {
    static let numberKey = "session/number"
    static let cohortDateKey = "session/cohort_date"

    private let store: KeyValueStore
    private let evtruck: EvTruck
    private let scheduler: Scheduler

    init(store: KeyValueStore, evtruck: EvTruck, scheduler: Scheduler) {
        self.store = store
        self.evtruck = evtruck
        self.scheduler = scheduler
    }

    /// Starts the session of this process and returns its number (1 for the first one ever).
    /// The number is persisted before anything is tracked, so a crash right after does not reuse it.
    func begin() -> Int {
        let previous = store.get(Session.numberKey, as: Int.self) ?? 0
        let number = max(previous, 0) + 1
        store.put(number, Session.numberKey)
        evtruck.setUserProperty("session_number", .string(String(number)))

        if number == 1 {
            let day = Session.utcDay(scheduler.now())
            store.put(day, Session.cohortDateKey)
            evtruck.setUserProperty("cohort_date", .string(day))
            evtruck.track("session_first", ["cohort_date": .string(day)])
        }
        evtruck.track("session_started", [:])
        return number
    }

    /// UTC `yyyy-MM-dd` of a millisecond timestamp.
    static func utcDay(_ ms: Double) -> String {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0) ?? cal.timeZone
        let c = cal.dateComponents([.year, .month, .day], from: Date(timeIntervalSince1970: ms / 1000))
        return String(format: "%04d-%02d-%02d", c.year ?? 1970, c.month ?? 1, c.day ?? 1)
    }
}
