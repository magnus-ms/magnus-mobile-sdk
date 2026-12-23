package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue

// Models of the Mutator server response (`FetchConfigResponse` in `@magnus-ms/react-native-mutator` interfaces.ts).
//
// Parsing from JsonValue is lenient, like the Swift decoding: a missing or malformed field becomes null / empty / a
// neutral default, extra keys are ignored. Object keys inside values (parameter values, stratification rows, `raw`)
// are never rewritten. Where Swift's decoding of a whole array fails because one element fails to decode (an element
// that is not a JSON object), the array is treated as absent, as `lenient` does there.

/** Thrown inside one parse when Swift's decoder would throw; caught by the enclosing lenient accessor. */
private class DecodeFailure : Exception() {
    override fun fillInStackTrace(): Throwable = this
}

private fun obj(v: JsonValue?): Map<String, JsonValue>? = (v as? JsonValue.Obj)?.value

/** A present, non-null member; null when absent or JSON null (`decodeIfPresent` semantics). */
private fun member(o: Map<String, JsonValue>, key: String): JsonValue? {
    val v = o[key]
    return if (v == null || v == JsonValue.Null) null else v
}

private fun lenientString(o: Map<String, JsonValue>, key: String): String? = (member(o, key) as? JsonValue.Str)?.value

private fun lenientDouble(o: Map<String, JsonValue>, key: String): Double? = (member(o, key) as? JsonValue.Number)?.value

/** An integral number within the 64-bit range (Swift `Int`); 1.0 is accepted, 1.5, strings and bools are not. */
internal fun asLong(v: JsonValue?): Long? {
    val d = (v as? JsonValue.Number)?.value ?: return null
    // -2^63 is representable; 2^63 is the first double above Long.MAX_VALUE.
    if (d != Math.rint(d) || d < -9.223372036854775808E18 || d >= 9.223372036854775808E18) return null
    return d.toLong()
}

private fun lenientLong(o: Map<String, JsonValue>, key: String): Long? = asLong(member(o, key))

private fun lenientValue(o: Map<String, JsonValue>, key: String): JsonValue? = member(o, key)

/** JS truthiness of whatever is stored (the server may send 0/1 for a boolean). */
private fun truthy(o: Map<String, JsonValue>, key: String): Boolean {
    val v = member(o, key) ?: return false
    return Js.truthy(v)
}

/** Every element is parsed with [parse], which throws [DecodeFailure] for a bad one; a bad element drops the list. */
private fun <T> lenientList(o: Map<String, JsonValue>, key: String, parse: (JsonValue) -> T): List<T>? {
    val arr = (member(o, key) as? JsonValue.Arr)?.value ?: return null
    return try {
        arr.map(parse)
    } catch (e: DecodeFailure) {
        null
    }
}

private fun element(v: JsonValue): Map<String, JsonValue> = obj(v) ?: throw DecodeFailure()

internal data class Segment(
    val type: String = "",
    val option: String = "",
    val condition: String = "",
    /** TS declares `number[]` or `string[]`; elements are kept as sent so a number among strings stays a number. */
    val value: List<JsonValue>? = null,
) {
    companion object {
        /** Null when [v] is not a JSON object (Swift's keyed container would throw). */
        fun fromJson(v: JsonValue?): Segment? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): Segment {
            val o = element(v)
            return Segment(
                type = lenientString(o, "type") ?: "",
                option = lenientString(o, "option") ?: "",
                condition = lenientString(o, "condition") ?: "",
                value = (member(o, "value") as? JsonValue.Arr)?.value,
            )
        }
    }
}

internal data class PerformedEvent(
    val name: String = "",
    val condition: String = "",
    /** Number in TS, but a string was seen in the wild (`+count` is applied); null when absent or null. */
    val count: JsonValue? = null,
) {
    companion object {
        fun fromJson(v: JsonValue?): PerformedEvent? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): PerformedEvent {
            val o = element(v)
            return PerformedEvent(
                name = lenientString(o, "name") ?: "",
                condition = lenientString(o, "condition") ?: "",
                count = lenientValue(o, "count"),
            )
        }
    }
}

internal data class IdfmFilter(
    val condition: String? = null,
    val value: String? = null,
) {
    companion object {
        fun fromJson(v: JsonValue?): IdfmFilter? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): IdfmFilter {
            val o = element(v)
            return IdfmFilter(condition = lenientString(o, "condition"), value = lenientString(o, "value"))
        }
    }
}

