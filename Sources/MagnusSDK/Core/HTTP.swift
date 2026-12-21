import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

struct HTTPRequest {
    var method: String
    var url: URL
    var headers: [String: String]
    var body: Data?
    /// Seconds; URLSession's idle timeout for the request.
    var timeout: TimeInterval
}

enum HTTPError: Error {
    /// The server answered with a non-2xx status.
    case status(Int)
    /// No HTTP answer: offline, DNS, TLS, timeout, connection reset.
    case transport(String)

    /// The server rejected the request for good: HTTP 400…499 except 408 (timeout) and 429 (rate limit).
    /// Such an item is dropped instead of retried, as in the Magnus Web SDK.
    var isPermanent: Bool {
        guard case .status(let code) = self else { return false }
        return (400...499).contains(code) && code != 408 && code != 429
    }
}

protocol HTTPClient: AnyObject {
    /// Calls `completion` exactly once.
    func send(_ r: HTTPRequest, _ completion: @escaping (Result<Data, HTTPError>) -> Void)
}

/// Refuses every HTTP redirect, so the 3xx response itself reaches the completion handler.
/// A followed 301/302 POST turns into a GET, which the server answers with 404; that is a permanent
/// status and would drop the item. A 3xx is retried instead, as on Android (`Http.kt`,
/// `instanceFollowRedirects = false`).
final class RefuseRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

/// `URLSession` with an ephemeral configuration (no cookies or cache on disk).
/// The completion runs on `callbackQueue` (the SDK's core queue).
final class URLSessionHTTPClient: HTTPClient {
    let session: URLSession
    private let callbackQueue: DispatchQueue

    init(callbackQueue: DispatchQueue) {
        self.callbackQueue = callbackQueue
        let config = URLSessionConfiguration.ephemeral
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        session = URLSession(configuration: config, delegate: RefuseRedirects(), delegateQueue: nil)
    }

    func send(_ r: HTTPRequest, _ completion: @escaping (Result<Data, HTTPError>) -> Void) {
        var request = URLRequest(url: r.url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: r.timeout)
        request.httpMethod = r.method
        for (name, value) in r.headers { request.setValue(value, forHTTPHeaderField: name) }
        request.httpBody = r.body
        let queue = callbackQueue
        // Hand-off: `send` is done with `completion`; the task's handler passes it on to `queue`, which calls it.
        let completion = HandOff(value: completion)
        let task = session.dataTask(with: request) { data, response, error in
            let result = URLSessionHTTPClient.result(data: data, response: response, error: error)
            queue.async { completion.value(result) }
        }
        task.resume()
    }

    /// 2xx → body (empty when absent); other status → `.status`; error or a non-HTTP response → `.transport`.
    static func result(data: Data?, response: URLResponse?, error: Error?) -> Result<Data, HTTPError> {
        if let error = error { return .failure(.transport(error.localizedDescription)) }
        guard let http = response as? HTTPURLResponse else { return .failure(.transport("no HTTP response")) }
        guard (200...299).contains(http.statusCode) else { return .failure(.status(http.statusCode)) }
        return .success(data ?? Data())
    }
}
