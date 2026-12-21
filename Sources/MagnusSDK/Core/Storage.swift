import Foundation

protocol KeyValueStore: AnyObject {
    func data(_ key: String) -> Data?
    /// `nil` deletes the key.
    func set(_ data: Data?, _ key: String)
    /// `nil` when there is no value; throws when the value exists but cannot be read.
    func existingData(_ key: String) throws -> Data?
}

extension KeyValueStore {
    /// Stores that cannot tell "missing" from "unreadable" read both as missing.
    func existingData(_ key: String) throws -> Data? { data(key) }

    /// A decoding failure reads as `nil`.
    func get<T: Decodable>(_ key: String, as: T.Type) -> T? {
        guard let d = data(key) else { return nil }
        // Fragments (a bare string/number) are written by JSONEncoder on Swift 5.9+ and read back by JSONDecoder.
        return try? JSONDecoder().decode(T.self, from: d)
    }

    func put<T: Encodable>(_ value: T?, _ key: String) {
        guard let value = value else { set(nil, key); return }
        do { set(try JSONEncoder().encode(value), key) }
        catch { Log.warn("store: cannot encode value for \(key): \(error)") }
    }
}

/// One file per key in a single flat directory. Keys such as `mutator/cache` are mapped to a safe
/// file name: every byte outside `[A-Za-z0-9_-]` becomes `%XX` (so `/` -> `%2F`, `.` -> `%2E`).
/// The mapping is injective, so distinct keys never collide and no key can leave the directory.
/// Writes use `writeOptions` (atomic: temp file + rename); an unreadable file reads as missing.
/// Not thread-safe: an instance stays on one thread. The SDK's store lives on the core queue; the storage gate's probe
/// makes its own short-lived instances on the main thread before the core is built.
final class FileStore: KeyValueStore {
    /// Options of every SDK file write (`FileStore`, `FileQueue`, and so the storage gate's probe, which goes through
    /// `set`'s path). On iOS the files get the `completeUntilFirstUserAuthentication` protection class whatever the
    /// app's default class is, so a background launch can use them while the device is locked, once it has been
    /// unlocked after the reboot. Before that first unlock they cannot be used and the storage gate waits.
    static let writeOptions: Data.WritingOptions = {
        #if os(iOS)
        return [.atomic, .completeFileProtectionUntilFirstUserAuthentication]
        #else
        return .atomic
        #endif
    }()

    private let directory: URL
    private let fm = FileManager.default
    private var prepared = false

    init(directory: URL) { self.directory = directory }

    static func defaultDirectory() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("Magnus", isDirectory: true)
    }

    func data(_ key: String) -> Data? {
        guard let url = fileURL(key) else { return nil }
        return try? Data(contentsOf: url)
    }

    /// A file that exists but cannot be read (permissions, I/O error, a directory in its place) throws; only a missing
    /// file is `nil`.
    func existingData(_ key: String) throws -> Data? {
        guard let url = fileURL(key) else { return nil }
        do {
            return try Data(contentsOf: url)
        } catch {
            if fm.fileExists(atPath: url.path) { throw error }
            return nil
        }
    }

    func set(_ data: Data?, _ key: String) {
        guard let url = fileURL(key) else { Log.warn("store: empty key ignored"); return }
        guard prepareDirectory() else { return }
        do {
            if let data = data { try write(data, to: url) }
            else if fm.fileExists(atPath: url.path) { try fm.removeItem(at: url) }
        } catch {
            Log.warn("store: cannot write \(key): \(error)")
        }
    }

    /// Key of the file `canReadAndWrite()` writes.
    static let probeKey = "store/probe"

    /// Whether a file written now can be read back (the storage gate's probe). iOS data protection can make the
    /// storage unusable: the SDK's files (class `completeUntilFirstUserAuthentication`) cannot be created or read
    /// after a reboot until the first unlock. The probe goes through `set`'s own path (directory preparation,
    /// `writeOptions` with the SDK's protection class) and reads the file back through `data(_:)`, so it tests the
    /// class the SDK's files really get. A failure is only a debug message: it is expected before the first unlock.
    func canReadAndWrite() -> Bool {
        guard let url = fileURL(FileStore.probeKey), prepareDirectory() else { return false }
        let token = Data(UUID().uuidString.utf8)
        do {
            try write(token, to: url)
        } catch {
            Log.debug("store: probe write failed: \(error)")
            return false
        }
        return data(FileStore.probeKey) == token
    }

    private func write(_ data: Data, to url: URL) throws {
        try data.write(to: url, options: FileStore.writeOptions)
    }

    func fileURL(_ key: String) -> URL? {
        guard !key.isEmpty else { return nil }
        var name = ""
        for b in key.utf8 {
            switch b {
            case 0x30...0x39, 0x41...0x5A, 0x61...0x7A, 0x5F, 0x2D: name.unicodeScalars.append(Unicode.Scalar(b))
            default: name += String(format: "%%%02X", b)
            }
        }
        return directory.appendingPathComponent(name)
    }

    /// Creates the directory and excludes it (with everything inside, e.g. the queue subdirectories) from backups.
    /// Runs before the first write; call it directly before putting other files under the directory.
    @discardableResult
    func prepareDirectory() -> Bool {
        if prepared, fm.fileExists(atPath: directory.path) { return true }
        do {
            try fm.createDirectory(at: directory, withIntermediateDirectories: true)
        } catch {
            Log.warn("store: cannot create directory: \(error)")
            return false
        }
        #if canImport(Darwin)
        var url = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        do { try url.setResourceValues(values) }
        catch { Log.warn("store: cannot exclude from backup: \(error)") }
        #endif
        prepared = true
        return true
    }
}
