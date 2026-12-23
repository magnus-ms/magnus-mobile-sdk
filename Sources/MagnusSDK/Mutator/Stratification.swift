import Foundation

/// `StratificationParams`. nil is JS `null` (the attribution is never `undefined`); the RN module starts with all
/// three null.
struct StratParams: Equatable {
    /// nil is JS `undefined` (no `country` key: no row matches); `.null` is null.
    var country: JSONValue?
    var source: String?
    /// `campaign_id`
    var campaignId: String?

    init(country: String? = nil, source: String? = nil, campaignId: String? = nil) {
        self.country = country.map { JSONValue.string($0) } ?? .null
        self.source = source; self.campaignId = campaignId
    }

    /// `country` as the config carried it: missing (`undefined`), null or a value.
    init(countryValue: JSONValue?, source: String? = nil, campaignId: String? = nil) {
        self.country = countryValue; self.source = source; self.campaignId = campaignId
    }
}

/// `VariantWithNumericPercentage`: a variant with its share resolved by `Experiments.numericPercentages`.
struct WeightedVariant: Equatable {
    let variant: Variant
    let percentage: Double
}

/// Line-by-line port of `@magnus-ms/react-native-mutator` 11.0.0 `stratification.ts`.
/// TS keeps `_params`, `_stats` and `_suggestion` in module state (`setParams` merges a partial object);
/// here they are fields the caller sets before `Experiments.activate`.
struct Stratification {
    var params: StratParams
    /// `_stats`: the config's `experiments_stratification`.
    var stats: [StratificationItem]?
    /// `_suggestion`: the config's `experiments_stratification_suggestion`.
    var suggestion: [SelectedVariant]?

    init(params: StratParams = StratParams(), stats: [StratificationItem]? = nil,
         suggestion: [SelectedVariant]? = nil) {
        self.params = params; self.stats = stats; self.suggestion = suggestion
    }

    /// The suggested variant, else the most lacking variant for the current params (sampled among ties),
    /// else nil (the caller falls back to the random choice).
    /// Consumes one random number only when it samples, that is when there is at least one candidate.
    func chooseVariant(experimentId: Int, variants: [WeightedVariant], random: RandomSource) -> Variant? {
        // const s = _find(_suggestion, { experiment_id: experimentId })
        if let s = suggestion?.first(where: { $0.experimentId == experimentId }) {
            // return _find(variants, v => v.id === s.variant_id) || null
            return variants.first(where: { $0.variant.id == s.variantId })?.variant
        }
        // const data = _filter(_get(_find(_stats, { experiment_id: experimentId }), 'stratification'), _params)
        let rows = stats?.first(where: { $0.experimentId == experimentId })?.stratification ?? []
        let data = rows.filter(matchesParams)
        // const total = _sumBy(data, 'count'); if (total) { ... } else { return null }
        guard let total = Stratification.sumBy(data, "count"), JS.truthy(total) else { return nil }
        var min = 1.0
        var res: [Variant] = [] // most lacking variants
        for v in variants {
            // _get(_find(data, { variant_id: v.id }), 'count', 0) / total / (v.percentage / 100)
            let row = data.first { $0["variant_id"].map { JS.strictEquals($0, .number(Double(v.variant.id))) } ?? false }
            let count = row?["count"] ?? .number(0)
            let w = JS.number(count) / JS.number(total) / (v.percentage / 100)
            if w < min {
                min = w
                res = [v.variant]
            } else if w == min {
                res.append(v.variant)
            }
        }
        // return _sample(res) ?? null
        return Stratification.sample(res, random)
    }

    /// `_.matches(_params)`: `country`, `source` and `campaign_id` must each be strictly equal. A null param
    /// matches only an explicit null in the row: a missing field is `undefined`.
    private func matchesParams(_ row: [String: JSONValue]) -> Bool {
        Stratification.field(row, "country", params.country)
            && Stratification.field(row, "source", params.source.map { JSONValue.string($0) } ?? .null)
            && Stratification.field(row, "campaign_id", params.campaignId.map { JSONValue.string($0) } ?? .null)
    }

    /// lodash `baseIsMatch` for a strict-comparable param: `param === row[key]`; an undefined param never matches
    /// (a row without the key fails the `!(key in object)` check, a row with it is not `=== undefined`), and a
    /// missing key never equals null.
    private static func field(_ row: [String: JSONValue], _ key: String, _ param: JSONValue?) -> Bool {
        guard let value = row[key], let param = param else { return false }
        return JS.strictEquals(value, param)
    }

    /// `_sumBy(rows, key)`: 0 for an empty list; otherwise lodash `baseSum`: rows without the key are skipped,
    /// the first value is taken as is and the next ones are added with JS `+` (a string concatenates);
    /// nil (`undefined`) when no row has the key.
    private static func sumBy(_ rows: [[String: JSONValue]], _ key: String) -> JSONValue? {
        if rows.isEmpty { return .number(0) }
        var result: JSONValue?
        for row in rows {
            guard let current = row[key] else { continue }
            if let r = result {
                result = add(r, current)
            } else {
                result = current
            }
        }
        return result
    }

    /// JS `a + b`: arrays and objects become strings; a string on either side concatenates, otherwise numbers add.
    private static func add(_ a: JSONValue, _ b: JSONValue) -> JSONValue {
        func primitive(_ v: JSONValue) -> JSONValue {
            switch v {
            case .array, .object: return .string(JS.string(v))
            default: return v
            }
        }
        let pa = primitive(a), pb = primitive(b)
        switch (pa, pb) {
        case (.string, _), (_, .string): return .string(JS.string(pa) + JS.string(pb))
        default: return .number(JS.number(pa) + JS.number(pb))
        }
    }

    /// `_.sample(list) ?? null`: `list[floor(random * n)]`, one random number even for a single candidate and
    /// none for an empty list. An index outside the list (a random outside [0, 1)) reads `undefined`: nil.
    static func sample(_ list: [Variant], _ random: RandomSource) -> Variant? {
        guard !list.isEmpty else { return nil }
        let index = (random.next() * Double(list.count)).rounded(.down)
        guard index >= 0, index < Double(list.count) else { return nil }
        return list[Int(index)]
    }
}
