import Foundation

/// The app's attribution as stratification sees it. nil is JS `null`, never `undefined`: an organic install has both
/// fields null.
struct Attribution: Codable, Equatable {
    var source: String?
    var campaignId: String?

    private enum CodingKeys: String, CodingKey { case source, campaignId = "campaign_id" }
}

struct ActivationInput {
    let cache: FetchConfigResponse
    /// Device properties as the generator passes them, without the `__` wrapping.
    let deviceProps: [String: String]
    let userProps: [String: JSONValue]
    let idfa: String
    let idfv: String
    let idfm: String
    let counters: [String: Int]
    /// nil is first launch; `[:]` is "not the first launch".
    let saved: [Int: SavedVariant]?
    /// nil is "`setAttribution` never called": `source` and `campaign_id` stay null.
    let attribution: Attribution?
}

struct ActivationResult {
    /// `_mapValues(_keyBy(parameters, "key"), "value")`: with duplicate keys the last parameter wins.
    let values: [String: JSONValue]
    /// Variants selected in this run, without `skipped`, in ascending experiment-id order.
    let newVariants: [SelectedVariant]
    /// `{...saved, ...selected}`
    let allVariants: [Int: SavedVariant]
}

/// `Mutator.setAttribution` + `Mutator.activate` of `@magnus-ms/react-native-mutator` 11.0.0 without storage,
/// `active_experiments` and `session_first` (the mobile SDKs never request them). Pure: nothing is mutated.
enum Activation {
    /// - Throws: `InvalidJSONError` where TS throws (a `merge_value` with invalid JSON).
    static func run(_ input: ActivationInput, random: RandomSource) throws -> ActivationResult {
        let cache = input.cache
        // Stratification.setStats / setSuggestion / setParams({source, campaign_id}) then setParams({country})
        let strat = Stratification(
            params: StratParams(countryValue: cache.countryValue, source: input.attribution?.source,
                                campaignId: input.attribution?.campaignId),
            stats: cache.experimentsStratification,
            suggestion: cache.experimentsStratificationSuggestion
        )

        // { geo_country: country, ...deviceProps, ...userProps, idfa, idfv, idfm }
        // `geo_country: country` keeps the tri-state: a missing `country` key is `undefined` (the prop is left out,
        // `set` fails), an explicit null stays `.null`.
        var props: [String: JSONValue] = [:]
        if let country = cache.countryValue { props["geo_country"] = country }
        for (k, v) in input.deviceProps { props[k] = .string(v) }
        for (k, v) in input.userProps { props[k] = v }
        props["idfa"] = .string(input.idfa)
        props["idfv"] = .string(input.idfv)
        props["idfm"] = .string(input.idfm)

        var parameters = Conditions.activate(conditions: cache.remoteConfig.conditions,
                                             parameters: cache.remoteConfig.parameters,
                                             props: props, counters: input.counters)
        let experiments = try Experiments.activate(
            experiments: cache.experiments, parameters: parameters, props: props, counters: input.counters,
            saved: input.saved, strat: strat, random: random)
        parameters = experiments.parameters

        var values: [String: JSONValue] = [:]
        for p in parameters { values[p.key] = p.value }

        var newVariants: [SelectedVariant] = []
        for id in experiments.selected.keys.sorted() {
            if case .variant(let v)? = experiments.selected[id] {
                newVariants.append(SelectedVariant(experimentId: id, variantId: v))
            }
        }
        var all = input.saved ?? [:]
        for (id, v) in experiments.selected { all[id] = v }
        return ActivationResult(values: values, newVariants: newVariants, allVariants: all)
    }
}