internal data class ParameterCondition(
    val conditionId: Long,
    val value: JsonValue,
) {
    companion object {
        fun fromJson(v: JsonValue?): ParameterCondition? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): ParameterCondition {
            val o = element(v)
            return ParameterCondition(
                conditionId = lenientLong(o, "condition_id") ?: 0,
                value = lenientValue(o, "value") ?: JsonValue.Null,
            )
        }
    }
}

internal data class Parameter(
    val key: String,
    val value: JsonValue,
    val conditions: List<ParameterCondition> = emptyList(),
) {
    companion object {
        fun fromJson(v: JsonValue?): Parameter? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): Parameter {
            val o = element(v)
            return Parameter(
                key = lenientString(o, "key") ?: "",
                value = lenientValue(o, "value") ?: JsonValue.Null,
                conditions = lenientList(o, "conditions", ParameterCondition::parse) ?: emptyList(),
            )
        }
    }
}

internal data class Condition(
    val id: Long,
    val name: String = "",
    /**
     * Number in TS. Kept raw and optional: lodash `orderBy` treats undefined, null and numbers differently.
     * Absent key is Kotlin null; an explicit JSON null is [JsonValue.Null].
     */
    val priority: JsonValue? = null,
    val segments: List<Segment> = emptyList(),
    val performedEvents: List<PerformedEvent> = emptyList(),
    val idfm: IdfmFilter? = null,
) {
    companion object {
        fun fromJson(v: JsonValue?): Condition? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): Condition {
            val o = element(v)
            return Condition(
                id = lenientLong(o, "id") ?: 0,
                name = lenientString(o, "name") ?: "",
                // Not `member`: null and missing sort apart.
                priority = o["priority"],
                segments = lenientList(o, "segments", Segment::parse) ?: emptyList(),
                performedEvents = lenientList(o, "performed_events", PerformedEvent::parse) ?: emptyList(),
                idfm = member(o, "idfm")?.let { IdfmFilter.fromJson(it) },
            )
        }
    }
}

internal data class VariantParameter(
    val key: String,
    val value: JsonValue,
    val mergeValue: Boolean = false,
    val useDefaultValue: Boolean = false,
) {
    companion object {
        fun fromJson(v: JsonValue?): VariantParameter? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): VariantParameter {
            val o = element(v)
            return VariantParameter(
                key = lenientString(o, "key") ?: "",
                value = lenientValue(o, "value") ?: JsonValue.Null,
                mergeValue = truthy(o, "merge_value"),
                useDefaultValue = truthy(o, "use_default_value"),
            )
        }
    }
}

internal data class Variant(
    val id: Long,
    val name: String = "",
    /** Null or 0 means "unspecified" (double negation of v.percentage in TS). */
    val percentage: Double? = null,
    val parameters: List<VariantParameter> = emptyList(),
) {
    companion object {
        fun fromJson(v: JsonValue?): Variant? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): Variant {
            val o = element(v)
            return Variant(
                id = lenientLong(o, "id") ?: 0,
                name = lenientString(o, "name") ?: "",
                percentage = lenientDouble(o, "percentage"),
                parameters = lenientList(o, "parameters", VariantParameter::parse) ?: emptyList(),
            )
        }
    }
}

internal data class Experiment(
    val id: Long,
    val name: String = "",
    val status: String = "",
    val newUsersOnly: Boolean = false,
    val percentage: Double = 0.0,
    val segments: List<Segment> = emptyList(),
    val performedEvents: List<PerformedEvent> = emptyList(),
    val idfm: IdfmFilter? = null,
    val variants: List<Variant> = emptyList(),
) {
    companion object {
        fun fromJson(v: JsonValue?): Experiment? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): Experiment {
            val o = element(v)
            return Experiment(
                id = lenientLong(o, "id") ?: 0,
                name = lenientString(o, "name") ?: "",
                status = lenientString(o, "status") ?: "",
                newUsersOnly = truthy(o, "new_users_only"),
                percentage = lenientDouble(o, "percentage") ?: 0.0,
                segments = lenientList(o, "segments", Segment::parse) ?: emptyList(),
                performedEvents = lenientList(o, "performed_events", PerformedEvent::parse) ?: emptyList(),
                idfm = member(o, "idfm")?.let { IdfmFilter.fromJson(it) },
                variants = lenientList(o, "variants", Variant::parse) ?: emptyList(),
            )
        }
    }
}

