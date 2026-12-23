import Foundation

/// Line-by-line port of `@magnus-ms/react-native-mutator` 11.0.0 `conditions.ts` (`activate`).
/// `parametersSources` (a debug label per key) is not ported.
enum Conditions {
    /// Each parameter takes the value of the first fitting condition, in descending priority order,
    /// that the parameter has a value for. Other parameters keep their value.
    static func activate(conditions: [Condition], parameters: [Parameter], props: [String: JSONValue],
                         counters: [String: Int]) -> [Parameter] {
        // conditions = _orderBy(conditions, ['priority'], ['desc'])
        // conditions = _filter(conditions, isFitUserProps && isFitEventCounters && isFitIDFM)
        let fitting = orderByPriorityDesc(conditions).filter { condition in
            SegmentUtils.isFitUserProps(condition.segments, props)
                && SegmentUtils.isFitEventCounters(condition.performedEvents, counters)
                && SegmentUtils.isFitIDFM(condition.idfm, props: props)
        }

        var parameters = parameters
        for index in parameters.indices {
            for condition in fitting {
                // _find(parameter.conditions, c => c.condition_id === condition.id); the first hit wins (return false)
                if let c = parameters[index].conditions.first(where: { $0.conditionId == condition.id }) {
                    parameters[index].value = c.value
                    break
                }
            }
        }
        return parameters
    }

    /// `_orderBy(conditions, ['priority'], ['desc'])`: lodash `compareMultiple`, i.e. `compareAscending` negated,
    /// then the original index, so equal priorities keep array order. Descending puts a missing priority first,
    /// then null, then the rest by JS `>` / `<`.
    /// Insertion sort: with a consistent comparator any sort gives this same order; with an inconsistent one
    /// (mixed string and number priorities) the JS result depends on the engine's sort, and this stays deterministic.
    static func orderByPriorityDesc(_ conditions: [Condition]) -> [Condition] {
        func precedes(_ a: (offset: Int, element: Condition), _ b: (offset: Int, element: Condition)) -> Bool {
            let r = compareAscending(a.element.priority, b.element.priority)
            if r != 0 { return -r < 0 }
            return a.offset < b.offset
        }
        var sorted: [(offset: Int, element: Condition)] = []
        for item in conditions.enumerated() {
            var i = sorted.count
            while i > 0 && precedes(item, sorted[i - 1]) { i -= 1 }
            sorted.insert(item, at: i)
        }
        return sorted.map { $0.element }
    }

    /// lodash `_compareAscending` on JSON values; nil is `undefined`. Symbols cannot occur in JSON.
    static func compareAscending(_ value: JSONValue?, _ other: JSONValue?) -> Int {
        // value !== other
        switch (value, other) {
        case (nil, nil): return 0
        case let (v?, o?) where JS.strictEquals(v, o): return 0
        default: break
        }
        let valIsDefined = value != nil
        let valIsNull = value == JSONValue.null
        let valIsReflexive = isReflexive(value)
        let othIsDefined = other != nil
        let othIsNull = other == JSONValue.null
        let othIsReflexive = isReflexive(other)

        if (!othIsNull && relational(value, ">", other))
            || (valIsNull && othIsDefined && othIsReflexive)
            || (!valIsDefined && othIsReflexive)
            || !valIsReflexive {
            return 1
        }
        if (!valIsNull && relational(value, "<", other))
            || (othIsNull && valIsDefined && valIsReflexive)
            || (!othIsDefined && valIsReflexive)
            || !othIsReflexive {
            return -1
        }
        return 0
    }

    /// `v === v`: false only for NaN.
    private static func isReflexive(_ v: JSONValue?) -> Bool {
        if case .number(let d)? = v { return !d.isNaN }
        return true
    }

    /// JS relational operator; `undefined` on either side converts to NaN, so false.
    private static func relational(_ a: JSONValue?, _ op: String, _ b: JSONValue?) -> Bool {
        guard let a = a, let b = b else { return false }
        return JS.compare(a, op, b)
    }
}

extension SegmentUtils {
    /// `isFitIDFM(filter, props.idfm)`. `compareString` applies `String()` to the prop, so a missing idfm
    /// compares as "undefined" (only when the filter applies).
    static func isFitIDFM(_ filter: IdfmFilter?, props: [String: JSONValue]) -> Bool {
        isFitIDFM(filter, props["idfm"].map { JS.string($0) } ?? "undefined")
    }
}
