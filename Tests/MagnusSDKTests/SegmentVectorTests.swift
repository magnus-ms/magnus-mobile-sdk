import XCTest
@testable import MagnusSDK

final class SegmentVectorTests: XCTestCase {
    private func decode<T: Decodable>(_ type: T.Type, _ v: JSONValue?) throws -> T {
        try JSONDecoder().decode(type, from: (v ?? .null).jsonData())
    }

    private func props(_ v: JSONValue?) -> [String: JSONValue] {
        if case .object(let o)? = v { return o }
        return [:]
    }

    private func report(_ failures: inout [String], _ name: String, _ got: Bool, _ want: JSONValue) {
        if JSONValue.bool(got) != want { failures.append("\(name): got \(got), want \(want)") }
    }

    func testSegments() throws {
        let cases = try loadVectors("segments")
        XCTAssertEqual(cases.count, 224)
        var failures: [String] = []
        for c in cases {
            // `segments: null` is the TS `(segments || [])` case.
            let segments = try decode([Segment]?.self, c.input["segments"]) ?? []
            report(&failures, c.name, SegmentUtils.isFitUserProps(segments, props(c.input["props"])), c.output)
        }
        XCTAssertEqual(failures, [], "\(failures.count) of \(cases.count) failed")
    }

    /// Native event counters are Int, so a string counter cannot reach the SDK; the case stays in the TS corpus only.
    private static let skippedEventCounterCases: Set<String> = ["counter as numeric string"]

    func testEventCounters() throws {
        let cases = try loadVectors("event-counters")
        XCTAssertEqual(cases.count, 34)
        XCTAssertTrue(cases.contains { Self.skippedEventCounterCases.contains($0.name) }, "skip list names no case in the file")
        var failures: [String] = []
        for c in cases where !Self.skippedEventCounterCases.contains(c.name) {
            let conditions = try decode([PerformedEvent]?.self, c.input["conditions"]) ?? []
            var counters: [String: Int] = [:]
            for (k, v) in props(c.input["counters"]) {
                if case .number(let d) = v { counters[k] = Int(d) }
            }
            report(&failures, c.name, SegmentUtils.isFitEventCounters(conditions, counters), c.output)
        }
        XCTAssertEqual(failures, [], "\(failures.count) of \(cases.count) failed")
    }

    func testIdfm() throws {
        let cases = try loadVectors("idfm")
        XCTAssertEqual(cases.count, 27)
        var failures: [String] = []
        for c in cases {
            let filter = try decode(IdfmFilter?.self, c.input["condition"])
            report(&failures, c.name, SegmentUtils.isFitIDFM(filter, c.input["idfm"]?.stringValue ?? ""), c.output)
        }
        XCTAssertEqual(failures, [], "\(failures.count) of \(cases.count) failed")
    }

    // MARK: model decoding

    func testModelsDecodeServerJSON() throws {
        let json = """
        {"country":"US","ip":"1.2.3.4",
         "remote_config":{"version":3,"groups":[],
           "conditions":[{"id":7,"name":"c","priority":2,"color":null,
             "segments":[{"id":1,"type":"version","option":"app_version","condition":">=","value":["1.2.3"]}],
             "performed_events":[{"id":1,"name":"purchase","condition":">=","count":"3","when":null,"where":null}],
             "idfm":{"id":1,"condition":"not_set","value":""}}],
           "parameters":[{"id":1,"key":"k","value":{"a_b":1},"conditions":[{"condition_id":7,"value":false}]}]},
         "experiments":[{"id":5,"name":"e","status":"running","new_users_only":true,"percentage":50,
           "segments":[],"performed_events":[],"idfm":null,
           "variants":[{"id":9,"name":"A","percentage":null,"parameters":[
             {"key":"k","value":1,"merge_value":true,"use_default_value":false}]}]}],
         "active_experiments":[{"experiment_id":5,"variant_id":9}],
         "experiments_stratification":[{"experiment_id":5,"stratification":[{"variant_id":9,"count":2,"country":"US","source":null}]}],
         "experiments_stratification_suggestion":[{"experiment_id":5,"variant_id":9}]}
        """
        let r = try JSONDecoder().decode(FetchConfigResponse.self, from: Data(json.utf8))
        XCTAssertEqual(r.country, "US")
        let cond = try XCTUnwrap(r.remoteConfig.conditions.first)
        XCTAssertEqual(cond.priority, .number(2))
        XCTAssertEqual(cond.segments.first?.value, [.string("1.2.3")])
        XCTAssertEqual(cond.performedEvents.first?.count, .string("3"))
        XCTAssertEqual(cond.idfm, IdfmFilter(condition: "not_set", value: ""))
        // Object keys inside values keep their snake_case.
        XCTAssertEqual(r.remoteConfig.parameters.first?.value, .object(["a_b": .number(1)]))
        XCTAssertEqual(r.remoteConfig.parameters.first?.conditions, [ParameterCondition(conditionId: 7, value: .bool(false))])
        let e = try XCTUnwrap(r.experiments.first)
        XCTAssertTrue(e.newUsersOnly)
        XCTAssertNil(e.idfm)
        XCTAssertNil(e.variants.first?.percentage)
        XCTAssertEqual(e.variants.first?.parameters.first?.mergeValue, true)
        XCTAssertEqual(r.activeExperiments, [SelectedVariant(experimentId: 5, variantId: 9)])
        XCTAssertEqual(r.experimentsStratificationSuggestion, [SelectedVariant(experimentId: 5, variantId: 9)])
        // Raw rows keep a null distinct from an absent key.
        let row = try XCTUnwrap(r.experimentsStratification?.first?.stratification.first)
        XCTAssertEqual(row["source"], .null)
        XCTAssertNil(row["campaign_id"])
        // raw is the whole response, keys untouched, and round-trips.
        XCTAssertEqual(r.raw["ip"], .string("1.2.3.4"))
        let again = try JSONDecoder().decode(FetchConfigResponse.self, from: JSONEncoder().encode(r))
        XCTAssertEqual(again, r)
    }

    func testMissingFieldsAreLenient() throws {
        let r = try JSONDecoder().decode(FetchConfigResponse.self, from: Data(#"{"remote_config":{}}"#.utf8))
        XCTAssertNil(r.country)
        XCTAssertEqual(r.experiments, [])
        XCTAssertEqual(r.remoteConfig.conditions, [])
        XCTAssertNil(r.experimentsStratification)
        let c = try JSONDecoder().decode(Condition.self, from: Data(#"{"id":1}"#.utf8))
        XCTAssertNil(c.priority)
        XCTAssertEqual(c.segments, [])
    }

    func testResponseWithoutRemoteConfigFails() {
        XCTAssertThrowsError(try JSONDecoder().decode(FetchConfigResponse.self, from: Data(#"{"experiments":[]}"#.utf8)))
    }
}
