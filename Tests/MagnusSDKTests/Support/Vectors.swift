import Foundation
@testable import MagnusSDK

struct VectorFile: Decodable {
    let cases: [VectorCase]
}

struct VectorCase: Decodable {
    let name: String
    let input: JSONValue
    let output: JSONValue
}

/// Loads `test-vectors/<file>.json` from the repository root.
/// This file lives at Tests/MagnusSDKTests/Support/Vectors.swift, so the root is
/// file -> Support -> MagnusSDKTests -> Tests -> root (three levels above the Support directory).
func loadVectors(_ file: String) throws -> [VectorCase] {
    // #filePath must be evaluated here, not as a default argument (that would resolve to the caller's file).
    let root = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // Support
        .deletingLastPathComponent() // MagnusSDKTests
        .deletingLastPathComponent() // Tests
        .deletingLastPathComponent() // repo root
    let url = root.appendingPathComponent("test-vectors").appendingPathComponent("\(file).json")
    let data = try Data(contentsOf: url)
    return try JSONDecoder().decode(VectorFile.self, from: data).cases
}

extension JSONValue {
    subscript(key: String) -> JSONValue? {
        if case .object(let o) = self { return o[key] }
        return nil
    }
    var stringValue: String? {
        if case .string(let s) = self { return s }
        return nil
    }
    var arrayValue: [JSONValue]? {
        if case .array(let a) = self { return a }
        return nil
    }
}
