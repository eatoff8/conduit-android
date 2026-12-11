package app.conduit.android.push

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The relay's registration-proof nonce as the app reads it
 * (`relay/src/token-proof.mjs`, `relay/test/token-proof.e2e.test.mjs`): the
 * proof is the nonce itself, sent back verbatim as `token_proof`.
 */
class TokenProofTest {

    // 43 base64url chars, the relay's nonce shape (32 random bytes).
    private val nonce = "AbC123_-".repeat(5) + "AbC"

    private fun payload(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `a challenge push is recognised and its nonce read`() {
        val challenge = payload(
            """{"aps":{"content-available":1},"conduit_token_challenge":"$nonce"}""",
        )

        assertEquals(43, nonce.length)
        assertTrue(TokenProofChallenges.isChallengePayload(challenge))
        assertEquals(nonce, TokenProofChallenges.nonceFromPayload(challenge))
        assertTrue(TokenProofChallenges.isValidNonce(nonce))
    }

    @Test
    fun `a notification payload is not a challenge`() {
        val notification = payload("""{"aps":{"alert":{"title":"Hi"}}}""")

        assertFalse(TokenProofChallenges.isChallengePayload(notification))
        assertNull(TokenProofChallenges.nonceFromPayload(notification))
    }

    @Test
    fun `malformed nonces are refused, as the relay refuses them`() {
        // The relay's NONCE_PATTERN: exactly 43 of [A-Za-z0-9_-].
        for (bad in listOf("", "short", "A".repeat(42), "A".repeat(44), "${"A".repeat(42)}!")) {
            assertFalse("'$bad'", TokenProofChallenges.isValidNonce(bad))
            val challenge = payload("""{"conduit_token_challenge":"$bad"}""")
            assertTrue(TokenProofChallenges.isChallengePayload(challenge))
            assertNull(TokenProofChallenges.nonceFromPayload(challenge))
        }
        // Not even a string.
        assertNull(TokenProofChallenges.nonceFromPayload(payload("""{"conduit_token_challenge":42}""")))
    }

    @Test
    fun `a delivered nonce reaches the registration waiting on it`() = runBlocking {
        val challenges = TokenProofChallenges()
        val waiting = async { challenges.begin().await() }

        assertTrue(challenges.deliver(nonce))
        assertEquals(nonce, waiting.await())
        // Once delivered (and once cleared), nothing takes a second nonce.
        assertFalse(challenges.deliver(nonce))
    }

    @Test
    fun `a malformed delivery does not complete the waiter`() = runBlocking {
        val challenges = TokenProofChallenges()
        val waiting = challenges.begin()

        assertFalse(challenges.deliver("short"))
        assertFalse(waiting.isCompleted)

        challenges.clear(waiting)
        assertFalse(challenges.deliver(nonce))
    }

    @Test
    fun `a nonce delivered with nobody waiting is dropped`() {
        assertFalse(TokenProofChallenges().deliver(nonce))
    }
}
