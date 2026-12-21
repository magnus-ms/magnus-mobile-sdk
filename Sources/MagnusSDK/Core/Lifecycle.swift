import Foundation
#if canImport(UIKit)
import UIKit
#endif

/// App foreground/background events, delivered on the core queue.
/// `onForeground(first:)` is called with `first == true` exactly once per process (the first time the app is
/// active), `false` on every later return to the foreground. Launches without UI (silent push, background
/// fetch, BGTask) never produce a foreground event.
protocol AppLifecycle: AnyObject {
    var onForeground: ((_ first: Bool) -> Void)? { get set }
    /// Runs on the core queue. Call `done` when the work started for the background (the flush) has finished:
    /// the lifecycle holds a background task until then (or until iOS expires it).
    var onBackground: ((_ done: @escaping () -> Void) -> Void)? { get set }
    /// Begins observing; also reports an app that is already active. Idempotent.
    func start()
}

#if canImport(UIKit)
/// UIKit lifecycle. Not for app extensions (`UIApplication.shared` is unavailable there; they are not targeted).
///
/// Background: `onBackground` runs on the core queue inside a `beginBackgroundTask`. The task ends when the
/// handler calls `done` (once the EvTruck events, the purchases and the experiment variants are sent or kept for a
/// retry) or in the expiration handler, whichever comes first, exactly once. With no handler the task ends at once.
///
/// `@unchecked Sendable`: every mutable member is confined to `queue` (the core queue): `onForeground` and
/// `onBackground` (set by `Core` there, called there), `started`, `seenForeground`, `observers` (appended in `start`'s
/// core-queue block; `deinit` reads them when nothing else holds the object). Immutable: `queue`. The code that runs on
/// the main thread (`start`'s state read, `didEnterBackground`) reads only `queue`.
final class UIKitLifecycle: AppLifecycle, @unchecked Sendable {
    var onForeground: ((_ first: Bool) -> Void)?
    var onBackground: ((_ done: @escaping () -> Void) -> Void)?

    private let queue: DispatchQueue
    private var started = false
    private var seenForeground = false
    private var observers: [NSObjectProtocol] = []

    /// - Parameter queue: the core queue; all callbacks and the state of this class live on it.
    init(queue: DispatchQueue) { self.queue = queue }

    deinit { observers.forEach { NotificationCenter.default.removeObserver($0) } }

    func start() {
        queue.async { [weak self] in
            guard let self = self, !self.started else { return }
            self.started = true
            self.observe()
            // UIApplication is main-thread only: read the state there, then continue on the core queue.
            DispatchQueue.main.async { [weak self] in
                let active = UIApplication.shared.applicationState == .active
                guard active else { return }
                self?.queue.async { [weak self] in self?.didBecomeActive() }
            }
        }
    }

    private func observe() {
        let nc = NotificationCenter.default
        // Notifications are posted on the main thread; hop to the core queue.
        observers.append(nc.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: nil) { [weak self] _ in
            self?.queue.async { [weak self] in self?.didBecomeActive() }
        })
        observers.append(nc.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) { [weak self] _ in
            // UIKit posts on main (task requested before returning); a foreign post off main must not trap: hop.
            if Thread.isMainThread {
                MainActor.assumeIsolated { self?.didEnterBackground() }
            } else {
                DispatchQueue.main.async { [weak self] in self?.didEnterBackground() }
            }
        })
    }

    private func didBecomeActive() {
        let first = !seenForeground
        seenForeground = true
        onForeground?(first)
    }

    /// Main thread. When UIKit posts the notification (on main) this runs before the observer returns, so the
    /// background task is requested in time; a post from another thread reaches it through the main queue.
    @MainActor
    private func didEnterBackground() {
        let app = UIApplication.shared
        // The task and whether it has ended, under the lock: the expiration handler and the barrier may race on
        // different threads.
        let state = Locked((task: UIBackgroundTaskIdentifier.invalid, ended: false))
        // Ends the task once.
        let end: @Sendable () -> Void = {
            let (id, already) = state.withLock { s -> (UIBackgroundTaskIdentifier, Bool) in
                let taken = (s.task, s.ended)
                s.ended = true
                return taken
            }
            if !already, id != .invalid { app.endBackgroundTask(id) }
        }
        let id = app.beginBackgroundTask(withName: "ms.magnus.flush") { end() }
        state.withLock { $0.task = id }
        // `end` is captured strongly on purpose: a deallocated lifecycle must not leave the task held.
        queue.async { [weak self] in
            guard let handler = self?.onBackground else { end(); return }
            handler(end)
        }
    }
}
#endif
