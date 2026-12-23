package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue

/**
 * One entry of `SavedVariants` / `SelectedVariants`: the chosen variant id, or `"skipped"` when the user fell
 * outside the experiment percentage. JSON: the number, or the string "skipped".
 */
internal sealed class SavedVariant {
    data class Variant(val id: Long) : SavedVariant()

    object Skipped : SavedVariant() {
        override fun toString(): String = "Skipped"
    }

    /** JS truthiness of the stored value: a saved variant id 0 is falsy and counts as not saved. */
    val isTruthy: Boolean get() = !(this is Variant && id == 0L)

    fun toJson(): JsonValue = when (this) {
        is Variant -> JsonValue.Number(id.toDouble())
        Skipped -> JsonValue.Str("skipped")
    }

    companion object {
        /** A variant id (64-bit integral number) or the string "skipped"; null for anything else. */
        fun fromJson(v: JsonValue?): SavedVariant? = when (v) {
            is JsonValue.Str -> if (v.value == "skipped") Skipped else null
            is JsonValue.Number -> asLong(v)?.let { Variant(it) }
            else -> null
        }
    }
}

/**
 * `JSON.parse` threw where TS lets the exception escape `activate`: a `merge_value` with invalid JSON in a saved
 * variant, or invalid JSON in the default value a `merge_value` merges into.
 */
internal class InvalidJsonError(val text: String) : Exception("invalid JSON: $text") {
    override fun fillInStackTrace(): Throwable = this
}

/** The result of [Experiments.activate]. */
internal data class ExperimentsResult(
    val parameters: List<Parameter>,
    /** The variants selected in this call (new enrollments and skipped; saved variants are not repeated). */
    val selected: Map<Long, SavedVariant>,
)

/**
 * Line-by-line port of `@magnus-ms/react-native-mutator` 11.0.0 `experiments.ts`.
 * Not ported: the sticky module flag `_firstLaunch` (first launch here is `saved == null`) and `parametersSources`.
 */
internal object Experiments {
    private const val RUNNING = "running"
    private const val COLLECTING = "collecting"

    /**
     * Applies saved variants and enrolls the user in new experiments.
     *
     * Random numbers are consumed per experiment, in config order, exactly as TS does:
     * 1. a stratification `_sample`, only when it has candidates;
     * 2. `random * 100` for the random choice, only when stratification chose nothing;
     * 3. `random < percentage / 100`, only when a variant was chosen and none of its keys conflicts.
     *
     * @throws InvalidJsonError where TS's `JSON.parse` throws.
     */
    @Throws(InvalidJsonError::class)
    fun activate(
        experiments: List<Experiment>,
        parameters: List<Parameter>,
        props: Map<String, JsonValue>,
        counters: Map<String, Long>,
        saved: Map<Long, SavedVariant>?,
        strat: Stratification,
        random: RandomSource,
    ): ExperimentsResult {
        val firstLaunch = saved == null
        val savedVariants = saved ?: emptyMap()
        val params = ArrayList(parameters)
        val selected = LinkedHashMap<Long, SavedVariant>()
        // TestingParameters: `true` for a plain value, the merged object for `merge_value`.
        val testing = HashMap<String, JsonValue>()

        for (experiment in experiments) {
            var variant: Variant? = null
            val s = savedVariants[experiment.id]
            if (s != null && s.isTruthy) {
                if (s is SavedVariant.Variant) {
                    if (experiment.status == RUNNING || experiment.status == COLLECTING) {
                        variant = experiment.variants.firstOrNull { it.id == s.id }
                    }
                }
            } else if (experiment.status == RUNNING) {
                if (firstLaunch || !experiment.newUsersOnly) {
                    if (SegmentUtils.isFitUserProps(experiment.segments, props) &&
                        SegmentUtils.isFitEventCounters(experiment.performedEvents, counters) &&
                        SegmentUtils.isFitIdfm(experiment.idfm, props)
                    ) {
                        val variants = numericPercentages(experiment.variants)
                        // Stratification.chooseVariant(experiment.id, variants) || chooseVariant(variants)
                        variant = strat.chooseVariant(experiment.id, variants, random)
                        if (variant == null) {
                            variant = chooseVariant(variants, random)
                        }
                        val chosen = variant
                        if (chosen != null && chosen.parameters.none { conflicts(testing, it) }) {
                            if (random.next() < experiment.percentage / 100) {
                                selected[experiment.id] = SavedVariant.Variant(chosen.id)
                            } else {
                                selected[experiment.id] = SavedVariant.Skipped
                                variant = null
                            }
                        } else {
                            variant = null
                        }
                    }
                }
            }

            val v = variant ?: continue
            for (p in v.parameters) {
                // let parameter = _find(parameters, { key: p.key }); missing: created with the variant value and pushed
                var index = params.indexOfFirst { it.key == p.key }
                if (index < 0) {
                    params.add(Parameter(key = p.key, value = p.value, conditions = emptyList()))
                    index = params.size - 1
                }
                val key = params[index].key
                testing[key] = if (p.mergeValue) mergeTesting(testing[key], parse(p.value)) else JsonValue.Bool(true)
                if (!p.useDefaultValue) {
                    val value = if (p.mergeValue) {
                        JsonValue.Str(Js.stringify(Js.merge(parse(params[index].value), parse(p.value))))
                    } else {
                        p.value
                    }
                    params[index] = params[index].copy(value = value)
                }
            }
        }
        return ExperimentsResult(params, selected)
    }