/** `{ experiment_id, variant_id }`: a chosen variant (saved selection, `active_experiments`, suggestion). */
internal data class SelectedVariant(
    val experimentId: Long,
    val variantId: Long,
) {
    /** `{"experiment_id":…,"variant_id":…}`, as the synthesized Swift `Codable` encodes it. */
    fun toJson(): JsonValue = JsonValue.Obj(
        linkedMapOf(
            "experiment_id" to JsonValue.Number(experimentId.toDouble()),
            "variant_id" to JsonValue.Number(variantId.toDouble()),
        ),
    )

    companion object {
        /** Strict, like Swift's synthesized `Decodable`: both ints are required. Null on any failure. */
        fun fromJson(v: JsonValue?): SelectedVariant? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): SelectedVariant {
            val o = element(v)
            return SelectedVariant(
                experimentId = asLong(o["experiment_id"]) ?: throw DecodeFailure(),
                variantId = asLong(o["variant_id"]) ?: throw DecodeFailure(),
            )
        }
    }
}

/**
 * `ExperimentsStratificationItem` in TS: `{ experiment_id, stratification: VariantStratificationItem[] }`.
 * Rows are kept raw (`campaign_id`, `count`, `country`, `source`, `variant_id`): TS filters them with
 * `_.filter(rows, params)` where a missing key and `null` differ.
 */
internal data class StratificationItem(
    val experimentId: Long,
    val stratification: List<Map<String, JsonValue>> = emptyList(),
) {
    companion object {
        fun fromJson(v: JsonValue?): StratificationItem? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): StratificationItem {
            val o = element(v)
            return StratificationItem(
                experimentId = lenientLong(o, "experiment_id") ?: 0,
                stratification = lenientList(o, "stratification", ::element) ?: emptyList(),
            )
        }
    }
}

internal data class RemoteConfigPayload(
    val conditions: List<Condition> = emptyList(),
    val parameters: List<Parameter> = emptyList(),
) {
    companion object {
        fun fromJson(v: JsonValue?): RemoteConfigPayload? = try {
            parse(v ?: JsonValue.Null)
        } catch (e: DecodeFailure) {
            null
        }

        internal fun parse(v: JsonValue): RemoteConfigPayload {
            val o = element(v)
            return RemoteConfigPayload(
                conditions = lenientList(o, "conditions", Condition::parse) ?: emptyList(),
                parameters = lenientList(o, "parameters", Parameter::parse) ?: emptyList(),
            )
        }
    }
}

/**
 * The `/remote-config` response. [fromJson] returns null without `remote_config` (TS destructures it
 * unconditionally). [raw] is the whole response as received, for the cache.
 */
internal data class FetchConfigResponse(
    val country: String?,
    val experiments: List<Experiment>,
    val remoteConfig: RemoteConfigPayload,
    /** `active_experiments` */
    val activeExperiments: List<SelectedVariant>?,
    /** `experiments_stratification` */
    val experimentsStratification: List<StratificationItem>?,
    /** `experiments_stratification_suggestion` */
    val experimentsStratificationSuggestion: List<SelectedVariant>?,
    val raw: JsonValue,
) {
    /**
     * `country` with the JS tri-state kept (`country` is null for both): null is a missing key (`undefined`),
     * [JsonValue.Null] an explicit null, otherwise the value as sent. Read from [raw].
     */
    val countryValue: JsonValue? get() = obj(raw)?.get("country")

    /** Serialises [raw], so a cached response round-trips unchanged. */
    fun toJson(): JsonValue = raw

    companion object {
        fun fromJson(v: JsonValue?): FetchConfigResponse? = try {
            val value = v ?: JsonValue.Null
            val o = element(value)
            FetchConfigResponse(
                country = lenientString(o, "country"),
                experiments = lenientList(o, "experiments", Experiment::parse) ?: emptyList(),
                remoteConfig = RemoteConfigPayload.parse(o["remote_config"] ?: throw DecodeFailure()),
                activeExperiments = lenientList(o, "active_experiments", SelectedVariant::parse),
                experimentsStratification = lenientList(o, "experiments_stratification", StratificationItem::parse),
                experimentsStratificationSuggestion =
                    lenientList(o, "experiments_stratification_suggestion", SelectedVariant::parse),
                raw = value,
            )
        } catch (e: DecodeFailure) {
            null
        }
    }
}
