import Foundation

struct QueuedItem {
    let id: UInt64
    let data: Data
}

/// Durable FIFO on disk: one file per item, named by a 20-digit zero-padded sequence number.
/// Items stay until `remove` (called after the server confirmed), so a process killed mid-request
/// re-sends them on the next launch (at-least-once). The directory is listed once on open;
/// the sorted id list is then kept in memory. New numbers continue after the highest existing one.
/// Items are written with `FileStore.writeOptions` (atomic; the SDK's protection class on iOS).
/// Not thread-safe: used from the SDK's core queue only.
final class FileQueue {
    private let directory: URL
    private let cap: Int
    private let fm = FileManager.default
    private var ids: [UInt64] = []
    private var nextId: UInt64 = 1

    init(directory: URL, cap: Int) {
        self.directory = directory
        self.cap = max(1, cap)
        do { try fm.createDirectory(at: directory, withIntermediateDirectories: true) }
        catch { Log.warn("queue: cannot create directory: \(error)") }
        var found: [UInt64] = []
        for name in (try? fm.contentsOfDirectory(atPath: directory.path)) ?? [] {
            if let id = FileQueue.parse(name) { found.append(id) }
            else if name.hasSuffix(".tmp") { try? fm.removeItem(at: directory.appendingPathComponent(name)) }
        }
        ids = found.sorted()
        nextId = (ids.last ?? 0) + 1
        trim()
    }

    var count: Int { ids.count }

    /// `false` when the item could not be written (it is then not in the queue).
    @discardableResult
    func enqueue(_ data: Data) -> Bool {
        let id = nextId
        do {
            try data.write(to: url(id), options: FileStore.writeOptions)
        } catch {
            Log.warn("queue: cannot write item: \(error)")
            return false
        }
        nextId += 1
        ids.append(id)
        trim()
        return true
    }

    /// Oldest first. Stops at `maxItems` or when the next item would push the total over `maxBytes`;
    /// the first item is always returned.
    ///
    /// A missing or empty file holds nothing to send and is dropped (the batch goes on); content that
    /// cannot be decoded is the caller's to drop. A file that exists but cannot be read (e.g. iOS data protection)
    /// is kept only while no later item reads: once a later item reads, the unreadable items before it are dropped,
    /// so one bad file does not block the items after it. Unreadable items that are still waiting count toward
    /// `maxItems` (dropped files are deleted, so their extra reads happen once). When nothing after them reads (a device-wide failure), nothing is dropped:
    /// an empty result with `count > 0` means the oldest item cannot be read now, and the caller should try again
    /// later. `maxItems` or more consecutive unreadable items at the head still make the queue wait.
    func peek(maxItems: Int, maxBytes: Int) -> [QueuedItem] {
        var result: [QueuedItem] = []
        var bytes = 0
        var dropped: [UInt64] = []
        var unreadable: [UInt64] = []
        var firstError: Error?
        var goneCount = 0
        for id in ids {
            if result.count + unreadable.count >= maxItems { break }
            let file = url(id)
            let d: Data
            do {
                d = try Data(contentsOf: file)
            } catch {
                if fm.fileExists(atPath: file.path) {
                    Log.debug("queue: item \(id) cannot be read now (\(error))")
                    if unreadable.isEmpty { firstError = error }
                    unreadable.append(id)
                } else {
                    dropped.append(id)
                    goneCount += 1
                }
                continue
            }
            if d.isEmpty {
                dropped.append(id)
                goneCount += 1
                continue
            }
            if !unreadable.isEmpty {
                Log.warn("queue: dropping \(unreadable.count) unreadable item(s)")
                dropped.append(contentsOf: unreadable)
                unreadable = []
            }
            if !result.isEmpty && bytes + d.count > maxBytes { break }
            bytes += d.count
            result.append(QueuedItem(id: id, data: d))
        }
        if let firstError, !unreadable.isEmpty {
            Log.warn("queue: \(unreadable.count) item(s) cannot be read now (\(firstError)), kept")
        }
        if goneCount > 0 { Log.warn("queue: dropping \(goneCount) missing or empty item(s)") }
        remove(dropped)
        return result
    }

    /// The oldest readable item, looking past up to `lookAhead - 1` unreadable ones (which are then dropped, see
    /// `peek`). With `maxBytes` 0 a batch holds exactly one item: the first readable one is always taken and the
    /// next readable one ends the batch. `nil` when nothing can be read now.
    func peekOne(lookAhead: Int) -> QueuedItem? {
        peek(maxItems: lookAhead, maxBytes: 0).first
    }

    func remove(_ removeIds: [UInt64]) {
        guard !removeIds.isEmpty else { return }
        let set = Set(removeIds)
        for id in ids where set.contains(id) { try? fm.removeItem(at: url(id)) }
        ids.removeAll { set.contains($0) }
    }

    private func trim() {
        guard ids.count > cap else { return }
        remove(Array(ids.prefix(ids.count - cap)))
    }

    func url(_ id: UInt64) -> URL {
        directory.appendingPathComponent(String(format: "%020llu", id))
    }

    private static func parse(_ name: String) -> UInt64? {
        guard name.utf8.count == 20, name.utf8.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }) else { return nil }
        return UInt64(name)
    }
}
