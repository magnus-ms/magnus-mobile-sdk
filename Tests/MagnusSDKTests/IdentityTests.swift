import XCTest
@testable import MagnusSDK

final class IdentityTests: XCTestCase {
    func testIdfmIsStableLowercaseUUID() throws {
        let store = InMemoryStore()
        let a = try Identity(store: store).idfm
        XCTAssertNotNil(UUID(uuidString: a)); XCTAssertEqual(a, a.lowercased())
        XCTAssertEqual(try Identity(store: store).idfm, a)
        XCTAssertEqual(store.get("identity/idfm", as: String.self), a)
    }

    func testExistingIdfmIsNeverReplaced() throws {
        let store = InMemoryStore()
        store.put("not-a-uuid", "identity/idfm")
        XCTAssertEqual(try Identity(store: store).idfm, "not-a-uuid")
        XCTAssertEqual(store.get("identity/idfm", as: String.self), "not-a-uuid")
    }

    func testEmptyStoredIdfmIsReplacedAndPersisted() throws {
        let store = InMemoryStore()
        store.put("", "identity/idfm")
        let id = try Identity(store: store).idfm
        XCTAssertNotNil(UUID(uuidString: id))
        XCTAssertEqual(try Identity(store: store).idfm, id)
    }

    func testSettersPersistAndEmptyBecomesNil() throws {
        let store = InMemoryStore(); let id = try Identity(store: store)
        id.uid = "u1"; id.adjustId = "a1"; id.appsFlyerId = "f1"
        let again = try Identity(store: store)
        XCTAssertEqual(again.uid, "u1"); XCTAssertEqual(again.adjustId, "a1"); XCTAssertEqual(again.appsFlyerId, "f1")
        again.uid = ""; again.adjustId = nil; again.appsFlyerId = ""
        let third = try Identity(store: store)
        XCTAssertNil(third.uid); XCTAssertNil(third.adjustId); XCTAssertNil(third.appsFlyerId)
    }

    func testAttributionNilUntilSetAndEmptyIsOrganic() throws {
        let store = InMemoryStore(); let id = try Identity(store: store)
        XCTAssertNil(id.attribution)
        id.attribution = Attribution(source: "", campaignId: "")
        XCTAssertEqual(id.attribution, Attribution(source: nil, campaignId: nil))
        XCTAssertEqual(try Identity(store: store).attribution, Attribution(source: nil, campaignId: nil))
        id.attribution = Attribution(source: "fb", campaignId: "c1")
        XCTAssertEqual(try Identity(store: store).attribution, Attribution(source: "fb", campaignId: "c1"))
    }

    /// Values are read once, at init; getters never touch the disk, so ids do not go blank while the files
    /// cannot be read. A setter updates memory even when the write fails.
    func testValuesAreReadOnceAndKeptInMemory() throws {
        final class LockableStore: KeyValueStore {
            var storage: [String: Data] = [:]
            var locked = false
            private(set) var reads = 0
            func data(_ key: String) -> Data? { reads += 1; return locked ? nil : storage[key] }
            func set(_ data: Data?, _ key: String) { if !locked { storage[key] = data } }
        }
        let store = LockableStore()
        let first = try Identity(store: store)
        first.uid = "u1"; first.adjustId = "a1"; first.appsFlyerId = "f1"
        first.attribution = Attribution(source: "fb", campaignId: "c1")

        let id = try Identity(store: store)
        let readsAtInit = store.reads
        store.locked = true
        XCTAssertEqual(id.idfm, first.idfm)
        XCTAssertEqual(id.uid, "u1")
        XCTAssertEqual(id.adjustId, "a1")
        XCTAssertEqual(id.appsFlyerId, "f1")
        XCTAssertEqual(id.attribution, Attribution(source: "fb", campaignId: "c1"))
        XCTAssertEqual(store.reads, readsAtInit, "getters never read the store")

        id.uid = ""; id.adjustId = "a2"; id.appsFlyerId = nil
        id.attribution = Attribution(source: "", campaignId: "c2")
        XCTAssertNil(id.uid)
        XCTAssertEqual(id.adjustId, "a2")
        XCTAssertNil(id.appsFlyerId)
        XCTAssertEqual(id.attribution, Attribution(source: nil, campaignId: "c2"))
        XCTAssertEqual(store.reads, readsAtInit)

        store.locked = false
        id.uid = "u3"; id.attribution = nil
        let reread = try Identity(store: store)
        XCTAssertEqual(reread.uid, "u3", "setters write through")
        XCTAssertNil(reread.attribution)
    }

