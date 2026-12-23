package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue

/**
 * `StratificationParams`. [JsonValue.Null] is JS `null`, and so is a null [source] or [campaignId] (never
 * `undefined`); the RN module starts with all three null.
 * [country] null is JS `undefined` (no `country` key: no row matches).
 */
internal data class StratParams(
    val country: JsonValue? = JsonValue.Null,
    val source: String? = null,
    /** `campaign_id` */
    val campaignId: String? = null,
) {
    companion object {
        /** A country that is a string, or null (JS `null`). */
        fun of(country: String? = null, source: String? = null, campaignId: String? = null): StratParams =
            StratParams(country?.let { JsonValue.Str(it) } ?: JsonValue.Null, source, campaignId)
    }
}

/** `VariantWithNumericPercentage`: a variant with its share resolved by [Experiments.numericPercentages]. */
internal data class WeightedVariant(val variant: Variant, val percentage: Double)

/**
 * Line-by-line port of `@magnus-ms/react-native-mutator` 11.0.0 `stratification.ts`.
 * TS keeps `_params`, `_stats` and `_suggestion` in module state; here they are fields the caller sets
 * before [Experiments.activate].
 */
internal data class Stratification(
    val params: StratParams = StratParams(),
    /** `_stats`: the config's `experiments_stratification`. */
    val stats: List<StratificationItem>? = null,
    /** `_suggestion`: the config's `experiments_stratification_suggestion`. */
    val suggestion: List<SelectedVariant>? = null,
) {
    /**
     * The suggested variant, else the most lacking variant for the current params (sampled among ties),
     * else null (the caller falls back to the random choice).
     * Consumes one random number only when it samples, that is when there is at least one candidate.
     */
    fun chooseVariant(experimentId: Long, variants: List<WeightedVariant>, random: RandomSource): Variant? {
        // const s = _find(_suggestion, { experiment_id: experimentId })
        val s = suggestion?.firstOrNull { it.experimentId == experimentId }
        if (s != null) {
            // return _find(variants, v => v.id === s.variant_id) || null
            return variants.firstOrNull { it.variant.id == s.variantId }?.variant
        }
        // const data = _filter(_get(_find(_stats, { experiment_id: experimentId }), 'stratification'), _params)
        val rows = stats?.firstOrNull { it.experimentId == experimentId }?.stratification ?: emptyList()
        val data = rows.filter { matchesParams(it) }
        // const total = _sumBy(data, 'count'); if (total) { ... } else { return null }
        val total = sumBy(data, "count")
        if (total == null || !Js.truthy(total)) return null
        var min = 1.0
        var res = ArrayList<Variant>() // most lacking variants
        for (v in variants) {
            val row = data.firstOrNull { r ->
                r["variant_id"]?.let { Js.strictEquals(it, JsonValue.Number(v.variant.id.toDouble())) } ?: false
            }
            val count = row?.get("count") ?: JsonValue.Number(0.0)
            val w = Js.number(count) / Js.number(total) / (v.percentage / 100)
            if (w < min) {
                min = w
                res = arrayListOf(v.variant)
            } else if (w == min) {
                res.add(v.variant)
            }
        }
        // return _sample(res) ?? null
        return sample(res, random)
    }

    /**
     * `_.matches(_params)`: `country`, `source` and `campaign_id` must each be strictly equal. A null param
     * matches only an explicit null in the row: a missing field is `undefined`.
     */
    private fun matchesParams(row: Map<String, JsonValue>): Boolean =
        field(row, "country", params.country) &&
            field(row, "source", params.source?.let { JsonValue.Str(it) } ?: JsonValue.Null) &&
            field(row, "campaign_id", params.campaignId?.let { JsonValue.Str(it) } ?: JsonValue.Null)

    companion object {
        /**
         * lodash `baseIsMatch` for a strict-comparable param: `param === row[key]`; an undefined param never
         * matches, and a missing key never equals null.
         */
        private fun field(row: Map<String, JsonValue>, key: String, param: JsonValue?): Boolean {
            val value = row[key] ?: return false
            if (param == null) return false
            return Js.strictEquals(value, param)
        }

        /**
         * `_sumBy(rows, key)`: 0 for an empty list; otherwise lodash `baseSum`: rows without the key are skipped,
         * the first value is taken as is and the next ones are added with JS `+` (a string concatenates);
         * null (`undefined`) when no row has the key.
         */
        private fun sumBy(rows: List<Map<String, JsonValue>>, key: String): JsonValue? {
            if (rows.isEmpty()) return JsonValue.Number(0.0)
            var result: JsonValue? = null
            for (row in rows) {
                val current = row[key] ?: continue
                result = if (result != null) add(result, current) else current
            }
            return result
        }

        /** JS `a + b`: arrays and objects become strings; a string on either side concatenates, otherwise numbers add. */
        private fun add(a: JsonValue, b: JsonValue): JsonValue {
            fun primitive(v: JsonValue): JsonValue = when (v) {
                is JsonValue.Arr, is JsonValue.Obj -> JsonValue.Str(Js.string(v))
                else -> v
            }
            val pa = primitive(a)
            val pb = primitive(b)
            return if (pa is JsonValue.Str || pb is JsonValue.Str) {
                JsonValue.Str(Js.string(pa) + Js.string(pb))
            } else {
                JsonValue.Number(Js.number(pa) + Js.number(pb))
            }
        }

        /**
         * `_.sample(list) ?? null`: `list[floor(random * n)]`, one random number even for a single candidate and
         * none for an empty list. An index outside the list (a random outside [0, 1)) reads `undefined`: null.
         */
        fun sample(list: List<Variant>, random: RandomSource): Variant? {
            if (list.isEmpty()) return null
            val index = Math.floor(random.next() * list.size.toDouble())
            if (!(index >= 0 && index < list.size.toDouble())) return null
            return list[index.toInt()]
        }
    }
}
