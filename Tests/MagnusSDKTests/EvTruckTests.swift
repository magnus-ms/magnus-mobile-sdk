import XCTest
@testable import MagnusSDK

final class EvTruckTests: XCTestCase {
    private let eventPath = "/collector/event"
    private let propsPath = "/collector/user-property"

    func testEventBatchShape() {
        let h = harness()
        h.ev.start(); h.ev.track("paywall_open", ["p": .number(1)]); h.sched.advance(4)
        let body = h.http.bodies(path: eventPath).last!
        XCTAssertEqual(body["platform"], .string("ios")); XCTAssertEqual(body["session_id"], .number(42))
        XCTAssertEqual(body["idfm"], .string(h.identity.idfm))
        XCTAssertEqual(body["idfa"], .string("")); XCTAssertEqual(body["idfv"], .string("IDFV"))
        XCTAssertEqual(body["uid"], .null); XCTAssertEqual(body["adjust_uid"], .string(""))
        XCTAssertNil(body["appsflyer_uid"])
        XCTAssertEqual(body["app_version"], .string("1.2.3")); XCTAssertEqual(body["os_version"], .string("17.4"))
        XCTAssertEqual(body["sdk_version"], .string(MagnusVersion.current))
        let e = body["events"]?.arrayValue?.first
        XCTAssertEqual(body["events"]?.arrayValue?.count, 1)
        XCTAssertEqual(e?["event_name"], .string("paywall_open")); XCTAssertNotNil(e?["event_time_ms"])
        XCTAssertEqual(e?["event_params"], .object(["p": .number(1)]))
        XCTAssertNil(e?["kind"], "the queue's own field is not sent")
        if case .object(let o)? = e { XCTAssertEqual(Set(o.keys), ["event_name", "event_time_ms", "event_params"]) }
        if case .object(let o) = body {
            XCTAssertEqual(Set(o.keys), ["platform", "idfm", "idfa", "idfv", "uid", "adjust_uid", "app_version",
                                         "os_version", "sdk_version", "session_id", "events"])
        }
        let r = h.http.requests[h.http.indices(path: eventPath)[0]]
        XCTAssertEqual(r.url.absoluteString, "https://evtruck.magnus.ms/collector/event")
        XCTAssertEqual(r.method, "POST")
        XCTAssertEqual(r.headers["Content-Type"], "application/json")
        XCTAssertEqual(h.http.requests.last?.headers["Authorization"], "Bearer TOKEN")
    }

    func testEventTimeIsWholeMillisecondsAtTrack() {
        let h = harness()
        h.sched.time = 1_700_000_000_123.75
        h.ev.track("e", [:])
        XCTAssertEqual(h.queuedItems.first?["event_time_ms"], .number(1_700_000_000_123))
        XCTAssertEqual(h.queuedEvents.first?.params, [:])
    }

    /// The facade passes the time of the public call; it is stored as whole milliseconds.
    func testEventTimeGivenByTheCaller() {
        let h = harness()
        h.ev.track("e", [:], timeMs: 1_600_000_000_456.7)
        XCTAssertEqual(h.queuedItems.first?["event_time_ms"], .number(1_600_000_000_456))
    }

