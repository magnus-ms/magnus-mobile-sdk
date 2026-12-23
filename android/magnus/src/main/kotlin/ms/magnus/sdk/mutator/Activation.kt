package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.JsonValue

/** The app's attribution as stratification sees it. null is JS `null` (organic: both null), never `undefined`. */
internal data class Attribution(val source: String?, val campaignId: String?)

internal class ActivationInput(
    val cache: FetchConfigResponse,
    /** Device properties as the generator passes them, without the `__` wrapping. */
    val deviceProps: Map<String, String>,
    val userProps: Map<String, JsonValue>,
    val idfa: String,
    val idfv: String,
    val idfm: String,
    val counters: Map<String, Long>,
    /** null is first launch; an empty map is "not the first launch". */
    val saved: Map<Long, SavedVariant>?,
    /** null is "`setAttribution` never called": `source` and `campaign_id` stay null. */
    val attribution: Attribution?,
)

internal class ActivationResult(
    /** `_mapValues(_keyBy(parameters, "key"), "value")`: with duplicate keys the last parameter wins. */
    val values: Map<String, JsonValue>,
    /** Variants selected in this run, without `skipped`, in ascending experiment-id order. */
    val newVariants: List<SelectedVariant>,
    /** `{...saved, ...selected}` */
    val allVariants: Map<Long, SavedVariant>,
)

/**
 * `Mutator.setAttribution` + `Mutator.activate` of `@magnus-ms/react-native-mutator` 11.0.0 without storage,
 * `active_experiments` and `session_first` (the mobile SDKs never request them). Pure: nothing is mutated.
 */
internal object Activation {
    /**
     * @throws InvalidJsonError where TS throws (a `merge_value` with invalid JSON). Like Swift's `run`, this does not
     * catch it: the caller (RemoteConfig) turns it into "use the defaults".
     */
    @Throws(InvalidJsonError::class)
    fun run(input: ActivationInput, random: RandomSource): ActivationResult {
        val cache = input.cache
        // Stratification.setStats / setSuggestion / setParams({source, campaign_id}) then setParams({country})
        val strat = Stratification(
            params = StratParams(cache.countryValue, input.attribution?.source, input.attribution?.campaignId),
            stats = cache.experimentsStratification,
            suggestion = cache.experimentsStratificationSuggestion,
        )

        // { geo_country: country, ...deviceProps, ...userProps, idfa, idfv, idfm }
        // `geo_country: country` keeps the tri-state: a missing `country` key is `undefined` (the prop is left out,
        // `set` fails), an explicit null stays JsonValue.Null.
        val props = LinkedHashMap<String, JsonValue>()
        cache.countryValue?.let { props["geo_country"] = it }
        for ((k, v) in input.deviceProps) props[k] = JsonValue.Str(v)
        for ((k, v) in input.userProps) props[k] = v
        props["idfa"] = JsonValue.Str(input.idfa)
        props["idfv"] = JsonValue.Str(input.idfv)
        props["idfm"] = JsonValue.Str(input.idfm)

        var parameters = Conditions.activate(
            cache.remoteConfig.conditions, cache.remoteConfig.parameters, props, input.counters,
        )
        val experiments = Experiments.activate(
            cache.experiments, parameters, props, input.counters, input.saved, strat, random,
        )
        parameters = experiments.parameters

        val values = LinkedHashMap<String, JsonValue>()
        for (p in parameters) values[p.key] = p.value

        val newVariants = ArrayList<SelectedVariant>()
        for (id in experiments.selected.keys.sorted()) {
            val v = experiments.selected[id]
            if (v is SavedVariant.Variant) newVariants.add(SelectedVariant(id, v.id))
        }
        val all = LinkedHashMap<Long, SavedVariant>()
        input.saved?.let { all.putAll(it) }
        all.putAll(experiments.selected)
        return ActivationResult(values, newVariants, all)
    }
}
