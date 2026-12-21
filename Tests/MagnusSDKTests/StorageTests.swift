import XCTest
@testable import MagnusSDK

final class StorageTests: XCTestCase {
    func testRoundTripAndDelete() {
        let s = FileStore(directory: tempDir())
        XCTAssertNil(s.data("a"))
        s.set(Data("hi".utf8), "a")
        XCTAssertEqual(s.data("a"), Data("hi".utf8))
        s.set(nil, "a")
        XCTAssertNil(s.data("a"))
    }

    /// A directory where the value should be is not a readable value, on every platform.
    func testExistingDataThrowsWhenKeyPathIsADirectory() throws {
        let s = FileStore(directory: tempDir())
        XCTAssertNil(try s.existingData("missing"))
        s.set(Data("v".utf8), "written")
        XCTAssertEqual(try s.existingData("written"), Data("v".utf8))
        let path = try XCTUnwrap(s.fileURL("identity/idfm"))
        try FileManager.default.createDirectory(at: path, withIntermediateDirectories: true)
        XCTAssertThrowsError(try s.existingData("identity/idfm"))
        XCTAssertNil(s.data("identity/idfm"), "the plain read still reads it as missing")
    }

    func testPersistsAcrossInstances() {
        let dir = tempDir()
        FileStore(directory: dir).put(["n": 5], "k")
        XCTAssertEqual(FileStore(directory: dir).get("k", as: [String: Int].self), ["n": 5])
    }

    func testCreatesMissingDirectory() {
        let dir = tempDir().appendingPathComponent("a/b", isDirectory: true)
        let s = FileStore(directory: dir)
        s.set(Data("x".utf8), "k")
        XCTAssertEqual(s.data("k"), Data("x".utf8))
    }

    func testSlashKeysAreDistinctAndSafe() {
        let dir = tempDir()
        let s = FileStore(directory: dir)
        s.set(Data("1".utf8), "mutator/cache")
        s.set(Data("2".utf8), "evtruck/user_properties")
        s.set(Data("3".utf8), "session/number")
        s.set(Data("4".utf8), "mutator_cache")
        s.set(Data("5".utf8), "../escape")
        XCTAssertEqual(s.data("mutator/cache"), Data("1".utf8))
        XCTAssertEqual(s.data("evtruck/user_properties"), Data("2".utf8))
        XCTAssertEqual(s.data("session/number"), Data("3".utf8))
        XCTAssertEqual(s.data("mutator_cache"), Data("4".utf8))
        XCTAssertEqual(s.data("../escape"), Data("5".utf8))
        let parent = dir.deletingLastPathComponent()
        XCTAssertFalse(FileManager.default.fileExists(atPath: parent.appendingPathComponent("escape").path))
    }

    /// The storage gate's probe writes a file through `set`'s write path and reads it back.
    func testProbeReadsBackWhatItWrote() {
        let dir = tempDir().appendingPathComponent("Magnus", isDirectory: true)
        let s = FileStore(directory: dir)
        s.set(Data("keep".utf8), "identity/idfm")
        XCTAssertTrue(s.canReadAndWrite())
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("store%2Fprobe").path))
        XCTAssertEqual(s.data("identity/idfm"), Data("keep".utf8))
        XCTAssertTrue(FileStore(directory: tempDir().appendingPathComponent("new", isDirectory: true)).canReadAndWrite(),
                      "a storage that does not exist yet can be created: open")
    }

    /// The probe: a storage that cannot be written is closed, whatever is (not) stored in it.
    func testProbeFailsWhenTheStorageCannotBeWritten() throws {
        // The directory cannot be created.
        let blocked = tempDir().appendingPathComponent("Magnus", isDirectory: true)
        FileManager.default.createFile(atPath: blocked.path, contents: Data())
        XCTAssertFalse(FileStore(directory: blocked).canReadAndWrite())

        // The directory exists but the file cannot be written (as on a locked device): a non-empty directory
        // stands where the probe file goes.
        let dir = tempDir().appendingPathComponent("Magnus", isDirectory: true)
        let probe = dir.appendingPathComponent("store%2Fprobe", isDirectory: true)
        try FileManager.default.createDirectory(at: probe, withIntermediateDirectories: true)
        FileManager.default.createFile(atPath: probe.appendingPathComponent("x").path, contents: Data())
        XCTAssertFalse(FileStore(directory: dir).canReadAndWrite())
    }

    func testCorruptFileReadsAsMissing() throws {
        let dir = tempDir()
        let s = FileStore(directory: dir)
        s.put(["a": 1], "cfg")
        // truncate whatever file holds the key
        let files = try FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)
        XCTAssertEqual(files.count, 1)
        try Data("{".utf8).write(to: files[0])
        XCTAssertNil(s.get("cfg", as: [String: Int].self))
        s.put(["a": 2], "cfg")
        XCTAssertEqual(s.get("cfg", as: [String: Int].self), ["a": 2])
    }

    func testWrongTypeReadsAsNil() {
        let s = FileStore(directory: tempDir())
        s.put("text", "k")
        XCTAssertNil(s.get("k", as: [String: Int].self))
    }

    func testDefaultDirectoryEndsWithMagnus() {
        XCTAssertEqual(FileStore.defaultDirectory().lastPathComponent, "Magnus")
    }

    /// Every SDK file (FileStore, FileQueue, the storage gate's probe) is written atomically and, on iOS, with the
    /// `completeUntilFirstUserAuthentication` class whatever the app's default class is.
    func testSDKFilesAreWrittenAtomicallyWithTheirOwnProtectionClass() {
        let options = FileStore.writeOptions
        XCTAssertTrue(options.contains(.atomic))
        #if os(iOS)
        XCTAssertEqual(options.rawValue & Data.WritingOptions.fileProtectionMask.rawValue,
                       Data.WritingOptions.completeFileProtectionUntilFirstUserAuthentication.rawValue)
        #else
        XCTAssertEqual(options, .atomic)
        #endif
    }

    #if canImport(Darwin)
    func testDirectoryExcludedFromBackup() throws {
        let dir = tempDir()
        let s = FileStore(directory: dir)
        s.set(Data("x".utf8), "k")
        let v = try dir.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(v.isExcludedFromBackup, true)
    }
    #endif
}
