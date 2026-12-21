package ms.magnus.sdk.core

import ms.magnus.sdk.mutator.Attribution
import java.util.UUID

/**
 * Identifiers every request carries. Values live in the key-value store under `identity/...`.
 *
 * `idfm` is minted (random lowercase UUID) and persisted only when none is stored (or the stored content is not a
 * non-empty JSON string: corrupt, warned about). A stored non-empty string is kept as-is even if it is not a valid
 * UUID. A stored `idfm` that exists but cannot be read makes the constructor throw, and nothing is written. There is
 * no way to set it from outside.
 *
 * Every value is read from the store once, at init, and kept in memory; getters never touch the disk.
 * Setters update memory and persist at once (a failed write still leaves the new value in memory); an empty string is
 * stored as null. Built only after the storage gate opens. Not thread-safe: the core thread only.
 */
internal class Identity(private val store: KeyValueStore) {
    val idfm: String
    private var uidValue: String?
    private var adjustIdValue: String?
    private var appsFlyerIdValue: String?
    private var attributionValue: Attribution?

    init {
        // Throws when the file exists but cannot be read: the id is then neither used nor replaced.
        val bytes = store.existingData(IDFM)
        val stored = bytes?.let { (JsonValue.parse(String(it, Charsets.UTF_8)) as? JsonValue.Str)?.value }
        if (stored != null && stored.isNotEmpty()) {
            idfm = stored
        } else {
            if (bytes != null) Log.warn("identity: the stored idfm is corrupt, a new one is minted")
            val fresh = UUID.randomUUID().toString()
            store.putJson(JsonValue.Str(fresh), IDFM)
            idfm = fresh
        }
        uidValue = nonEmpty(readString(UID))
        adjustIdValue = nonEmpty(readString(ADJUST_ID))
        appsFlyerIdValue = nonEmpty(readString(APPSFLYER_ID))
        attributionValue = decode(store.getJson(ATTRIBUTION))
    }

    var uid: String?
        get() = uidValue
        set(value) {
            uidValue = write(value, UID)
        }

    var adjustId: String?
        get() = adjustIdValue
        set(value) {
            adjustIdValue = write(value, ADJUST_ID)
        }

    var appsFlyerId: String?
        get() = appsFlyerIdValue
        set(value) {
            appsFlyerIdValue = write(value, APPSFLYER_ID)
        }

    /** `null` = never set. Organic is `Attribution(null, null)`. */
    var attribution: Attribution?
        get() = attributionValue
        set(value) {
            val v = value?.let { Attribution(nonEmpty(it.source), nonEmpty(it.campaignId)) }
            attributionValue = v
            store.putJson(v?.let { encode(it) }, ATTRIBUTION)
        }

    private fun readString(key: String): String? = (store.getJson(key) as? JsonValue.Str)?.value

    /** Persists the value (null for empty) and returns what is kept in memory. */
    private fun write(value: String?, key: String): String? {
        val v = nonEmpty(value)
        store.putJson(v?.let { JsonValue.Str(it) }, key)
        return v
    }

    private companion object {
        const val IDFM = "identity/idfm"
        const val UID = "identity/uid"
        const val ADJUST_ID = "identity/adjust_id"
        const val APPSFLYER_ID = "identity/appsflyer_id"
        const val ATTRIBUTION = "identity/attribution"

        fun nonEmpty(s: String?): String? = if (s.isNullOrEmpty()) null else s

        /** Like Swift's synthesized Codable: a null field is left out, so organic is `{}`. */
        fun encode(a: Attribution): JsonValue {
            val m = LinkedHashMap<String, JsonValue>()
            a.source?.let { m["source"] = JsonValue.Str(it) }
            a.campaignId?.let { m["campaignId"] = JsonValue.Str(it) }
            return JsonValue.Obj(m)
        }

        /** A stored value that is not an object of optional strings reads as never set, like a failed decode. */
        fun decode(v: JsonValue?): Attribution? {
            val obj = (v as? JsonValue.Obj)?.value ?: return null
            val source = obj["source"]
            val campaign = obj["campaignId"]
            if ((source != null && source !is JsonValue.Str && source !is JsonValue.Null) ||
                (campaign != null && campaign !is JsonValue.Str && campaign !is JsonValue.Null)
            ) return null
            return Attribution((source as? JsonValue.Str)?.value, (campaign as? JsonValue.Str)?.value)
        }
    }
}
