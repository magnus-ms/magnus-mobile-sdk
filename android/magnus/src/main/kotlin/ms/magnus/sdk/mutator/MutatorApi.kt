package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.HttpClient
import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.HttpRequest
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.Js
import ms.magnus.sdk.core.JsonValue
import java.net.URL

/** The outcome of `GET /config`. */
internal sealed class FetchResult {
    class Success(val response: FetchConfigResponse) : FetchResult()
    class Failure(val error: HttpError) : FetchResult()
}

/** The identifiers a variant report carries, read by the caller at send time. */
internal class VariantIds(val idfm: String, val idfa: String, val idfv: String, val uid: String?)

/**
 * Mutator API v2.0: the config request and the variant report.
 *
 * - `GET /config`: the query is built as in the Magnus Web SDK: `with=...` first, then the stratification
 *   params `country`, `source`, `campaign_id` in that order; a null param is a bare key, an undefined one
 *   (`StratParams.country == null`) is left out, values go through `encodeURIComponent`. No `idfm`.
 * - `POST /experiment-variant` without a query, body `{ idfm, idfa, idfv, uid, variants, country, source,
 *   campaign_id }` as RN `api.ts` sends it.
 *
 * Not thread-safe: core thread only; the HTTP completion arrives there too.
 */
internal class MutatorApi(private val token: String, private val http: HttpClient) {
    /**
     * `GET /config`. [timeoutMs] is the request's idle timeout ([HttpRequest.timeoutMs]), not the readiness timeout.
     * A response that is not JSON or has no `remote_config` is a failure ([HttpError.Transport]), as in the
     * Magnus Web SDK.
     */
    fun fetchConfig(strat: StratParams, timeoutMs: Int, done: (FetchResult) -> Unit) {
        val url = validUrl(BASE_URL + "/config?" + configQuery(strat))
        if (url == null) {
            done(FetchResult.Failure(HttpError.Transport("Mutator: cannot build the config URL")))
            return
        }
        val request = HttpRequest(
            method = "GET",
            url = url,
            headers = linkedMapOf("Authorization" to "Bearer $token", "Accept" to "application/json"),
            body = null,
            timeoutMs = timeoutMs,
        )
        http.send(request) { result ->
            when (result) {
                is HttpResult.Failure -> done(FetchResult.Failure(result.error))
                is HttpResult.Success -> {
                    val parsed = JsonValue.parse(String(result.body, Charsets.UTF_8))
                    val response = FetchConfigResponse.fromJson(parsed)
                    if (response == null) {
                        done(FetchResult.Failure(HttpError.Transport("Mutator: config response has no remote_config")))
                    } else {
                        done(FetchResult.Success(response))
                    }
                }
            }
        }
    }

    /**
     * `POST /experiment-variant`. [ids] are read by the caller at send time; [strat] is what the variants were
     * chosen with. `null` only if the endpoint URL cannot be built (a constant: not expected).
     */
    fun variantsRequest(variants: List<SelectedVariant>, strat: StratParams, ids: VariantIds): HttpRequest? {
        val url = validUrl("$BASE_URL/experiment-variant") ?: return null
        val body = LinkedHashMap<String, JsonValue>()
        body["idfm"] = JsonValue.Str(ids.idfm)
        body["idfa"] = JsonValue.Str(ids.idfa)
        body["idfv"] = JsonValue.Str(ids.idfv)
        body["uid"] = ids.uid?.let { JsonValue.Str(it) } ?: JsonValue.Null
        body["variants"] = JsonValue.Arr(variants.map { it.toJson() })
        for ((key, value) in stratEntries(strat)) {
            // `JSON.stringify` drops an undefined value.
            if (value != null) body[key] = value
        }
        return HttpRequest(
            method = "POST",
            url = url,
            headers = linkedMapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/json",
                "Content-Type" to "application/json",
            ),
            body = JsonValue.Obj(body).toJson().toByteArray(Charsets.UTF_8),
            timeoutMs = VARIANT_TIMEOUT_MS,
        )
    }

    companion object {
        const val BASE_URL = "https://mutator.magnus.ms/api/v2.0"

        /** Idle timeout of the variant report. */
        const val VARIANT_TIMEOUT_MS = 30_000

        /**
         * [url] when `HttpURLConnection` could open it (an absolute URL with a known scheme that is also a valid URI),
         * otherwise `null` (the caller drops the item, as Swift's `URL?` does).
         */
        fun validUrl(url: String): String? = try {
            URL(url).toURI()
            url
        } catch (e: Exception) {
            null
        }

        /** `with=experiments_stratification[_suggestion],country`, then `country`, `source`, `campaign_id`. */
        fun configQuery(strat: StratParams): String {
            val with = listOf(
                if (strat.source == null) "experiments_stratification" else "experiments_stratification_suggestion",
                "country",
            )
            val parts = ArrayList<String>()
            parts.add("with=" + with.joinToString(","))
            for ((key, value) in stratEntries(strat)) {
                if (value == null) continue // undefined: skipped
                if (value == JsonValue.Null) {
                    parts.add(encodeURIComponent(key))
                } else {
                    parts.add(encodeURIComponent(key) + "=" + encodeURIComponent(Js.string(value)))
                }
            }
            return parts.joinToString("&")
        }

        /**
         * The stratification params in the order of RN's `_params` (`country`, `source`, `campaign_id`);
         * null is `undefined`, [JsonValue.Null] is null.
         */
        private fun stratEntries(strat: StratParams): List<Pair<String, JsonValue?>> = listOf(
            "country" to strat.country,
            "source" to (strat.source?.let { JsonValue.Str(it) } ?: JsonValue.Null),
            "campaign_id" to (strat.campaignId?.let { JsonValue.Str(it) } ?: JsonValue.Null),
        )

        private const val HEX = "0123456789ABCDEF"

        /** JS `encodeURIComponent`: every UTF-8 byte except `A-Z a-z 0-9 - _ . ! ~ * ' ( )` becomes `%XX`. */
        fun encodeURIComponent(s: String): String {
            val out = StringBuilder()
            for (b in s.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xFF
                val safe = c in 0x41..0x5A || c in 0x61..0x7A || c in 0x30..0x39 ||
                    c == 0x2D || c == 0x5F || c == 0x2E || c == 0x21 || c == 0x7E ||
                    c == 0x2A || c == 0x27 || c == 0x28 || c == 0x29
                if (safe) out.append(c.toChar()) else out.append('%').append(HEX[c shr 4]).append(HEX[c and 0xF])
            }
            return out.toString()
        }
    }
}