    func testNothingIsSentBeforeTheFirstTick() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:])
        h.sched.advance(3)
        XCTAssertTrue(h.http.requests.isEmpty)
        h.sched.advance(1)
        XCTAssertEqual(h.http.requests.count, 2, "events and user properties go out together")
    }

    func testTicksEvery4Seconds() {
        let h = harness()
        h.ev.start(); h.sched.advance(4); h.http.respondAll(http200)
        h.ev.track("a", [:])
        h.sched.advance(3); XCTAssertEqual(h.http.bodies(path: eventPath).count, 0)
        h.sched.advance(1); XCTAssertEqual(h.http.bodies(path: eventPath).count, 1)
        h.http.respondAll(http200)
        h.ev.track("b", [:])
        h.sched.advance(3); XCTAssertEqual(h.http.bodies(path: eventPath).count, 1)
        h.sched.advance(1); XCTAssertEqual(h.http.bodies(path: eventPath).count, 2)
    }

    func testUserPropsSendOnlyDiffAndDeviceProps() {
        let h = harness()
        h.ev.start(); h.sched.advance(4)
        let first = h.http.bodies(path: propsPath)
        XCTAssertEqual(first.count, 1)
        XCTAssertTrue(h.http.bodies(path: eventPath).isEmpty, "no events part without events")
        guard case .object(let up)? = first.first?["user_properties"] else { return XCTFail("no user_properties") }
        XCTAssertEqual(up["__last_session__"], .string("1700000000000"))
        XCTAssertEqual(up["__sdk_version__"], .string(MagnusVersion.current))
        XCTAssertEqual(up["__sdk_name__"], .string("magnus-ios"))
        let device: [String: String] = ["__app_version__": "1.2.3", "__os_version__": "17.4", "__device_type__": "phone",
                                        "__device_vendor__": "Apple", "__device_model__": "iPhone 15 Pro",
                                        "__device_vid__": "iPhone16,1", "__device_locale__": "en", "__device_country__": "US"]
        for (k, v) in device { XCTAssertEqual(up[k], .string(v), k) }
        XCTAssertEqual(up.count, device.count + 3)
        XCTAssertEqual(first.first?["platform"], .string("ios"))
        XCTAssertEqual(first.first?["session_id"], .number(42))
        XCTAssertNil(h.store.data("evtruck/user_properties"), "the accepted set is saved only after a 2xx")
        h.http.respondAll(http200)
        XCTAssertEqual(h.store.get("evtruck/user_properties", as: [String: JSONValue].self), up)

        h.ev.setUserProperty("plan", .string("pro"))
        h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: propsPath).last?["user_properties"], .object(["plan": .string("pro")]))
        h.http.respondAll(http200)

        h.ev.setUserProperty("plan", .string("pro"))
        h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: propsPath).count, 2, "an unchanged value is not sent again")
        XCTAssertTrue(h.queuedItems.isEmpty, "the item is consumed without a request")

        h.device.props["app_version"] = "1.2.4"
        h.ev.setUserProperty("plan", .string("max"))
        h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: propsPath).last?["user_properties"],
                       .object(["plan": .string("max"), "__app_version__": .string("1.2.4")]))
    }

    func testPropsDiffAgainstAcceptedSetSurvivesRestart() {
        let h = harness()
        h.ev.start(); h.sched.advance(4); h.http.respondAll(http200)
        // A new process with the same store: only the new __last_session__ differs.
        let q = FileQueue(directory: tempDir(), cap: 10_000)
        let ev2 = EvTruck(token: "TOKEN", store: h.store, queue: q, http: h.http, scheduler: h.sched, identity: h.identity,
                          device: h.device, userProps: h.userProps, sessionId: 7, mmpIdTimeout: 0)
        h.sched.advance(10)
        ev2.start(); h.sched.advance(4)
        let last = h.http.bodies(path: propsPath).last
        XCTAssertEqual(last?["session_id"], .number(7))
        XCTAssertEqual(last?["user_properties"], .object(["__last_session__": .string("1700000014000")]))
    }

    func testLastPropertyValueInABatchWins() {
        let h = harness()
        h.ev.setUserProperty("a", .string("1"))
        h.ev.setUserProperty("a", .string("2"))
        h.ev.start(); h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: propsPath).last?["user_properties"]?["a"], .string("2"))
    }

    func testPropsNotAcceptedAreResentAndStoredSetUnchanged() {
        let h = harness()
        h.ev.start(); h.sched.advance(4)
        h.http.respondAll(.failure(.status(503)))
        XCTAssertNil(h.store.data("evtruck/user_properties"))
        XCTAssertEqual(h.queuedProps.keys.sorted(), ["__last_session__"])
        h.sched.advance(8)
        XCTAssertEqual(h.http.bodies(path: propsPath).count, 2)
        XCTAssertEqual(h.http.bodies(path: propsPath)[1]["user_properties"], h.http.bodies(path: propsPath)[0]["user_properties"])
    }

    func testPermanentlyRejectedPropsAreDroppedAndNotRecordedAsAccepted() {
        let h = harness()
        h.ev.start(); h.sched.advance(4)
        h.http.respondAll(.failure(.status(422)))
        XCTAssertTrue(h.queuedItems.isEmpty)
        XCTAssertNil(h.store.data("evtruck/user_properties"))
        h.ev.setUserProperty("a", .string("x"))
        h.sched.advance(4)
        guard case .object(let up)? = h.http.bodies(path: propsPath).last?["user_properties"] else { return XCTFail() }
        XCTAssertEqual(up["a"], .string("x"))
        XCTAssertNotNil(up["__sdk_name__"], "device props are still unconfirmed, so they are sent again")
    }

    func testItemsRemovedOnlyAfterSuccess() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        XCTAssertEqual(h.http.requests.count, 2)
        XCTAssertEqual(FileQueue(directory: h.queueDir, cap: 10_000).count, 2, "in flight: still on disk")
        h.http.respond(h.http.indices(path: eventPath)[0], http200)
        XCTAssertEqual(h.queuedEvents.count, 0)
        XCTAssertEqual(h.queuedProps.count, 1, "each part is removed on its own response")
        h.http.respond(h.http.indices(path: propsPath)[0], http200)
        XCTAssertEqual(FileQueue(directory: h.queueDir, cap: 10_000).count, 0)
    }

    func testUnconfirmedBatchIsResentByTheNextProcess() {
        let h = harness()
        h.ev.track("e", [:]); h.ev.start(); h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: eventPath).count, 1)
        // The process dies here. The next one opens the same directory.
        let ev2 = EvTruck(token: "TOKEN", store: h.store, queue: FileQueue(directory: h.queueDir, cap: 10_000), http: h.http,
                          scheduler: h.sched, identity: h.identity, device: h.device, userProps: h.userProps,
                          sessionId: 1, mmpIdTimeout: 0)
        ev2.start(); h.sched.advance(4)
        let events = h.http.bodies(path: eventPath)
        XCTAssertEqual(events.count, 2)
        XCTAssertEqual(events[1]["events"]?.arrayValue?.first?["event_name"], .string("e"))
    }

    func testOneSendInFlight() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        XCTAssertEqual(h.http.requests.count, 2)
        h.ev.track("f", [:])
        h.sched.advance(60)
        XCTAssertEqual(h.http.requests.count, 2, "nothing new while a batch is in flight")
        h.http.respond(h.http.indices(path: eventPath)[0], http200)
        h.sched.advance(60)
        XCTAssertEqual(h.http.requests.count, 2, "the next tick waits for both parts")
        h.http.respond(h.http.indices(path: propsPath)[0], http200)
        h.sched.advance(3); XCTAssertEqual(h.http.requests.count, 2)
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 3)
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["events"]?.arrayValue?.first?["event_name"], .string("f"))
    }

    func testBackoffAndPermanentDrop() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        h.http.respond(h.http.indices(path: propsPath)[0], http200)
        h.http.respond(h.http.indices(path: eventPath)[0], .failure(.status(500)))
        h.sched.advance(7); XCTAssertEqual(h.http.requests.count, 2)
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 3)
        XCTAssertEqual(h.http.requests.last?.url.path, eventPath)
        h.http.respond(2, .failure(.transport("offline")))
        h.sched.advance(15); XCTAssertEqual(h.http.requests.count, 3)
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 4)
        h.http.respond(3, .failure(.status(400)))
        XCTAssertTrue(h.queuedItems.isEmpty, "400: dropped")

        h.ev.track("g", [:])
        h.sched.advance(4); XCTAssertEqual(h.http.requests.count, 5, "the drop reset the counter: back to 4 s")
        h.http.respond(4, .failure(.status(429)))
        XCTAssertEqual(h.queuedEvents.map(\.name), ["g"], "429: kept")
        h.sched.advance(7); XCTAssertEqual(h.http.requests.count, 5)
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 6)
        h.http.respond(5, .failure(.status(408)))
        XCTAssertEqual(h.queuedEvents.map(\.name), ["g"], "408: kept")
        h.sched.advance(16); XCTAssertEqual(h.http.requests.count, 7)
        h.http.respond(6, http200)
        XCTAssertTrue(h.queuedItems.isEmpty)
    }

    func testFailureOfOnePartBacksOffBoth() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        h.http.respond(h.http.indices(path: eventPath)[0], http200)
        h.http.respond(h.http.indices(path: propsPath)[0], .failure(.status(500)))
        h.ev.track("f", [:])
        h.sched.advance(7); XCTAssertEqual(h.http.requests.count, 2)
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 4)
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["events"]?.arrayValue?.map { $0["event_name"] }, [.string("f")])
    }

    func testBatchLimits() {
        let h = harness()
        for i in 0..<250 { h.ev.track("e\(i)", [:]) }
        h.ev.start(); h.sched.advance(4)
        XCTAssertEqual(h.http.requests.count, 1)
        XCTAssertEqual(h.http.bodies(path: eventPath)[0]["events"]?.arrayValue?.count, 100)
        XCTAssertEqual(h.http.bodies(path: eventPath)[0]["events"]?.arrayValue?.first?["event_name"], .string("e0"))
        h.http.respondAll(http200)
        h.sched.advance(0)
        XCTAssertEqual(h.http.requests.count, 2, "a backlog of a full batch or more is sent right away")
        h.http.respondAll(http200)
        h.sched.advance(3)
        XCTAssertEqual(h.http.requests.count, 2, "less than a full batch left: wait for the tick")
        h.sched.advance(1)
        XCTAssertEqual(h.http.requests.count, 4)
        let events = h.http.bodies(path: eventPath)
        XCTAssertEqual(events.map { $0["events"]?.arrayValue?.count ?? 0 }, [100, 100, 50])
        XCTAssertEqual(events[2]["events"]?.arrayValue?.last?["event_name"], .string("e249"))

        let big = harness()
        let chunk = String(repeating: "x", count: 10_000)
        for i in 0..<5 { big.ev.track("big\(i)", ["s": .string(chunk)]) }
        big.ev.start(); big.sched.advance(4)
        XCTAssertEqual(big.http.bodies(path: eventPath)[0]["events"]?.arrayValue?.count, 3, "at most 32 768 bytes per batch")
    }

    func testOversizedEventDropped() {
        let h = harness()
        h.ev.track("big", ["s": .string(String(repeating: "a", count: 40_000))])
        XCTAssertTrue(h.queuedItems.isEmpty)
        XCTAssertNil(h.userProps.counters["big"])
        h.ev.track("almost", ["s": .string(String(repeating: "a", count: 32_000))])
        XCTAssertEqual(h.queuedEvents.map(\.name), ["almost"])
        XCTAssertFalse(h.ev.setUserProperty("big", .string(String(repeating: "a", count: 40_000))))
        XCTAssertNil(h.queuedProps["big"])
        XCTAssertNil(h.userProps.all["big"])
    }

    func testEmptyEventNameIgnored() {
        let h = harness()
        h.ev.track("", ["a": .number(1)])
        XCTAssertTrue(h.queuedItems.isEmpty)
        XCTAssertTrue(h.userProps.counters.isEmpty)
    }

    func testSetUserPropertyConversions() {
        let h = harness()
        XCTAssertTrue(h.ev.setUserProperty("s", .string("v")))
        XCTAssertTrue(h.ev.setUserProperty("i", .number(5)))
        XCTAssertTrue(h.ev.setUserProperty("d", .number(1.5)))
        XCTAssertTrue(h.ev.setUserProperty("big", .number(1e21)))
        XCTAssertTrue(h.ev.setUserProperty("t", .bool(true)))
        XCTAssertTrue(h.ev.setUserProperty("f", .bool(false)))
        XCTAssertTrue(h.ev.setUserProperty("n", .null))
        XCTAssertFalse(h.ev.setUserProperty("o", .object(["a": .number(1)])))
        XCTAssertFalse(h.ev.setUserProperty("a", .array([.number(1)])))
        XCTAssertFalse(h.ev.setUserProperty("", .string("x")))
        XCTAssertEqual(h.queuedProps, ["s": .string("v"), "i": .string("5"), "d": .string("1.5"), "big": .string("1e+21"),
                                       "t": .string("true"), "f": .string("false"), "n": .string("")])
        // Local props (Mutator segments) keep numbers as numbers; bool and null are converted as in RN.
        XCTAssertEqual(h.userProps.all["i"], .number(5))
        XCTAssertEqual(h.userProps.all["t"], .string("true"))
        XCTAssertEqual(h.userProps.all["n"], .string(""))
        XCTAssertNil(h.userProps.all["o"]); XCTAssertNil(h.userProps.all["a"])
    }

    func testHeaderIsBuiltAtSendTime() {
        let h = harness()
        h.ev.track("e", [:])
        h.identity.uid = "user-1"; h.identity.adjustId = "adj-1"; h.device.idfaValue = "IDFA-1"
        h.ev.start(); h.sched.advance(4)
        let body = h.http.bodies(path: eventPath).last
        XCTAssertEqual(body?["uid"], .string("user-1"))
        XCTAssertEqual(body?["adjust_uid"], .string("adj-1"))
        XCTAssertEqual(body?["idfa"], .string("IDFA-1"))
        XCTAssertEqual(h.http.bodies(path: propsPath).last?["uid"], .string("user-1"))
    }

    func testWaitsForMmpIdThenSendsWithout() {
        let h = harness(mmpIdTimeout: 8)
        h.ev.start(); h.ev.track("e", [:])
        h.sched.advance(7); h.ev.flush()
        XCTAssertTrue(h.http.requests.isEmpty, "no request while waiting for an MMP id")
        h.sched.advance(1)
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["adjust_uid"], .string(""))
        h.http.respondAll(http200)
        h.ev.track("f", [:])
        h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: eventPath).count, 2, "then the normal 4 s ticks")
    }

    func testMmpIdEndsTheWaitAtOnce() {
        let h = harness(mmpIdTimeout: 8)
        h.ev.start(); h.ev.track("e", [:])
        h.sched.advance(3)
        h.ev.mmpIdChanged()
        XCTAssertTrue(h.http.requests.isEmpty, "a call without a stored id does not end the wait")
        h.identity.adjustId = "adj"; h.ev.mmpIdChanged()
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["adjust_uid"], .string("adj"))
        XCTAssertEqual(h.http.requests.count, 2)
        h.http.respondAll(http200)
        h.sched.advance(5)
        XCTAssertEqual(h.http.requests.count, 2, "the timeout no longer fires a send")
    }

    func testAppsFlyerIdAlsoEndsTheWait() {
        let h = harness(mmpIdTimeout: 8)
        h.ev.start(); h.ev.track("e", [:])
        h.sched.advance(1)
        h.identity.appsFlyerId = "af"; h.ev.mmpIdChanged()
        let body = h.http.bodies(path: eventPath).last
        XCTAssertEqual(body?["appsflyer_uid"], .string("af"))
        XCTAssertEqual(body?["adjust_uid"], .string(""))
    }

    func testNoWaitWhenMmpIdStored() {
        let h = harness(mmpIdTimeout: 8)
        h.identity.adjustId = "adj"
        h.ev.start(); h.ev.track("e", [:])
        h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["adjust_uid"], .string("adj"))
    }

    func testAppsflyerOnlyAfterSet() {
        let h = harness()
        h.ev.start(); h.ev.track("a", [:]); h.sched.advance(4)
        XCTAssertNil(h.http.bodies(path: eventPath).last?["appsflyer_uid"])
        h.http.respondAll(http200)
        h.identity.appsFlyerId = "af"
        h.ev.track("b", [:]); h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["appsflyer_uid"], .string("af"))
    }

    func testFlushSendsNow() {
        let h = harness()
        h.ev.flush()
        XCTAssertTrue(h.http.requests.isEmpty, "nothing before start")
        h.ev.start(); h.ev.track("e", [:])
        h.ev.flush()
        XCTAssertEqual(h.http.requests.count, 2)
        h.http.respondAll(http200)
        h.ev.track("f", [:])
        h.sched.advance(3); XCTAssertEqual(h.http.requests.count, 2)
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 3, "the tick cycle continues after a flush")
    }

    func testFlushDuringInFlightSendsRightAfterIt() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        h.ev.track("f", [:])
        h.ev.flush()
        XCTAssertEqual(h.http.requests.count, 2, "still one batch at a time")
        h.http.respondAll(http200)
        h.sched.advance(0)
        XCTAssertEqual(h.http.requests.count, 3)
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["events"]?.arrayValue?.first?["event_name"], .string("f"))
        h.http.respondAll(http200)
        h.ev.track("g", [:])
        h.sched.advance(3); XCTAssertEqual(h.http.requests.count, 3, "the request is used up: back to 4 s ticks")
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 4)
    }

    func testFlushDuringInFlightThenFailureBacksOff() {
        let h = harness()
        h.ev.start(); h.sched.advance(4)
        h.ev.flush()
        h.http.respondAll(.failure(.status(500)))
        h.sched.advance(7); XCTAssertEqual(h.http.requests.count, 1)
        h.sched.advance(1); XCTAssertEqual(h.http.requests.count, 2)
    }

    func testFlushDuringBackoffRetriesNow() {
        let h = harness()
        h.ev.start(); h.sched.advance(4)
        h.http.respondAll(.failure(.status(500)))
        h.ev.flush()
        XCTAssertEqual(h.http.requests.count, 2)
    }

    func testSecondStartIgnored() {
        let h = harness()
        h.ev.start(); h.sched.advance(1); h.ev.start()
        XCTAssertEqual(h.queuedItems.count, 1, "one __last_session__")
        h.sched.advance(3)
        XCTAssertEqual(h.http.requests.count, 1)
        h.sched.advance(4)
        XCTAssertEqual(h.http.requests.count, 1)
    }

    func testCorruptQueueItemsAreDropped() {
        let dir = tempDir()
        let q = FileQueue(directory: dir, cap: 10_000)
        q.enqueue(Data("not json".utf8))
        q.enqueue(Data("{\"kind\":\"other\"}".utf8))
        q.enqueue(Data("{\"kind\":\"prop\",\"name\":\"a\"}".utf8))
        let h = harness()
        let ev = EvTruck(token: "TOKEN", store: h.store, queue: q, http: h.http, scheduler: h.sched, identity: h.identity,
                         device: h.device, userProps: h.userProps, sessionId: 1, mmpIdTimeout: 0)
        ev.track("e", [:])
        ev.start(); h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: eventPath).count, 1)
        XCTAssertEqual(h.http.bodies(path: propsPath).last?["user_properties"]?["a"], nil)
        h.http.respondAll(http200)
        XCTAssertEqual(q.count, 0)
    }

    func testCountersAndLocalPropsUpdated() {
        let h = harness()
        h.ev.track("e", [:]); h.ev.track("e", ["x": .bool(true)])
        XCTAssertEqual(h.userProps.counters["e"], 2)
        h.ev.setUserProperty("a", .number(5))
        XCTAssertEqual(h.userProps.all["a"], .number(5))
        XCTAssertEqual(h.queuedProps["a"], .string("5"))
        h.ev.start()
        XCTAssertEqual(h.userProps.all["__last_session__"], .string("1700000000000"))
    }

    /// An event or property that could not be queued is not counted and not stored locally (Mutator would
    /// otherwise segment on data the server never got).
    func testFailedEnqueueLeavesCountersAndLocalPropsUnchanged() throws {
        let h = harness()
        try FileManager.default.removeItem(at: h.queueDir)
        XCTAssertTrue(FileManager.default.createFile(atPath: h.queueDir.path, contents: Data("x".utf8)))
        h.ev.track("e", [:])
        XCTAssertNil(h.userProps.counters["e"])
        XCTAssertFalse(h.ev.setUserProperty("p", .string("v")))
        XCTAssertNil(h.userProps.all["p"])
        XCTAssertEqual(h.queue.count, 0)

        // The queue can be written again.
        try FileManager.default.removeItem(at: h.queueDir)
        try FileManager.default.createDirectory(at: h.queueDir, withIntermediateDirectories: true)
        h.ev.track("e", [:])
        XCTAssertEqual(h.userProps.counters["e"], 1)
        XCTAssertTrue(h.ev.setUserProperty("p", .string("v")))
        XCTAssertEqual(h.userProps.all["p"], .string("v"))
        XCTAssertEqual(h.queue.count, 2)
    }

    /// While no queued item can be read (a device-wide failure) they are all kept, and the send backs off
    /// like a failure (no busy loop, even with a backlog of more than a full batch); once they read, everything goes
    /// out in order. (A lone unreadable item is dropped once a later one reads: FileQueueTests.)
    func testUnreadableQueueIsKeptAndRetriedWithBackoff() throws {
        /// Runs timers on the harness clock, but stops a runaway loop of immediate re-ticks so it fails, not hangs.
        final class GuardedScheduler: Scheduler {
            let base: ManualScheduler
            var timers = 0
            init(_ base: ManualScheduler) { self.base = base }
            func now() -> Double { base.now() }
            @discardableResult
            func after(_ seconds: TimeInterval, _ work: @escaping () -> Void) -> Cancellable {
                timers += 1
                return timers > 1000 ? base.after(86_400, {}) : base.after(seconds, work)
            }
        }
        let h = harness()
        let sched = GuardedScheduler(h.sched)
        let ev = EvTruck(token: "TOKEN", store: h.store, queue: h.queue, http: h.http, scheduler: sched,
                         identity: h.identity, device: h.device, userProps: h.userProps, sessionId: 1, mmpIdTimeout: 0)
        for i in 0..<(EvTruck.maxBatchItems + 20) { ev.track("e\(i)", [:]) }
        let names = try FileManager.default.contentsOfDirectory(atPath: h.queueDir.path).sorted()
        var saved: [URL: Data] = [:]
        for name in names {
            let file = h.queueDir.appendingPathComponent(name)
            saved[file] = try Data(contentsOf: file)
            try FileManager.default.removeItem(at: file)
            try FileManager.default.createDirectory(at: file, withIntermediateDirectories: false)
        }

        let warnings = Warnings()
        Log.testSink = { warnings.append($0) }
        defer { Log.testSink = nil }
        ev.start()
        h.sched.advance(4)
        XCTAssertEqual(warnings.count(containing: "cannot be read now"), 1, "one warning per peek, not one per item")
        XCTAssertTrue(h.http.requests.isEmpty, "nothing can be read at the head: no request")
        XCTAssertEqual(h.queue.count, EvTruck.maxBatchItems + 21, "nothing dropped (+ __last_session__)")
        XCTAssertLessThan(sched.timers, 10, "no busy loop over the backlog")

        for (file, data) in saved {
            try FileManager.default.removeItem(at: file)
            try data.write(to: file)
        }
        h.sched.advance(7.9)
        XCTAssertTrue(h.http.requests.isEmpty, "the next try is after the 8 s backoff")
        h.sched.advance(0.1)
        XCTAssertEqual(h.http.requests.count, 1)
        let events = h.http.bodies(path: eventPath).first?["events"]?.arrayValue ?? []
        XCTAssertEqual(events.first?["event_name"], .string("e0"), "the kept item goes first")
    }
}

