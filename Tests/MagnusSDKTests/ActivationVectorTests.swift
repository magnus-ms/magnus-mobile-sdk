import XCTest
@testable import MagnusSDK

final class ActivationVectorTests: XCTestCase {
    private func savedVariants(_ v: JSONValue?) throws -> [Int: SavedVariant]? {
        guard let saved = try decodeVector([String: SavedVariant]?.self, v) else { return nil }
        var out: [Int: SavedVariant] = [:]
        for (k, x) in saved { out[try XCTUnwrap(Int(k))] = x }
        return out
    }

    private func idsString(_ v: JSONValue?) -> String { v?.stringValue ?? "" }

    /// `attribution` absent = `setAttribution` never called = both params stay null = `nil`.
    private func attribution(_ v: JSONValue?) -> Attribution? {
        guard let a = v, case .object = a else { return nil }
        return Attribution(source: a["source"]?.stringValue, campaignId: a["campaign_id"]?.stringValue)
    }

    private func input(_ i: JSONValue) throws -> ActivationInput {
        let ids = i["ids"]
        let deviceProps = vectorObject(i["deviceProps"]).compactMapValues { $0.stringValue }
        return ActivationInput(
            cache: try decodeVector(FetchConfigResponse.self, i["cache"]),
            deviceProps: deviceProps,
            userProps: vectorObject(i["userProps"]),
            idfa: idsString(ids?["idfa"]), idfv: idsString(ids?["idfv"]), idfm: idsString(ids?["idfm"]),
            counters: vectorCounters(i["counters"]),
            saved: try savedVariants(i["savedVariants"]),
            attribution: attribution(i["attribution"])
        )
    }

    private func savedJSON(_ all: [Int: SavedVariant]) -> JSONValue {
        var out: [String: JSONValue] = [:]
        for (id, s) in all {
            switch s {
            case .variant(let v): out[String(id)] = .number(Double(v))
            case .skipped: out[String(id)] = .string("skipped")
            }
        }
        return .object(out)
    }

    func testActivation() throws {
        let cases = try loadVectors("activation")
        XCTAssertGreaterThanOrEqual(cases.count, 26)
        var failures: [String] = []
        for c in cases {
            let random = SequenceRandom((c.input["random"]?.arrayValue ?? []).map { JS.number($0) }, label: c.name)
            let wantsError = c.output["error"] == .bool(true)
            do {
                let inp: ActivationInput
                do { inp = try input(c.input) } catch { failures.append("\(c.name): input \(error)"); continue }
                let r = try Activation.run(inp, random: random)
                if wantsError { failures.append("\(c.name): expected a throw"); continue }
                if let diff = configValuesDiff(r.values, c.output["values"]) {
                    failures.append("\(c.name): values \(diff)")
                }
                let newVariants: JSONValue = .array(r.newVariants.map {
                    .object(["experiment_id": .number(Double($0.experimentId)), "variant_id": .number(Double($0.variantId))])
                })
                if newVariants != c.output["newVariants"] {
                    failures.append("\(c.name): newVariants got \(JS.stringify(newVariants))")
                }
                let all = savedJSON(r.allVariants)
                if all != c.output["allVariants"] {
                    failures.append("\(c.name): allVariants got \(JS.stringify(all))")
                }
                if .number(Double(random.consumed)) != c.output["randomConsumed"] {
                    failures.append("\(c.name): randomConsumed got \(random.consumed)")
                }
            } catch {
                if !wantsError { failures.append("\(c.name): threw \(error)") }
            }
        }
        XCTAssertEqual(failures, [], "\(failures.count) of \(cases.count) failed")
    }
}

final class NormalizeVectorTests: XCTestCase {
    func testNormalize() throws {
        let cases = try loadVectors("normalize")
        XCTAssertGreaterThanOrEqual(cases.count, 56)
        var failures: [String] = []
        for c in cases {
            let got = Normalize.run(values: vectorObject(c.input["values"]), defaults: vectorObject(c.input["defaults"]))
            if got != vectorObject(c.output) {
                failures.append("\(c.name): got \(JS.stringify(.object(got)))")
            }
        }
        XCTAssertEqual(failures, [], "\(failures.count) of \(cases.count) failed")
    }
}
