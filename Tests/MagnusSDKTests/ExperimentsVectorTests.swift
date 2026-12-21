import XCTest
@testable import MagnusSDK

final class ExperimentsVectorTests: XCTestCase {
    /// `strat` mirrors the generator: `setStats`, `setSuggestion`, then `setParams(params ?? {})` over all-null params.
    private func stratification(_ v: JSONValue?) throws -> Stratification {
        guard let strat = v else { return Stratification() }
        let params = vectorObject(strat["params"])
        return Stratification(
            params: StratParams(
                country: params["country"]?.stringValue,
                source: params["source"]?.stringValue,
                campaignId: params["campaign_id"]?.stringValue
            ),
            stats: try decodeVector([StratificationItem]?.self, strat["stats"]),
            suggestion: try decodeVector([SelectedVariant]?.self, strat["suggestion"])
        )
    }

    private func savedVariants(_ v: JSONValue?) throws -> [Int: SavedVariant]? {
        guard let saved = try decodeVector([String: SavedVariant]?.self, v) else { return nil }
        var out: [Int: SavedVariant] = [:]
        for (k, x) in saved {
            out[try XCTUnwrap(Int(k))] = x
        }
        return out
    }

    private func selectedJSON(_ selected: [Int: SavedVariant]) -> JSONValue {
        var out: [String: JSONValue] = [:]
        for (id, s) in selected {
            switch s {
            case .variant(let v): out[String(id)] = .number(Double(v))
            case .skipped: out[String(id)] = .string("skipped")
            }
        }
        return .object(out)
    }

    func testExperiments() throws {
        let cases = try loadVectors("experiments")
        XCTAssertEqual(cases.count, 96)
        var failures: [String] = []
        for c in cases {
            let i = c.input
            let random = SequenceRandom((i["random"]?.arrayValue ?? []).map { JS.number($0) }, label: c.name)
            let wantsError = c.output["error"] == .bool(true)
            // Decode before the `do`: an undecodable vector must fail the test, not pass as the expected throw.
            let experiments = try decodeVector([Experiment].self, i["experiments"])
            let parameters = try decodeVector([Parameter].self, i["parameters"])
            let saved = try savedVariants(i["savedVariants"])
            let strat = try stratification(i["strat"])
            do {
                let r = try Experiments.activate(
                    experiments: experiments, parameters: parameters,
                    props: vectorObject(i["props"]), counters: vectorCounters(i["counters"]),
                    saved: saved, strat: strat, random: random
                )
                if wantsError {
                    failures.append("\(c.name): expected a throw")
                    continue
                }
                if let diff = configValuesDiff(configValues(r.parameters), c.output["values"]) {
                    failures.append("\(c.name): values \(diff)")
                }
                let selected = selectedJSON(r.selected)
                if selected != c.output["selectedVariants"] {
                    failures.append("\(c.name): selectedVariants got \(JS.stringify(selected)), want \(c.output["selectedVariants"].map { JS.stringify($0) } ?? "missing")")
                }
                if .number(Double(random.consumed)) != c.output["randomConsumed"] {
                    failures.append("\(c.name): randomConsumed got \(random.consumed), want \(c.output["randomConsumed"].map { JS.stringify($0) } ?? "missing")")
                }
            } catch {
                if !wantsError {
                    failures.append("\(c.name): threw \(error)")
                } else if !(error is InvalidJSONError) {
                    failures.append("\(c.name): expected InvalidJSONError, got \(error)")
                }
            }
        }
        XCTAssertEqual(failures, [], "\(failures.count) of \(cases.count) failed")
    }

    func testSavedVariantCoding() throws {
        let saved = try JSONDecoder().decode([String: SavedVariant].self, from: Data(#"{"1":11,"2":"skipped"}"#.utf8))
        XCTAssertEqual(saved, ["1": .variant(11), "2": .skipped])
        let encoded = try JSONEncoder().encode([SavedVariant.variant(11), .skipped])
        XCTAssertEqual(String(decoding: encoded, as: UTF8.self), #"[11,"skipped"]"#)
        XCTAssertThrowsError(try JSONDecoder().decode(SavedVariant.self, from: Data(#""other""#.utf8)))
    }

    /// lodash `_merge(true, x)` boxes `true` and assigns onto the box, so after a plain value and a merge on the same
    /// key, the merged keys still take part in later conflict checks (checked against lodash 4.18.1 in node).
    func testMergeAfterPlainValueKeepsMergedKeysForConflicts() throws {
        func experiment(_ id: Int, _ value: String, merge: Bool) -> Experiment {
            Experiment(id: id, status: "running", percentage: 100, variants: [
                Variant(id: id * 10 + 1, percentage: 100, parameters: [
                    VariantParameter(key: "cfg", value: .string(value), mergeValue: merge),
                ]),
            ])
        }
        let random = SequenceRandom([0.3, 0.5, 0.3, 0.5, 0.3], label: #function)
        let r = try Experiments.activate(
            experiments: [experiment(1, #"{"a":5}"#, merge: false), experiment(2, #"{"b":1}"#, merge: true),
                          experiment(3, #"{"b":2}"#, merge: true)],
            parameters: [Parameter(key: "cfg", value: .string(#"{"a":1}"#))],
            props: [:], counters: [:], saved: nil, strat: Stratification(), random: random
        )
        XCTAssertEqual(r.selected, [1: .variant(11), 2: .variant(21)])
        XCTAssertEqual(random.consumed, 5)
        XCTAssertTrue(sameConfigValue(r.parameters[0].value, .string(#"{"a":5,"b":1}"#)))
    }

    func testSampleOutOfRangeRandomPicksNothing() {
        // `_sample` reads `list[floor(random * n)]`; a random of 1 (outside [0, 1)) reads past the end: undefined.
        let a = Variant(id: 1, percentage: 50), b = Variant(id: 2, percentage: 50)
        let strat = Stratification(
            params: StratParams(),
            stats: [StratificationItem(experimentId: 7, stratification: [
                ["variant_id": .number(1), "count": .number(1), "country": .null, "source": .null, "campaign_id": .null],
                ["variant_id": .number(2), "count": .number(1), "country": .null, "source": .null, "campaign_id": .null],
            ])],
            suggestion: nil
        )
        let random = SequenceRandom([1], label: #function)
        let variants = [WeightedVariant(variant: a, percentage: 50), WeightedVariant(variant: b, percentage: 50)]
        XCTAssertNil(strat.chooseVariant(experimentId: 7, variants: variants, random: random))
        XCTAssertEqual(random.consumed, 1)
    }
}