/// Flush completion, non-finite user properties, and edge cases of in-flight batches, the MMP id wait and the cap.
final class EvTruckFlushAndEdgeCaseTests: XCTestCase {
    private let propsPath = "/collector/user-property"
    private let eventPath = "/collector/event"

    func testFlushCompletionAfterInFlightBatch() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        XCTAssertEqual(h.http.requests.count, 2)
        var done = 0
        h.ev.flush { done += 1 }
        XCTAssertEqual(done, 0)
        h.http.respond(0, http200)
        XCTAssertEqual(done, 0)
        h.http.respond(1, http200)
        XCTAssertEqual(done, 1)
    }

    func testFlushStartedBatchCompletesAfterResponse() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:])
        var done = 0
        h.ev.flush { done += 1 }
        XCTAssertEqual(h.http.requests.count, 2)
        XCTAssertEqual(done, 0)
        h.http.respondAll(http200)
        XCTAssertEqual(done, 1)
    }

    func testFlushCompletionOnFailureAndPermanentDrop() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:])
        var done = 0
        h.ev.flush { done += 1 }
        h.http.respond(h.http.indices(path: eventPath)[0], .failure(.status(500)))
        XCTAssertEqual(done, 0)
        h.http.respond(h.http.indices(path: propsPath)[0], .failure(.status(400)))
        XCTAssertEqual(done, 1)
    }

    func testFlushNothingToSendCompletesAtOnce() {
        let h = harness()
        h.ev.start()
        h.ev.flush { }   // __last_session__ is queued: drain it first
        h.http.respondAll(http200)
        var done = 0
        h.ev.flush { done += 1 }
        XCTAssertEqual(done, 1)
    }

    func testFlushBeforeStartAndDuringMmpWaitCompleteAtOnce() {
        let h = harness(mmpIdTimeout: 8)
        var done = 0
        h.ev.flush { done += 1 }
        XCTAssertEqual(done, 1)
        h.ev.start(); h.ev.track("e", [:])
        h.ev.flush { done += 1 }
        XCTAssertEqual(done, 2)
        XCTAssertEqual(h.http.requests.count, 0)
    }

    func testTwoFlushesDuringOneBatchEachCompleteOnce() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        var a = 0, b = 0
        h.ev.flush { a += 1 }
        h.ev.flush { b += 1 }
        h.http.respondAll(http200)
        XCTAssertEqual([a, b], [1, 1])
        h.sched.advance(0)
        h.http.respondAll(http200)
        XCTAssertEqual([a, b], [1, 1])
    }

    func testNonFiniteUserPropertyRejected() {
        let h = harness()
        h.ev.setUserProperty("ok", .string("1"))
        XCTAssertFalse(h.ev.setUserProperty("nan", .number(.nan)))
        XCTAssertFalse(h.ev.setUserProperty("inf", .number(.infinity)))
        h.ev.setUserProperty("later", .string("x"))
        let persisted = h.store.get("user_props/props", as: [String: JSONValue].self)
        XCTAssertEqual(persisted?["later"], .string("x"))
        XCTAssertNil(persisted?["nan"])
        XCTAssertNil(h.queuedProps["nan"])
    }

    func testPropSetDuringInFlightPropsRequest() {
        let h = harness()
        h.ev.setUserProperty("plan", .string("pro"))
        h.ev.start(); h.sched.advance(4)
        XCTAssertEqual(h.http.requests.count, 1)
        h.ev.setUserProperty("plan", .string("max"))
        h.http.respondAll(http200)
        XCTAssertEqual(h.store.get("evtruck/user_properties", as: [String: JSONValue].self)?["plan"], .string("pro"))
        XCTAssertEqual(h.queuedProps, ["plan": .string("max")])
        h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: propsPath).last?["user_properties"], .object(["plan": .string("max")]))
        h.http.respondAll(http200)
        XCTAssertEqual(h.store.get("evtruck/user_properties", as: [String: JSONValue].self)?["plan"], .string("max"))
        XCTAssertTrue(h.queuedItems.isEmpty)
    }

    func testEventsOkPropsTransientRetriesPropsAlone() {
        let h = harness()
        h.ev.start(); h.ev.track("e", [:]); h.sched.advance(4)
        h.http.respond(h.http.indices(path: propsPath)[0], .failure(.status(500)))
        h.http.respond(h.http.indices(path: eventPath)[0], http200)
        XCTAssertEqual(h.queuedEvents.count, 0)
        XCTAssertEqual(h.queuedProps.keys.sorted(), ["__last_session__"])
        h.sched.advance(8)
        XCTAssertEqual(h.http.requests.count, 3)
        XCTAssertEqual(h.http.requests.last?.url.path, propsPath)
    }

    func testMmpIdChangedAfterTimeoutDoesNothing() {
        let h = harness(mmpIdTimeout: 8)
        h.ev.start(); h.ev.track("e", [:])
        h.sched.advance(8)
        XCTAssertEqual(h.http.requests.count, 2)
        h.identity.adjustId = "adj"; h.ev.mmpIdChanged()
        XCTAssertEqual(h.http.requests.count, 2)
        h.http.respondAll(http200)
        h.sched.advance(4)
        XCTAssertEqual(h.http.requests.count, 2)
    }

    func testFlushDuringMmpWaitThenWaitEndsSendsOnce() {
        let h = harness(mmpIdTimeout: 8)
        h.ev.start(); h.ev.track("e", [:]); h.ev.flush()
        h.identity.appsFlyerId = "af"; h.ev.mmpIdChanged()
        XCTAssertEqual(h.http.requests.count, 2)
        h.sched.advance(8)
        XCTAssertEqual(h.http.requests.count, 2)
    }

    func testTrimAtCapWhileInFlight() {
        let h = harness()
        let q = FileQueue(directory: tempDir(), cap: 3)
        let ev = EvTruck(token: "T", store: h.store, queue: q, http: h.http, scheduler: h.sched, identity: h.identity,
                         device: h.device, userProps: h.userProps, sessionId: 1, mmpIdTimeout: 0)
        ev.track("a", [:]); ev.track("b", [:])
        ev.start(); h.sched.advance(4)
        ev.track("c", [:]); ev.track("d", [:]); ev.track("e", [:])
        XCTAssertEqual(q.count, 3)
        h.http.respondAll(http200)
        XCTAssertEqual(q.count, 3)
        h.sched.advance(4)
        XCTAssertEqual(h.http.bodies(path: eventPath).last?["events"]?.arrayValue?.map { $0["event_name"] },
                       [.string("c"), .string("d"), .string("e")])
    }
}
