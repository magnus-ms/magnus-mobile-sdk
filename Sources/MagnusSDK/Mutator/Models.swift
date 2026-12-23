import Foundation

// Models of the Mutator server response (`FetchConfigResponse` in `@magnus-ms/react-native-mutator` interfaces.ts).
//
// Decoding is lenient: a missing or malformed field becomes nil / empty / a neutral default, extra keys are ignored.
// Decode with a plain `JSONDecoder()`. Do NOT set `.convertFromSnakeCase`: the keys are mapped by explicit
// `CodingKeys`, and that strategy would also rewrite the keys of every `[String: JSONValue]` (parameter values,
// stratification rows, `raw`).

private extension KeyedDecodingContainer {
    /// nil when the key is absent, null, or has an unexpected type.
    func lenient<T: Decodable>(_ type: T.Type, _ key: Key) -> T? {
        (try? decodeIfPresent(type, forKey: key)) ?? nil
    }

    /// JS truthiness of whatever is stored (server may send 0/1 for a boolean).
    func truthy(_ key: Key) -> Bool {
        guard let v = lenient(JSONValue.self, key) else { return false }
        return JS.truthy(v)
    }
}

struct Segment: Decodable, Equatable {
    var type: String
    var option: String
    var condition: String
    /// TS declares `number[]` or `string[]`; elements are kept as sent so a number among strings stays a number.
    var value: [JSONValue]?

    init(type: String = "", option: String = "", condition: String = "", value: [JSONValue]? = nil) {
        self.type = type; self.option = option; self.condition = condition; self.value = value
    }

    private enum CodingKeys: String, CodingKey { case type, option, condition, value }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        type = c.lenient(String.self, .type) ?? ""
        option = c.lenient(String.self, .option) ?? ""
        condition = c.lenient(String.self, .condition) ?? ""
        value = c.lenient([JSONValue].self, .value)
    }
}

struct PerformedEvent: Decodable, Equatable {
    var name: String
    var condition: String
    /// Number in TS, but a string was seen in the wild (`+count` is applied); nil when absent or null.
    var count: JSONValue?

    init(name: String = "", condition: String = "", count: JSONValue? = nil) {
        self.name = name; self.condition = condition; self.count = count
    }

    private enum CodingKeys: String, CodingKey { case name, condition, count }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        name = c.lenient(String.self, .name) ?? ""
        condition = c.lenient(String.self, .condition) ?? ""
        count = c.lenient(JSONValue.self, .count)
    }
}

struct IdfmFilter: Decodable, Equatable {
    var condition: String?
    var value: String?

    init(condition: String? = nil, value: String? = nil) {
        self.condition = condition; self.value = value
    }

    private enum CodingKeys: String, CodingKey { case condition, value }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        condition = c.lenient(String.self, .condition)
        value = c.lenient(String.self, .value)
    }
}

struct ParameterCondition: Decodable, Equatable {
    var conditionId: Int
    var value: JSONValue

    init(conditionId: Int, value: JSONValue) { self.conditionId = conditionId; self.value = value }

    private enum CodingKeys: String, CodingKey { case conditionId = "condition_id", value }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        conditionId = c.lenient(Int.self, .conditionId) ?? 0
        value = c.lenient(JSONValue.self, .value) ?? .null
    }
}

struct Parameter: Decodable, Equatable {
    var key: String
    var value: JSONValue
    var conditions: [ParameterCondition]

    init(key: String, value: JSONValue, conditions: [ParameterCondition] = []) {
        self.key = key; self.value = value; self.conditions = conditions
    }

    private enum CodingKeys: String, CodingKey { case key, value, conditions }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        key = c.lenient(String.self, .key) ?? ""
        value = c.lenient(JSONValue.self, .value) ?? .null
        conditions = c.lenient([ParameterCondition].self, .conditions) ?? []
    }
}

struct Condition: Decodable, Equatable {
    var id: Int
    var name: String
    /// Number in TS. Kept raw and optional: lodash `orderBy` treats undefined, null and numbers differently.
    var priority: JSONValue?
    var segments: [Segment]
    var performedEvents: [PerformedEvent]
    var idfm: IdfmFilter?

