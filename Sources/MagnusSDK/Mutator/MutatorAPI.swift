import Foundation

/// Mutator API v2.0: the config request and the variant report.
///
/// - `GET /config`: the query is built as in the Magnus Web SDK: `with=…` first, then the stratification
///   params `country`, `source`, `campaign_id` in that order; a null param is a bare key, an undefined one
///   (`StratParams.country == nil`) is left out, values go through `encodeURIComponent`. No `idfm` (RN without
///   backend storage).
/// - `POST /experiment-variant` without a query (no `with_save_as_active_experiments`), body
///   `{ idfm, idfa, idfv, uid, variants, country, source, campaign_id }` as RN `api.ts` sends it.
///
/// Not thread-safe: core queue only; the HTTP completion must arrive there too.
final class MutatorAPI {
    static let baseURL = "https://mutator.magnus.ms/api/v2.0"

    private let token: String
    private let http: HTTPClient

    init(token: String, http: HTTPClient) {
        self.token = token
        self.http = http
    }

    /// `GET /config`. `timeout` is the request's idle timeout (`HTTPRequest.timeout`), not the readiness timeout.
    /// A response that is not JSON or has no `remote_config` is a failure (`HTTPError.transport`).
    func fetchConfig(_ strat: StratParams, timeout: TimeInterval,
                     _ done: @escaping (Result<FetchConfigResponse, HTTPError>) -> Void) {
        guard let url = URL(string: MutatorAPI.baseURL + "/config?" + MutatorAPI.configQuery(strat)) else {
            done(.failure(.transport("Mutator: cannot build the config URL")))
            return
        }
        let request = HTTPRequest(method: "GET", url: url,
                                  headers: ["Authorization": "Bearer \(token)", "Accept": "application/json"],
                                  body: nil, timeout: timeout)
        http.send(request) { result in
            switch result {
            case .failure(let error):
                done(.failure(error))
            case .success(let data):
                // Decoding throws without `remote_config` (or with a null one): the Magnus Web SDK rejects such a
                // response too.
                guard let response = try? JSONDecoder().decode(FetchConfigResponse.self, from: data) else {
                    done(.failure(.transport("Mutator: config response has no remote_config")))
                    return
                }
                done(.success(response))
            }
        }
    }

    /// `POST /experiment-variant`. `ids` are read by the caller at send time; `strat` is what the variants were
    /// chosen with. nil only if the endpoint URL cannot be built (a constant: not expected).
    func variantsRequest(_ variants: [SelectedVariant], strat: StratParams,
                         ids: (idfm: String, idfa: String, idfv: String, uid: String?)) -> HTTPRequest? {
        guard let url = URL(string: MutatorAPI.baseURL + "/experiment-variant") else { return nil }
        var body: [String: JSONValue] = [
            "idfm": .string(ids.idfm),
            "idfa": .string(ids.idfa),
            "idfv": .string(ids.idfv),
            "uid": ids.uid.map { .string($0) } ?? .null,
            "variants": .array(variants.map {
                .object(["experiment_id": .number(Double($0.experimentId)),
                         "variant_id": .number(Double($0.variantId))])
            }),
        ]
        for (key, value) in MutatorAPI.stratEntries(strat) {
            // `JSON.stringify` drops an undefined value.
            if let value = value { body[key] = value }
        }
        return HTTPRequest(
            method: "POST", url: url,
            headers: [
                "Authorization": "Bearer \(token)",
                "Accept": "application/json",
                "Content-Type": "application/json",
            ],
            body: JSONValue.object(body).jsonData(),
            timeout: 30
        )
    }

    /// `with=experiments_stratification[_suggestion],country`, then `country`, `source`, `campaign_id`.
    static func configQuery(_ strat: StratParams) -> String {
        let with = [strat.source == nil ? "experiments_stratification" : "experiments_stratification_suggestion",
                    "country"]
        var parts = ["with=" + with.joined(separator: ",")]
        for (key, value) in stratEntries(strat) {
            guard let value = value else { continue } // undefined: skipped
            if value == .null {
                parts.append(encodeURIComponent(key))
            } else {
                parts.append(encodeURIComponent(key) + "=" + encodeURIComponent(JS.string(value)))
            }
        }
        return parts.joined(separator: "&")
    }

    /// The stratification params in the order of RN's `_params` (`country`, `source`, `campaign_id`);
    /// nil is `undefined`, `.null` is null.
    private static func stratEntries(_ strat: StratParams) -> [(String, JSONValue?)] {
        [
            ("country", strat.country),
            ("source", strat.source.map { JSONValue.string($0) } ?? .null),
            ("campaign_id", strat.campaignId.map { JSONValue.string($0) } ?? .null),
        ]
    }

    /// JS `encodeURIComponent`: every UTF-8 byte except `A-Z a-z 0-9 - _ . ! ~ * ' ( )` becomes `%XX`.
    static func encodeURIComponent(_ s: String) -> String {
        var out = ""
        for b in s.utf8 {
            switch b {
            case 0x41...0x5A, 0x61...0x7A, 0x30...0x39,
                 0x2D, 0x5F, 0x2E, 0x21, 0x7E, 0x2A, 0x27, 0x28, 0x29:
                out.unicodeScalars.append(Unicode.Scalar(b))
            default:
                out += "%" + hexByte(b)
            }
        }
        return out
    }

    private static func hexByte(_ b: UInt8) -> String {
        let digits = Array("0123456789ABCDEF")
        return String([digits[Int(b >> 4)], digits[Int(b & 0x0F)]])
    }
}
