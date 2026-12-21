import XCTest
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import MagnusSDK

final class HTTPClientTests: XCTestCase {
    private func response(_ status: Int) -> HTTPURLResponse {
        HTTPURLResponse(url: URL(string: "https://example.com/a")!, statusCode: status,
                        httpVersion: "HTTP/1.1", headerFields: ["Location": "https://example.com/b"])!
    }

    func testRedirectIsRefused() {
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: URL(string: "https://example.com/a")!)
        var calls = 0
        var received: URLRequest?? = .none
        RefuseRedirects().urlSession(session, task: task, willPerformHTTPRedirection: response(302),
                                     newRequest: URLRequest(url: URL(string: "https://example.com/b")!)) {
            calls += 1
            received = .some($0)
        }
        XCTAssertEqual(calls, 1)
        XCTAssertNotNil(received)
        XCTAssertNil(received!)
    }

    func testClientSessionRefusesRedirects() {
        let client = URLSessionHTTPClient(callbackQueue: .main)
        XCTAssertTrue(client.session.delegate is RefuseRedirects)
    }

    func testRedirectStatusIsRetried() {
        let result = URLSessionHTTPClient.result(data: nil, response: response(307), error: nil)
        guard case .failure(let error) = result, case .status(307) = error else {
            return XCTFail("expected .failure(.status(307)), got \(result)")
        }
        XCTAssertFalse(HTTPError.status(307).isPermanent)
    }
}