    init(id: Int, name: String = "", priority: JSONValue? = nil, segments: [Segment] = [],
         performedEvents: [PerformedEvent] = [], idfm: IdfmFilter? = nil) {
        self.id = id; self.name = name; self.priority = priority; self.segments = segments
        self.performedEvents = performedEvents; self.idfm = idfm
    }

    private enum CodingKeys: String, CodingKey {
        case id, name, priority, segments, performedEvents = "performed_events", idfm
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = c.lenient(Int.self, .id) ?? 0
        name = c.lenient(String.self, .name) ?? ""
        // Not `lenient` (`decodeIfPresent`), which turns an explicit null into nil: null and missing sort apart.
        priority = c.contains(.priority) ? try? c.decode(JSONValue.self, forKey: .priority) : nil
        segments = c.lenient([Segment].self, .segments) ?? []
        performedEvents = c.lenient([PerformedEvent].self, .performedEvents) ?? []
        idfm = c.lenient(IdfmFilter.self, .idfm)
    }
}

struct VariantParameter: Decodable, Equatable {
    var key: String
    var value: JSONValue
    var mergeValue: Bool
    var useDefaultValue: Bool

    init(key: String, value: JSONValue, mergeValue: Bool = false, useDefaultValue: Bool = false) {
        self.key = key; self.value = value; self.mergeValue = mergeValue; self.useDefaultValue = useDefaultValue
    }

    private enum CodingKeys: String, CodingKey {
        case key, value, mergeValue = "merge_value", useDefaultValue = "use_default_value"
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        key = c.lenient(String.self, .key) ?? ""
        value = c.lenient(JSONValue.self, .value) ?? .null
        mergeValue = c.truthy(.mergeValue)
        useDefaultValue = c.truthy(.useDefaultValue)
    }
}

struct Variant: Decodable, Equatable {
    var id: Int
    var name: String
    /// nil or 0 means "unspecified" (`!!v.percentage` in TS).
    var percentage: Double?
    var parameters: [VariantParameter]

    init(id: Int, name: String = "", percentage: Double? = nil, parameters: [VariantParameter] = []) {
        self.id = id; self.name = name; self.percentage = percentage; self.parameters = parameters
    }

    private enum CodingKeys: String, CodingKey { case id, name, percentage, parameters }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = c.lenient(Int.self, .id) ?? 0
        name = c.lenient(String.self, .name) ?? ""
        percentage = c.lenient(Double.self, .percentage)
        parameters = c.lenient([VariantParameter].self, .parameters) ?? []
    }
}

struct Experiment: Decodable, Equatable {
    var id: Int
    var name: String
    var status: String
    var newUsersOnly: Bool
    var percentage: Double
    var segments: [Segment]
    var performedEvents: [PerformedEvent]
    var idfm: IdfmFilter?
    var variants: [Variant]

    init(id: Int, name: String = "", status: String = "", newUsersOnly: Bool = false, percentage: Double = 0,
         segments: [Segment] = [], performedEvents: [PerformedEvent] = [], idfm: IdfmFilter? = nil,
         variants: [Variant] = []) {
        self.id = id; self.name = name; self.status = status; self.newUsersOnly = newUsersOnly
        self.percentage = percentage; self.segments = segments; self.performedEvents = performedEvents
        self.idfm = idfm; self.variants = variants
    }

    private enum CodingKeys: String, CodingKey {
        case id, name, status, newUsersOnly = "new_users_only", percentage, segments
        case performedEvents = "performed_events", idfm, variants
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = c.lenient(Int.self, .id) ?? 0
        name = c.lenient(String.self, .name) ?? ""
        status = c.lenient(String.self, .status) ?? ""
        newUsersOnly = c.truthy(.newUsersOnly)
        percentage = c.lenient(Double.self, .percentage) ?? 0
        segments = c.lenient([Segment].self, .segments) ?? []
        performedEvents = c.lenient([PerformedEvent].self, .performedEvents) ?? []
        idfm = c.lenient(IdfmFilter.self, .idfm)
        variants = c.lenient([Variant].self, .variants) ?? []
    }
}

