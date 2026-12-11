package app.conduit.android.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Registration token proof (#105; relay `relay/src/token-proof.mjs`, #142/#146).
 *
 * The relay proves a phone holds the device token it registers: the phone asks
 * for a challenge (`POST /v1/token-challenges`), the relay pushes a one-time
 * nonce to that token, and only the phone holding the token can send it back
 * verbatim as `token_proof` with the registration (or a device-token change).
 * The server (`TokenChallenges.verify`) matches the proof against the SHA-256
 * of each nonce it issued, so the client computes nothing — it carries the
 * nonce unchanged.
 *
 * On Android the nonce arrives as a data-only FCM push: the relay's payload
 * (`{aps: {content-available: 1}, conduit_token_challenge: <nonce>}`) is the
 * FCM `payload` string, decoded by [ConduitMessagingService] and handed here.
 * Challenges live in memory only on the relay (10-minute TTL), so a lost push
 * just means asking again.
 */
class TokenProofChallenges {

    private val lock = Any()

    /** The registration currently waiting for its nonce, if any. */
    private var pending: CompletableDeferred<String>? = null

    /**
     * Opens the slot a registration will wait in. Called *before* the challenge
     * is requested, so a nonce pushed faster than the relay's 202 answer comes
     * back is still caught. Only one registration waits at a time; asking again
     * replaces the earlier waiter, which then times out.
     */
    internal fun begin(): CompletableDeferred<String> = synchronized(lock) {
        CompletableDeferred<String>().also { pending = it }
    }

    /** Clears [deferred] once its registration is done with it. */
    internal fun clear(deferred: CompletableDeferred<String>) {
        synchronized(lock) {
            if (pending === deferred) pending = null
        }
    }

    /**
     * Hands a nonce delivered by FCM to the waiting registration.
     *
     * @return true when a registration was waiting and took it.
     */
    fun deliver(nonce: String): Boolean {
        if (!isValidNonce(nonce)) return false
        val waiting = synchronized(lock) { pending } ?: return false
        return waiting.complete(nonce)
    }

    companion object {
        /** The payload key carrying the nonce (relay `TOKEN_CHALLENGE_KEY`). */
        const val PAYLOAD_KEY = "conduit_token_challenge"

        /** The relay's nonce shape: 32 random bytes, base64url (`NONCE_PATTERN`). */
        private val NONCE_PATTERN = Regex("^[A-Za-z0-9_-]{43}$")

        fun isValidNonce(nonce: String): Boolean = NONCE_PATTERN.matches(nonce)

        /** Whether [payload] is a token-challenge push rather than a notification. */
        fun isChallengePayload(payload: JsonObject): Boolean = payload.containsKey(PAYLOAD_KEY)

        /**
         * The nonce a challenge [payload] carries, or null when it carries none
         * (or a malformed one the relay would refuse anyway).
         */
        fun nonceFromPayload(payload: JsonObject): String? {
            val nonce = (payload[PAYLOAD_KEY] as? JsonPrimitive)?.contentOrNull ?: return null
            return nonce.takeIf { isValidNonce(it) }
        }
    }
}