    /// An `idfm` that exists but cannot be read is never replaced: init throws and the path is left alone.
    func testUnreadableIdfmThrowsAndIsKept() throws {
        let dir = tempDir()
        let store = FileStore(directory: dir)
        let path = try XCTUnwrap(store.fileURL("identity/idfm"))
        try FileManager.default.createDirectory(at: path, withIntermediateDirectories: true)
        XCTAssertThrowsError(try Identity(store: store))
        var isDir: ObjCBool = false
        XCTAssertTrue(FileManager.default.fileExists(atPath: path.path, isDirectory: &isDir))
        XCTAssertTrue(isDir.boolValue, "nothing was written over the unreadable path")
    }

    /// Content that reads but is not a non-empty JSON string cannot be recovered: a new `idfm`, with a warning.
    func testCorruptIdfmIsReminted() throws {
        let warnings = Warnings()
        Log.testSink = { warnings.append($0) }
        defer { Log.testSink = nil }
        let store = FileStore(directory: tempDir())
        store.set(Data("not json".utf8), "identity/idfm")
        let id = try Identity(store: store).idfm
        XCTAssertEqual(id.count, 36)
        XCTAssertEqual(id, id.lowercased())
        XCTAssertEqual(store.get("identity/idfm", as: String.self), id)
        XCTAssertEqual(warnings.count(containing: "corrupt"), 1)
    }

    /// Ids kept in memory, with real files: an id file that becomes unreadable (a directory stands where it was)
    /// after init.
    func testIdsSurviveUnreadableFiles() throws {
        let dir = tempDir()
        let store = FileStore(directory: dir)
        let first = try Identity(store: store)
        first.uid = "u1"
        first.attribution = Attribution(source: "fb", campaignId: nil)
        let id = try Identity(store: store)
        for name in ["identity%2Fuid", "identity%2Fattribution"] {
            let file = dir.appendingPathComponent(name)
            try FileManager.default.removeItem(at: file)
            try FileManager.default.createDirectory(at: file, withIntermediateDirectories: false)
        }
        XCTAssertEqual(id.uid, "u1")
        XCTAssertEqual(id.attribution, Attribution(source: "fb", campaignId: nil))
    }
}

final class DeviceInfoTests: XCTestCase {
    func testLocaleSplit() {
        func s(_ t: String?) -> (String, String) { let r = DeviceLocale.split(t, fallbackRegion: "ZZ"); return (r.language, r.country) }
        XCTAssertTrue(s("en-US") == ("en", "US"))
        XCTAssertTrue(s("zh-Hans-CN") == ("zh", "CN"))
        XCTAssertTrue(s("pt_BR") == ("pt", "BR"))
        XCTAssertTrue(s("es-419") == ("es", "419"))
        XCTAssertTrue(s("de") == ("de", "ZZ"))
        XCTAssertTrue(s("zh-Hans") == ("zh", "ZZ"))
        XCTAssertTrue(s(nil) == ("", "ZZ"))
    }

    func testDeviceModels() {
        XCTAssertEqual(DeviceModels.marketingName("iPhone14,5"), "iPhone 13")
        XCTAssertEqual(DeviceModels.marketingName("iPad13,1"), "iPad Air (4th generation)")
        XCTAssertEqual(DeviceModels.marketingName("iPhone8,1"), "iPhone 6s")
        XCTAssertEqual(DeviceModels.marketingName("iPhone8,2"), "iPhone 6s Plus")
        XCTAssertEqual(DeviceModels.marketingName("iPhone8,4"), "iPhone SE")
        XCTAssertEqual(DeviceModels.marketingName("iPod9,1"), "iPod Touch 7")
        XCTAssertEqual(DeviceModels.marketingName("iPad5,3"), "iPad Air 2")
        XCTAssertEqual(DeviceModels.marketingName("iPhone99,9"), "iPhone99,9")
        XCTAssertEqual(DeviceModels.marketingName(""), "")
    }

    func testSystemProviderHasAllKeys() {
        let p = SystemDeviceInfo(appVersion: "1.2.3")
        let keys: Set<String> = ["app_version", "os_version", "device_type", "device_vendor", "device_model", "device_vid", "device_locale", "device_country"]
        XCTAssertEqual(Set(p.props.keys), keys)
        XCTAssertEqual(p.props["device_vendor"], "Apple")
        XCTAssertEqual(p.props["app_version"], "1.2.3")
    }

    #if canImport(UIKit)
    func testSystemDeviceInfoOnSimulator() {
        let p = SystemDeviceInfo(appVersion: nil)
        XCTAssertEqual(p.props["device_vendor"], "Apple")
        XCTAssertFalse((p.props["device_vid"] ?? "").isEmpty)
        XCTAssertNotNil(UUID(uuidString: p.idfv()))
    }
    #endif
}