    /**
     * `getVariantsWithNumericPercentage`: null and 0 both mean unspecified, and the unspecified variants share
     * `(100 - sum of specified) / count of unspecified`, which can be 0 or negative.
     */
    fun numericPercentages(variants: List<Variant>): List<WeightedVariant> {
        val specified = variants.mapNotNull { specifiedPercentage(it) }
        var sum = 0.0 // _sumBy: 0 for none, else left to right
        for (x in specified) sum += x
        val rest = (100 - sum) / (variants.size - specified.size).toDouble()
        return variants.map { WeightedVariant(it, specifiedPercentage(it) ?: rest) }
    }

    /** `v.percentage` when truthy. */
    private fun specifiedPercentage(v: Variant): Double? {
        val p = v.percentage ?: return null
        return if (p == 0.0 || p.isNaN()) null else p
    }

    /**
     * `chooseVariant`: one random number, `rand = random * 100`; the first variant whose cumulative share
     * reaches `rand`, or null when the shares sum to less.
     */
    fun chooseVariant(variants: List<WeightedVariant>, random: RandomSource): Variant? {
        val rand = random.next() * 100
        var r = 0.0
        var res: Variant? = null
        for (v in variants) {
            r += v.percentage
            if (r >= rand && res == null) {
                res = v.variant
            }
        }
        return res
    }

    /**
     * The `_find` predicate over the variant parameters: a plain value conflicts with any key already tested;
     * a `merge_value` goes through `checkTestingParametersConflict`.
     */
    private fun conflicts(testing: Map<String, JsonValue>, p: VariantParameter): Boolean {
        if (!p.mergeValue) {
            return testing[p.key]?.let { Js.truthy(it) } ?: false
        }
        // try { v = JSON.parse(value); return !_isEqual(_merge({}, t, v), _merge({}, v, t)) } catch { return true }
        val v = Js.parse(Js.string(p.value)) ?: return true
        val t = testing[p.key] ?: JsonValue.Null // lodash skips a falsy source; merging null changes nothing either
        val empty = JsonValue.Obj(LinkedHashMap())
        return Js.merge(Js.merge(empty, t), v) != Js.merge(Js.merge(empty, v), t)
    }

    /**
     * `_merge(testingParameters[key], parsed)`. lodash boxes a primitive target (`Object(true)`) and assigns onto
     * the box, which then acts as an object holding those keys in later conflict checks. Only `true` (a plain
     * value tested before) can be a primitive here.
     */
    private fun mergeTesting(existing: JsonValue?, parsed: JsonValue): JsonValue {
        if (existing is JsonValue.Bool) {
            return Js.merge(JsonValue.Obj(LinkedHashMap()), parsed)
        }
        return Js.merge(existing, parsed)
    }

    /** `JSON.parse(value)`, which applies `String()` to a non-string first. */
    private fun parse(value: JsonValue): JsonValue {
        val text = Js.string(value)
        return Js.parse(text) ?: throw InvalidJsonError(text)
    }
}
