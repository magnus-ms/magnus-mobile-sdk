package ms.magnus.sdk.mutator

import ms.magnus.sdk.core.HttpError
import ms.magnus.sdk.core.HttpResult
import ms.magnus.sdk.core.JsonValue
import ms.magnus.sdk.support.FakeHTTP
import ms.magnus.sdk.support.get
import ms.magnus.sdk.support.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.URI

class MutatorApiTests {
    private fun query(http: FakeHTTP, i: Int): String? = URI(http.requests[i].url).rawQuery

    @Test
    fun fetchQuery() {
        val http = FakeHTTP()
        val api = MutatorApi("T", http)
        api.fetchConfig(StratParams.of(country = null, source = "fb", campaignId = "7"), 3000) {}
        assertEquals(
            "https://mutator.magnus.ms/api/v2.0/config?with=experiments_stratification_suggestion,country&country&source=fb&campaign_id=7",
            http.requests[0].url,
        )
        api.fetchConfig(StratParams(), 3000) {}
        assertEquals("with=experiments_stratification,country&country&source&campaign_id", query(http, 1))

        val r = http.requests[0]
        assertEquals("GET", r.method)
        assertNull(r.body)
        assertEquals(mapOf("Authorization" to "Bearer T", "Accept" to "application/json"), r.headers)
        assertEquals(3000, r.timeoutMs)
    }

    /** `country` keeps the JS tri-state (absent: omitted, null: bare key); values go through `encodeURIComponent`. */
    @Test
    fun fetchQueryCountryTriStateAndEncoding() {
        val http = FakeHTTP()
        val api = MutatorApi("T", http)
        api.fetchConfig(StratParams(JsonValue.Str("DE"), "a b&c=d/é", null), 3000) {}
        api.fetchConfig(StratParams(null, null, "x"), 3000) {}
        api.fetchConfig(StratParams(JsonValue.Null, "A-z_0.9!~*'()", "1+1"), 3000) {}
        assertEquals(
            listOf(
                "with=experiments_stratification_suggestion,country&country=DE&source=a%20b%26c%3Dd%2F%C3%A9&campaign_id",
                "with=experiments_stratification,country&source&campaign_id=x",
                "with=experiments_stratification_suggestion,country&country&source=A-z_0.9!~*'()&campaign_id=1%2B1",
            ),
            http.requests.indices.map { query(http, it) },
        )
    }

    private val ids = VariantIds("M", "", "V", null)

    @Test
    fun variantsBody() {
        val api = MutatorApi("T", FakeHTTP())
        val variants = listOf(SelectedVariant(10, 101), SelectedVariant(12, 121))
        val r = api.variantsRequest(variants, StratParams(JsonValue.Str("DE"), "fb", null), ids)!!
        assertEquals("POST", r.method)
        assertEquals("https://mutator.magnus.ms/api/v2.0/experiment-variant", r.url)
        assertNull(URI(r.url).query)
        assertEquals(
            mapOf("Authorization" to "Bearer T", "Accept" to "application/json", "Content-Type" to "application/json"),
            r.headers,
        )
        assertEquals(
            json(
                """{"idfm":"M","idfa":"","idfv":"V","uid":null,
                   "variants":[{"experiment_id":10,"variant_id":101},{"experiment_id":12,"variant_id":121}],
                   "country":"DE","source":"fb","campaign_id":null}""",
            ),
            JsonValue.parse(String(r.body!!, Charsets.UTF_8)),
        )

        // An undefined country (the config had no `country` key) is left out, as `JSON.stringify` drops undefined.
        val r2 = api.variantsRequest(
            listOf(variants[0]), StratParams(null, null, "7"), VariantIds("M", "A", "V", "U"),
        )!!
        assertEquals(
            json(
                """{"idfm":"M","idfa":"A","idfv":"V","uid":"U","variants":[{"experiment_id":10,"variant_id":101}],
                   "source":null,"campaign_id":"7"}""",
            ),
            JsonValue.parse(String(r2.body!!, Charsets.UTF_8)),
        )
        // A null country is sent as null.
        val r3 = api.variantsRequest(listOf(variants[0]), StratParams(JsonValue.Null), ids)!!
        assertEquals(JsonValue.Null, JsonValue.parse(String(r3.body!!, Charsets.UTF_8))["country"])
    }

    @Test
    fun missingRemoteConfigIsFailure() {
        val http = FakeHTTP()
        val api = MutatorApi("T", http)
        val results = ArrayList<FetchResult>()
        repeat(5) { api.fetchConfig(StratParams(), 3000) { results.add(it) } }
        http.respond(0, HttpResult.Success("{}".toByteArray()))
        http.respond(1, HttpResult.Success("not json".toByteArray()))
        http.respond(2, HttpResult.Success("""{"remote_config":null}""".toByteArray()))
        http.respond(3, HttpResult.Failure(HttpError.Status(500)))
        http.respond(
            4,
            HttpResult.Success("""{"country":"DE","remote_config":{"conditions":[],"parameters":[]}}""".toByteArray()),
        )
        assertEquals(5, results.size)
        for (r in results.take(3)) {
            if (r is FetchResult.Success) fail("a response without remote_config must fail")
        }
        val failed = results[3]
        assertTrue("500 must pass through", failed is FetchResult.Failure && failed.error == HttpError.Status(500))
        val ok = results[4]
        assertTrue("a valid response must decode", ok is FetchResult.Success)
        assertEquals("DE", (ok as FetchResult.Success).response.country)
    }

    @Test
    fun malformedUrlIsRejected() {
        assertNull(MutatorApi.validUrl("https://mutator.magnus.ms/api v2"))
        assertEquals("https://mutator.magnus.ms/x", MutatorApi.validUrl("https://mutator.magnus.ms/x"))
        assertNull("a relative URL is not what the client opens", MutatorApi.validUrl("/api/v2.0/config"))
        assertNull("an unknown scheme", MutatorApi.validUrl("foo://mutator.magnus.ms/x"))
        assertNull("no scheme", MutatorApi.validUrl("mutator.magnus.ms/x"))
    }

    @Test
    fun encodeUriComponentHexIsUpperCaseAscii() {
        assertEquals("%C3%A9%F0%9F%98%80%0A", MutatorApi.encodeURIComponent("é😀\n"))
    }
}
