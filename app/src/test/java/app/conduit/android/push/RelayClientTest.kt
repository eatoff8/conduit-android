package app.conduit.android.push

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The relay's HTTP API as the app calls it (`relay/src/server.mjs`). */
class RelayClientTest {

    private lateinit var server: MockWebServer
    private val client = RelayClient(OkHttpClient())

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun relayUrl(): String = server.url("/").toString().trimEnd('/')

    @Test
    fun `relay calls time out and refuse to follow redirects off https`() {
        val shared = OkHttpClient.Builder().readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val derived = RelayClient(shared).client

        assertEquals(RelayClient.CALL_TIMEOUT_SECONDS * 1000, derived.readTimeoutMillis.toLong())
        assertEquals(RelayClient.CALL_TIMEOUT_SECONDS * 1000, derived.callTimeoutMillis.toLong())
        assertFalse(derived.followSslRedirects)
        assertEquals(0, shared.readTimeoutMillis)
    }

    @Test
    fun `registration posts the app id, token and preferences`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"installation":{"id":"inst-1"},"credential":"inst-1.secret","relay_url":"https://relay.test"}""",
            ),
        )

        val registration = client.register(relayUrl(), "abc123:APA91bTOKEN", NotificationPreferences())

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/installations", recorded.path)
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals(RelayClient.BUNDLE_ID, body["bundle_id"]!!.jsonPrimitive.content)
        assertEquals("abc123:APA91bTOKEN", body["device_token"]!!.jsonPrimitive.content)
        assertEquals("production", body["environment"]!!.jsonPrimitive.content)
        assertTrue(body["preferences"]!!.jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("inst-1", registration.installationId)
        assertEquals("inst-1.secret", registration.credential)
        assertEquals("https://relay.test", registration.relayUrl)
    }

    @Test
    fun `an update carries the bearer credential`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installation":{"voip":false}}"""))

        val accepted = client.update(relayUrl(), "inst-1", "inst-1.secret", "new-token", NotificationPreferences())

        assertTrue(accepted)
        val recorded = server.takeRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("/v1/installations/inst-1", recorded.path)
        assertEquals("Bearer inst-1.secret", recorded.getHeader("Authorization"))
        assertEquals(
            "new-token",
            Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["device_token"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `an update the relay no longer knows says so instead of throwing`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))

        assertFalse(client.update(relayUrl(), "inst-1", "inst-1.secret", "new-token", NotificationPreferences()))
    }

    @Test
    fun `disable deletes the installation`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        client.delete(relayUrl(), "inst-1", "inst-1.secret")

        val recorded = server.takeRequest()
        assertEquals("DELETE", recorded.method)
        assertEquals("/v1/installations/inst-1", recorded.path)
        assertEquals("Bearer inst-1.secret", recorded.getHeader("Authorization"))
    }

    @Test
    fun `a pairing code is bound to the saved dashboard`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"pairing_code":"ABCDE-FGHJK","expires_at":"2026-12-08T10:00:00Z"}"""),
        )

        val pairing = client.createPairing(
            relayUrl = relayUrl(),
            installationId = "inst-1",
            credential = "inst-1.secret",
            dashboardId = "11111111-2222-3333-4444-555555555555",
        )

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/v1/installations/inst-1/pairings", recorded.path)
        assertEquals("Bearer inst-1.secret", recorded.getHeader("Authorization"))
        assertEquals(
            "11111111-2222-3333-4444-555555555555",
            Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject["dashboard_id"]!!.jsonPrimitive.content,
        )
        assertEquals("ABCDE-FGHJK", pairing.code)
        assertEquals("2026-12-08T10:00:00Z", pairing.expiresAt)
    }

    @Test
    fun `a credential is never sent over a plain transport`() = runBlocking {
        try {
            client.register("http://example.com", "token", NotificationPreferences())
            fail("registration should have been refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("HTTPS"))
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `loopback http is allowed, as iOS allows it for development`() {
        assertTrue(RelayClient.allowsCredentialTransport("http://127.0.0.1:9120".toHttpUrl()))
        assertFalse(RelayClient.allowsCredentialTransport("http://192.168.1.10:9120".toHttpUrl()))
        assertTrue(RelayClient.allowsCredentialTransport("https://relay.test".toHttpUrl()))
    }

    // 43 base64url chars, the relay's nonce shape (see TokenProofTest).
    private val proofNonce = "AbC123_-".repeat(5) + "AbC"

    private fun bodyOf(recorded: RecordedRequest) =
        Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject

    /**
     * Plays the relay+FCM side of token proof: a challenge request gets the
     * nonce delivered to [RelayClient.onTokenChallenge] (as
     * ConduitMessagingService routes it) and a 202; every other request takes
     * the next enqueued response. Deterministic, because the client opens its
     * waiter slot before sending the challenge request.
     */
    private fun deliveringChallenges() {
        server.dispatcher = object : QueueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/v1/token-challenges") {
                    client.onTokenChallenge(proofNonce)
                    MockResponse().setResponseCode(202).setBody("""{"challenge_sent":true,"expires_in":600}""")
                } else {
                    super.dispatch(request)
                }
        }
    }

    @Test
    fun `registration answers token_proof_required with a pushed challenge`() = runBlocking {
        deliveringChallenges()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"installation":{"id":"inst-1"},"credential":"inst-1.secret","relay_url":"https://relay.test"}""",
            ),
        )

        val registration = client.register(relayUrl(), "abc123:APA91bTOKEN", NotificationPreferences())
        assertEquals("inst-1", registration.installationId)

        val first = server.takeRequest()
        assertEquals("/v1/installations", first.path)
        assertFalse(bodyOf(first).containsKey("token_proof"))

        val challenge = server.takeRequest()
        assertEquals("POST", challenge.method)
        assertEquals("/v1/token-challenges", challenge.path)
        val asked = bodyOf(challenge)
        assertEquals(RelayClient.BUNDLE_ID, asked["bundle_id"]!!.jsonPrimitive.content)
        assertEquals("production", asked["environment"]!!.jsonPrimitive.content)
        assertEquals("abc123:APA91bTOKEN", asked["device_token"]!!.jsonPrimitive.content)
        assertFalse(asked.containsKey("token_proof"))

        val proved = server.takeRequest()
        assertEquals("/v1/installations", proved.path)
        val resent = bodyOf(proved)
        // The proof is the pushed nonce itself, verbatim (relay `token_proof`).
        assertEquals(proofNonce, resent["token_proof"]!!.jsonPrimitive.content)
        assertEquals("abc123:APA91bTOKEN", resent["device_token"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a token change answers token_proof_required the same way`() = runBlocking {
        deliveringChallenges()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"installation":{"voip":false}}"""))

        assertTrue(client.update(relayUrl(), "inst-1", "inst-1.secret", "new-token", NotificationPreferences()))

        val first = server.takeRequest()
        assertEquals("PUT", first.method)
        assertFalse(bodyOf(first).containsKey("token_proof"))

        val challenge = server.takeRequest()
        assertEquals("/v1/token-challenges", challenge.path)
        assertEquals("new-token", bodyOf(challenge)["device_token"]!!.jsonPrimitive.content)

        val proved = server.takeRequest()
        assertEquals("PUT", proved.method)
        assertEquals("Bearer inst-1.secret", proved.getHeader("Authorization"))
        assertEquals(proofNonce, bodyOf(proved)["token_proof"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a proof that never arrives fails kindly instead of waiting forever`() = runBlocking {
        val impatient = RelayClient(OkHttpClient(), tokenProofTimeoutMs = 200)
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"challenge_sent":true,"expires_in":600}"""))

        try {
            impatient.register(relayUrl(), "token", NotificationPreferences())
            fail("registration should have been refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("proof"))
            assertFalse(e.message!!.contains("RELAY_TOKEN_PROOF"))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a refused proof keeps words a person can act on`() = runBlocking {
        deliveringChallenges()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_required"}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"token_proof_invalid"}"""))

        try {
            client.register(relayUrl(), "token", NotificationPreferences())
            fail("registration should have been refused")
        } catch (e: PushException) {
            assertTrue(e.message!!.contains("registration proof"))
            assertFalse(e.message!!.contains("RELAY_TOKEN_PROOF"))
        }
    }

}
