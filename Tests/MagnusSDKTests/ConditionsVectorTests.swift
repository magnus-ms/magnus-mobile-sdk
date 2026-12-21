import XCTest
@testable import MagnusSDK

final class ConditionsVectorTests: XCTestCase {
    func testConditions() throws {
        let cases = try loadVectors("conditions")
        XCTAssertEqual(cases.count, 27)
        var failures: [String] = []
        for c in cases {
            let conditions = try decodeVector([Condition].self, c.input["conditions"])
            let parameters = try decodeVector([Parameter].self, c.input["parameters"])
            let result = Conditions.activate(
                conditions: conditions,
                parameters: parameters,
                props: vectorObject(c.input["props"]),
                counters: vectorCounters(c.input["counters"])
            )
            if let diff = configValuesDiff(configValues(result), c.output["values"]) {
                failures.append("\(c.name): \(diff)")
            }
        }
        XCTAssertEqual(failures, [], "\(failures.count) of \(cases.count) failed")
    }

    /// lodash `orderBy(priority, desc)`: missing first, then null, then numbers descending; ties keep array order.
    func testPriorityOrderSortsMissingNullAndNumbers() {
        let fit = Segment(type: "string", option: "geo_country", condition: "=", value: [.string("US")])
        let conditions = [
            Condition(id: 1, priority: .number(1), segments: [fit]),
            Condition(id: 2, priority: .null, segments: [fit]),
            Condition(id: 3, priority: nil, segments: [fit]),
            Condition(id: 4, priority: .number(7), segments: [fit]),
        ]
        func winner(_ ids: [Int]) -> JSONValue {
            let p = Parameter(key: "k", value: .string("default"),
                              conditions: ids.map { ParameterCondition(conditionId: $0, value: .number(Double($0))) })
            return Conditions.activate(conditions: conditions, parameters: [p],
                                       props: ["geo_country": .string("US")], counters: [:])[0].value
        }
        XCTAssertEqual(winner([1, 2, 3, 4]), .number(3))
        XCTAssertEqual(winner([1, 2, 4]), .number(2))
        XCTAssertEqual(winner([1, 4]), .number(4))
    }

    /// `priority: null` and a missing priority sort differently, so decoding must keep them apart.
    func testPriorityNullIsKeptApartFromMissing() throws {
        let null = try JSONDecoder().decode(Condition.self, from: Data(#"{"id":1,"priority":null}"#.utf8))
        let missing = try JSONDecoder().decode(Condition.self, from: Data(#"{"id":1}"#.utf8))
        let string = try JSONDecoder().decode(Condition.self, from: Data(#"{"id":1,"priority":"10"}"#.utf8))
        XCTAssertEqual(null.priority, .null)
        XCTAssertNil(missing.priority)
        XCTAssertEqual(string.priority, .string("10"))
    }
}