/// `{ experiment_id, variant_id }`: a chosen variant (saved selection, `active_experiments`, suggestion).
struct SelectedVariant: Codable, Equatable {
    var experimentId: Int
    var variantId: Int

    init(experimentId: Int, variantId: Int) { self.experimentId = experimentId; self.variantId = variantId }

    private enum CodingKeys: String, CodingKey { case experimentId = "experiment_id", variantId = "variant_id" }
}

/// `ExperimentsStratificationItem` in TS: `{ experiment_id, stratification: VariantStratificationItem[] }`.
/// Rows are kept raw (`campaign_id`, `count`, `country`, `source`, `variant_id`): TS filters them with
/// `_.filter(rows, params)` where a missing key and `null` differ.
struct StratificationItem: Decodable, Equatable {
    var experimentId: Int
    var stratification: [[String: JSONValue]]

    init(experimentId: Int, stratification: [[String: JSONValue]] = []) {
        self.experimentId = experimentId; self.stratification = stratification
    }

    private enum CodingKeys: String, CodingKey { case experimentId = "experiment_id", stratification }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        experimentId = c.lenient(Int.self, .experimentId) ?? 0
        stratification = c.lenient([[String: JSONValue]].self, .stratification) ?? []
    }
}

struct RemoteConfigPayload: Decodable, Equatable {
    var conditions: [Condition]
    var parameters: [Parameter]

    init(conditions: [Condition] = [], parameters: [Parameter] = []) {
        self.conditions = conditions; self.parameters = parameters
    }

    private enum CodingKeys: String, CodingKey { case conditions, parameters }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        conditions = c.lenient([Condition].self, .conditions) ?? []
        parameters = c.lenient([Parameter].self, .parameters) ?? []
    }
}

/// The `/remote-config` response. Decoding fails without `remote_config` (TS destructures it unconditionally).
/// `raw` is the whole response as received, for the cache.
struct FetchConfigResponse: Codable, Equatable {
    var country: String?
    var experiments: [Experiment]
    var remoteConfig: RemoteConfigPayload
    /// `active_experiments`
    var activeExperiments: [SelectedVariant]?
    /// `experiments_stratification`
    var experimentsStratification: [StratificationItem]?
    /// `experiments_stratification_suggestion`
    var experimentsStratificationSuggestion: [SelectedVariant]?
    var raw: JSONValue

    /// `country` with the JS tri-state kept (`country` is nil for both): nil is a missing key (`undefined`),
    /// `.null` an explicit null, otherwise the value as sent. Read from `raw`.
    var countryValue: JSONValue? {
        if case .object(let o) = raw { return o["country"] }
        return nil
    }

    private enum CodingKeys: String, CodingKey {
        case country, experiments, remoteConfig = "remote_config", activeExperiments = "active_experiments"
        case experimentsStratification = "experiments_stratification"
        case experimentsStratificationSuggestion = "experiments_stratification_suggestion"
    }

    init(from decoder: Decoder) throws {
        raw = try decoder.singleValueContainer().decode(JSONValue.self)
        let c = try decoder.container(keyedBy: CodingKeys.self)
        country = c.lenient(String.self, .country)
        experiments = c.lenient([Experiment].self, .experiments) ?? []
        remoteConfig = try c.decode(RemoteConfigPayload.self, forKey: .remoteConfig)
        activeExperiments = c.lenient([SelectedVariant].self, .activeExperiments)
        experimentsStratification = c.lenient([StratificationItem].self, .experimentsStratification)
        experimentsStratificationSuggestion = c.lenient([SelectedVariant].self, .experimentsStratificationSuggestion)
    }

    /// Encodes `raw`, so a cached response round-trips unchanged.
    func encode(to encoder: Encoder) throws {
        try raw.encode(to: encoder)
    }
}
