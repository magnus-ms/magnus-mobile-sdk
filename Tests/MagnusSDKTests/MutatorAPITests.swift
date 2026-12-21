import XCTest
@testable import MagnusSDK

final class MutatorAPITests: XCTestCase {
    func testFetchQuery() {
        let http = FakeHTTP(); let api = MutatorAPI(token: "T", http: http)
        api.fetchConfig(StratParams(country: nil, source: "fb", campaignId: "7"), timeout: 3) { _ in }
        XCTAssertEqual(http.requests[0].url.absoluteString,
          "https://mutator.magnus.ms/api/v2.0/config?with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7")
        api.fetchConfig(StratParams(), timeout: 3) { _ in }
        XCTAssertEqual(http.requests[1].url.query, "with=experiments_stratification,country&country&source&campaign_id")

        let r = http.requests[0]
        XCTAssertEqual(r.method, "GET")
        XCTAssertNil(r.body)
        XCTAssertEqual(r.headers, ["Authorization": "Bearer T", "Accept": "application/json"])
        XCTAssertEqual(r.timeout, 3)
    }

    /// `country` keeps the JS tri-state (absent: omitted, null: bare key); values go through `encodeURIComponent`.
    func testFetchQueryCountryTriStateAndEncoding() {
        let http = FakeHTTP(); let api = MutatorAPI(token: "T", http: http)
        api.fetchConfig(StratParams(countryValue: .string("DE"), source: "a b&c=d/é", campaignId: nil), timeout: 3) { _ in }
        api.fetchConfig(StratParams(countryValue: nil, source: nil, campaignId: "x"), timeout: 3) { _ in }
        api.fetchConfig(StratParams(countryValue: .null, source: "A-z_0.9!~*'()", campaignId: "1+1"), timeout: 3) { _ in }
        XCTAssertEqual(http.requests.map { $0.url.query }, [
            "with=experiments_stratification_suggestion,country&country=DE&source=a%20b%26c%3Dd%2F%C3%A9&campaign_id",
            "with=experiments_stratification,country&source&campaign_id=x",
            "with=experiments_stratification_suggestion,country&country&source=A-z_0.9!~*'()&campaign_id=1%2B1",
        ])
    }

    func testVariantsBody() throws {
        let api = MutatorAPI(token: "T", http: FakeHTTP())
        let variants = [SelectedVariant(experimentId: 10, variantId: 101), SelectedVariant(experimentId: 12, variantId: 121)]
        let r = try XCTUnwrap(api.variantsRequest(
            variants, strat: StratParams(countryValue: .string("DE"), source: "fb", campaignId: nil),
            ids: (idfm: "M", idfa: "", idfv: "V", uid: nil)))
        XCTAssertEqual(r.method, "POST")
        XCTAssertEqual(r.url.absoluteString, "https://mutator.magnus.ms/api/v2.0/experiment-variant")
        XCTAssertNil(r.url.query)
        XCTAssertEqual(r.headers, ["Authorization": "Bearer T", "Accept": "application/json",
                                   "Content-Type": "application/json"])
        let body = try XCTUnwrap(r.body.flatMap(JSONValue.parse))
        XCTAssertEqual(body, json(#"""
            {"idfm":"M","idfa":"","idfv":"V","uid":null,
             "variants":[{"experiment_id":10,"variant_id":101},{"experiment_id":12,"variant_id":121}],
             "country":"DE","source":"fb","campaign_id":null}
            """#))

        // An undefined country (the config had no `country` key) is left out, as `JSON.stringify` drops undefined.
        let r2 = try XCTUnwrap(api.variantsRequest(
            [variants[0]], strat: StratParams(countryValue: nil, source: nil, campaignId: "7"),
            ids: (idfm: "M", idfa: "A", idfv: "V", uid: "U")))
        XCTAssertEqual(r2.body.flatMap(JSONValue.parse), json(#"""
            {"idfm":"M","idfa":"A","idfv":"V","uid":"U","variants":[{"experiment_id":10,"variant_id":101}],
             "source":null,"campaign_id":"7"}
            """#))
        // A null country is sent as null.
        let r3 = try XCTUnwrap(api.variantsRequest(
            [variants[0]], strat: StratParams(countryValue: .null), ids: (idfm: "M", idfa: "", idfv: "V", uid: nil)))
        XCTAssertEqual(r3.body.flatMap(JSONValue.parse)?["country"], .null)
    }

    func testMissingRemoteConfigIsFailure() {
        let http = FakeHTTP(); let api = MutatorAPI(token: "T", http: http)
        var results: [Result<FetchConfigResponse, HTTPError>] = []
        for _ in 0..<5 { api.fetchConfig(StratParams(), timeout: 3) { results.append($0) } }
        http.respond(0, .success(Data("{}".utf8)))
        http.respond(1, .success(Data("not json".utf8)))
        http.respond(2, .success(Data(#"{"remote_config":null}"#.utf8)))
        http.respond(3, .failure(.status(500)))
        http.respond(4, .success(Data(#"{"country":"DE","remote_config":{"conditions":[],"parameters":[]}}"#.utf8)))
        XCTAssertEqual(results.count, 5)
        for r in results.prefix(3) {
            if case .success = r { XCTFail("a response without remote_config must fail") }
        }
        guard case .failure(.status(500)) = results[3] else { return XCTFail("500 must pass through") }
        guard case .success(let ok) = results[4] else { return XCTFail("a valid response must decode") }
        XCTAssertEqual(ok.country, "DE")
    }
}

/// Parses a JSON fixture (a test failure when it does not parse).
func json(_ s: String, file: StaticString = #filePath, line: UInt = #line) -> JSONValue {
    guard let v = JSONValue.parse(Data(s.utf8)) else {
        XCTFail("bad JSON fixture: \(s)", file: file, line: line)
        return .null
    }
    return v
}
