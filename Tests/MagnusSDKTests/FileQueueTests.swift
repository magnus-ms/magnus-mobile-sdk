import XCTest
@testable import MagnusSDK

final class FileQueueTests: XCTestCase {
    func testItemsSurviveReopenUntilRemoved() {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 10_000)
        q.enqueue(Data("a".utf8)); q.enqueue(Data("b".utf8))
        let taken = q.peek(maxItems: 100, maxBytes: 32_768)
        XCTAssertEqual(taken.count, 2)
        let reopened = FileQueue(directory: dir, cap: 10_000)   // process killed
        XCTAssertEqual(reopened.peek(maxItems: 100, maxBytes: 32_768).map(\.data), taken.map(\.data))
        reopened.remove(taken.map(\.id))
        XCTAssertEqual(FileQueue(directory: dir, cap: 10_000).count, 0)
    }

    func testPeekDoesNotRemove() {
        let q = FileQueue(directory: tempDir(), cap: 10)
        q.enqueue(Data("a".utf8))
        _ = q.peek(maxItems: 10, maxBytes: 100)
        XCTAssertEqual(q.count, 1)
        XCTAssertEqual(q.peek(maxItems: 10, maxBytes: 100).count, 1)
    }

    func testCapDropsOldest() {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 3)
        for i in 1...5 { q.enqueue(Data("\(i)".utf8)) }
        XCTAssertEqual(q.count, 3)
        XCTAssertEqual(q.peek(maxItems: 10, maxBytes: 1000).map { String(decoding: $0.data, as: UTF8.self) }, ["3", "4", "5"])
        XCTAssertEqual(FileQueue(directory: dir, cap: 3).count, 3)
    }

    func testReopenWithSmallerCapTrims() {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 10)
        for i in 1...5 { q.enqueue(Data("\(i)".utf8)) }
        let r = FileQueue(directory: dir, cap: 2)
        XCTAssertEqual(r.peek(maxItems: 10, maxBytes: 1000).map { String(decoding: $0.data, as: UTF8.self) }, ["4", "5"])
    }

    func testPeekRespectsItemsAndBytes() {
        let q = FileQueue(directory: tempDir(), cap: 100)
        for _ in 0..<3 { q.enqueue(Data(repeating: 0x61, count: 20_000)) }
        XCTAssertEqual(q.peek(maxItems: 100, maxBytes: 32_768).count, 1)   // first always taken
        XCTAssertEqual(q.peek(maxItems: 100, maxBytes: 40_000).count, 2)
        XCTAssertEqual(q.peek(maxItems: 100, maxBytes: 10).count, 1)
        XCTAssertEqual(q.peek(maxItems: 2, maxBytes: 1_000_000).count, 2)
        XCTAssertEqual(q.peek(maxItems: 0, maxBytes: 1_000_000).count, 0)
    }

    func testOrderAcrossReopen() {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 100)
        q.enqueue(Data("1".utf8)); q.enqueue(Data("2".utf8))
        let r = FileQueue(directory: dir, cap: 100)
        r.enqueue(Data("3".utf8))
        let items = r.peek(maxItems: 10, maxBytes: 1000)
        XCTAssertEqual(items.map { String(decoding: $0.data, as: UTF8.self) }, ["1", "2", "3"])
        XCTAssertEqual(items.map(\.id), items.map(\.id).sorted())
    }

    func testNumbersContinueAfterHighestEvenWhenQueueEmptied() {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 100)
        q.enqueue(Data("1".utf8)); q.enqueue(Data("2".utf8))
        let last = q.peek(maxItems: 10, maxBytes: 100).map(\.id).max() ?? 0
        q.enqueue(Data("3".utf8))
        let third = q.peek(maxItems: 10, maxBytes: 100).map(\.id).max() ?? 0
        XCTAssertGreaterThan(third, last)
    }

    func testFileNamesAreTwentyDigits() throws {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 100)
        q.enqueue(Data("1".utf8))
        let names = try FileManager.default.contentsOfDirectory(atPath: dir.path)
        XCTAssertEqual(names.count, 1)
        XCTAssertEqual(names[0].count, 20)
        XCTAssertTrue(names[0].allSatisfy { $0.isNumber })
    }

    private func texts(_ items: [QueuedItem]) -> [String] { items.map { String(decoding: $0.data, as: UTF8.self) } }
    private func itemURL(_ dir: URL, _ id: UInt64) -> URL { dir.appendingPathComponent(String(format: "%020llu", id)) }

    /// A missing or empty item file holds nothing to send: dropped, and the batch goes on.
    func testMissingOrEmptyItemIsDropped() throws {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 100)
        for i in 1...3 { q.enqueue(Data("\(i)".utf8)) }
        let ids = q.peek(maxItems: 10, maxBytes: 100).map(\.id)
        try FileManager.default.removeItem(at: itemURL(dir, ids[0]))
        try Data().write(to: itemURL(dir, ids[1]))
        XCTAssertEqual(texts(q.peek(maxItems: 10, maxBytes: 100)), ["3"])
        XCTAssertEqual(q.count, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: itemURL(dir, ids[1]).path))
    }

    /// Makes the item's file unreadable (a directory stands where the file is expected), as data protection would.
    private func breakItem(_ q: FileQueue, _ id: UInt64) throws {
        let file = q.url(id)
        try FileManager.default.removeItem(at: file)
        try FileManager.default.createDirectory(at: file, withIntermediateDirectories: false)
    }

    private func queueOf(_ dir: URL, _ items: [String]) -> (FileQueue, [UInt64]) {
        let q = FileQueue(directory: dir, cap: 100)
        for t in items { q.enqueue(Data(t.utf8)) }
        return (q, q.peek(maxItems: 100, maxBytes: 1 << 20).map(\.id))
    }

    /// An item that exists but cannot be read is dropped once a later item reads.
    func testPeekDropsUnreadableHeadWhenALaterItemReads() throws {
        let warnings = Warnings()
        Log.testSink = { warnings.append($0) }
        defer { Log.testSink = nil }
        let dir = tempDir()
        let (q, ids) = queueOf(dir, ["a", "b", "c"])
        try breakItem(q, ids[0])
        XCTAssertEqual(texts(q.peek(maxItems: 10, maxBytes: 1 << 20)), ["b", "c"])
        XCTAssertEqual(q.count, 2)
        XCTAssertFalse(FileManager.default.fileExists(atPath: itemURL(dir, ids[0]).path))
        XCTAssertEqual(warnings.count(containing: "unreadable"), 1)
    }

    func testPeekDropsAnUnreadableItemBetweenReadableOnes() throws {
        let dir = tempDir()
        let (q, ids) = queueOf(dir, ["a", "b", "c"])
        try breakItem(q, ids[1])
        XCTAssertEqual(texts(q.peek(maxItems: 10, maxBytes: 1 << 20)), ["a", "c"])
        XCTAssertEqual(q.count, 2)
    }

    /// While nothing after them reads (a device-wide failure, e.g. locked storage) nothing is dropped.
    func testPeekKeepsUnreadableItemsWhenNothingAfterReads() throws {
        let dir = tempDir()
        let (q, ids) = queueOf(dir, ["a", "b"])
        try breakItem(q, ids[0])
        try breakItem(q, ids[1])
        let warnings = Warnings()
        Log.testSink = { warnings.append($0) }
        defer { Log.testSink = nil }
        XCTAssertTrue(q.peek(maxItems: 10, maxBytes: 1 << 20).isEmpty)
        XCTAssertEqual(warnings.all.count, 1, "one warning per peek, not one per item")
        XCTAssertEqual(warnings.count(containing: "2 item(s) cannot be read now"), 1)
        XCTAssertEqual(warnings.count(containing: "kept"), 1)
        XCTAssertEqual(q.count, 2)
        for id in ids { XCTAssertTrue(FileManager.default.fileExists(atPath: itemURL(dir, id).path)) }
        XCTAssertEqual(FileQueue(directory: dir, cap: 100).count, 2, "kept across a restart")

        // Readable again (the device was unlocked).
        for id in ids {
            try FileManager.default.removeItem(at: itemURL(dir, id))
            try Data("x".utf8).write(to: itemURL(dir, id))
        }
        XCTAssertEqual(texts(q.peek(maxItems: 10, maxBytes: 1 << 20)), ["x", "x"])
    }

    /// The readable item that triggers the drop may itself end the batch on `maxBytes`; the drop still happens.
    func testUnreadableItemIsDroppedEvenWhenTheReadableOneEndsTheBatchOnBytes() throws {
        let dir = tempDir()
        let (q, ids) = queueOf(dir, ["a", "bb", "cc"])
        try breakItem(q, ids[0])
        XCTAssertEqual(texts(q.peek(maxItems: 10, maxBytes: 3)), ["bb"])
        XCTAssertEqual(q.count, 2)
        XCTAssertFalse(FileManager.default.fileExists(atPath: q.url(ids[0]).path))
    }

    /// A readable head with an unreadable tail: nothing reads after the tail, so it is kept.
    func testUnreadableTailIsKept() throws {
        let dir = tempDir()
        let (q, ids) = queueOf(dir, ["a", "b"])
        try breakItem(q, ids[1])
        XCTAssertEqual(texts(q.peek(maxItems: 10, maxBytes: 1 << 20)), ["a"])
        XCTAssertEqual(q.count, 2)
        XCTAssertTrue(FileManager.default.fileExists(atPath: q.url(ids[1]).path))
    }

    func testPeekOneSkipsAnUnreadableHead() throws {
        let dir = tempDir()
        let (q, ids) = queueOf(dir, ["a", "b"])
        try breakItem(q, ids[0])
        XCTAssertEqual(q.peekOne(lookAhead: 8).map { String(decoding: $0.data, as: UTF8.self) }, "b")
        XCTAssertEqual(q.count, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: q.url(ids[0]).path))
    }

    /// Unreadable items that are still waiting count toward `maxItems` (dropped files are deleted, so they count once).
    func testUnreadableItemsCountTowardMaxItems() throws {
        let dir = tempDir()
        let (q, ids) = queueOf(dir, ["a", "b", "c"])
        try breakItem(q, ids[0])
        try breakItem(q, ids[1])
        XCTAssertTrue(q.peek(maxItems: 2, maxBytes: 1 << 20).isEmpty)
        XCTAssertEqual(q.count, 3)
        XCTAssertEqual(texts(q.peek(maxItems: 3, maxBytes: 1 << 20)), ["c"])
        XCTAssertEqual(q.count, 1)
    }

    /// As on a locked device: a file the process may not read is kept. Skipped where permissions do not block reads
    /// (running as root, e.g. the Linux container).
    func testItemWithoutReadPermissionIsKept() throws {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 100)
        q.enqueue(Data("1".utf8))
        let id = try XCTUnwrap(q.peek(maxItems: 1, maxBytes: 100).first?.id)
        let file = itemURL(dir, id)
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: file.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path) }
        try XCTSkipIf(FileManager.default.isReadableFile(atPath: file.path), "permissions do not block reads here")
        XCTAssertTrue(q.peek(maxItems: 10, maxBytes: 100).isEmpty)
        XCTAssertEqual(q.count, 1)
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path))
    }

    func testStrayFilesIgnoredAndTmpCleaned() throws {
        let dir = tempDir()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try Data("x".utf8).write(to: dir.appendingPathComponent("notes.txt"))
        try Data("x".utf8).write(to: dir.appendingPathComponent("00000000000000000007.tmp"))
        let q = FileQueue(directory: dir, cap: 100)
        XCTAssertEqual(q.count, 0)
        q.enqueue(Data("a".utf8))
        XCTAssertEqual(q.peek(maxItems: 1, maxBytes: 10).first?.id, 1)
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.appendingPathComponent("00000000000000000007.tmp").path))
    }

    func testRemoveUnknownIdsIsHarmless() {
        let q = FileQueue(directory: tempDir(), cap: 10)
        q.enqueue(Data("a".utf8))
        q.remove([999, 1000])
        XCTAssertEqual(q.count, 1)
        q.remove([])
        XCTAssertEqual(q.count, 1)
    }
}
