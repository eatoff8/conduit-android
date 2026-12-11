package app.conduit.android.push

import app.conduit.android.net.RpcError
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** Issue #145: a workstream approval's tap must open a chat Hermes can resume. */
class TapChatTest {

    @After
    fun tearDown() {
        ChatAlternateIds.clear()
        VisibleChat.clear()
    }

    private fun notFound() = RpcError(code = -32000, message = "not_found", data = null, method = "session.resume")

    @Test
    fun `a single id resumes directly without extra calls`() = runBlocking {
        val tried = mutableListOf<String>()
        val result = TapChat.resumeWithFallback("a", emptyList()) { id ->
            tried += id
            "resumed-$id"
        }
        assertEquals("resumed-a", result)
        assertEquals(listOf("a"), tried)
    }

    @Test
    fun `not_found on the first id falls back to the next one and returns its result`() = runBlocking {
        val tried = mutableListOf<String>()
        val result = TapChat.resumeWithFallback("agent:main:x", listOf("local-abc")) { id ->
            tried += id
            if (id == "agent:main:x") throw notFound()
            "resumed-$id"
        }
        assertEquals("resumed-local-abc", result)
        assertEquals(listOf("agent:main:x", "local-abc"), tried)
    }

    @Test
    fun `a network failure rethrows immediately without trying alternates`() = runBlocking {
        val tried = mutableListOf<String>()
        try {
            TapChat.resumeWithFallback("a", listOf("b", "c")) { id ->
                tried += id
                throw IOException("offline")
            }
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("offline", e.message)
        }
        assertEquals(listOf("a"), tried)
    }

    @Test
    fun `JSON-RPC method not found does not fall back to alternates`() = runBlocking {
        val tried = mutableListOf<String>()
        try {
            TapChat.resumeWithFallback("a", listOf("b")) { id ->
                tried += id
                throw RpcError(code = -32601, message = "Method not found", data = null, method = "session.resume")
            }
            fail("expected RpcError")
        } catch (e: RpcError) {
            assertEquals(-32601, e.code)
        }
        assertEquals(listOf("a"), tried)
        assertFalse(TapChat.isNotFound(RpcError(code = -32000, message = "method_not_found", data = null, method = "session.resume")))
    }

    @Test
    fun `every id not found rethrows the primary not_found error`() = runBlocking {
        val tried = mutableListOf<String>()
        try {
            TapChat.resumeWithFallback("a", listOf("b", "c")) { id ->
                tried += id
                throw RpcError(code = -32000, message = "not_found:$id", data = null, method = "session.resume")
            }
            fail("expected RpcError")
        } catch (e: RpcError) {
            assertEquals("not_found:a", e.message)
        }
        assertEquals(listOf("a", "b", "c"), tried)
    }

    @Test
    fun `sanitizeAlternates trims, deduplicates, drops nulls blanks and primary, and caps at MAX_CANDIDATES`() {
        val raw = listOf(null, " ", "primary", "  alt1  ", "alt1", "", null, "alt2", "alt3", "alt4", "alt5")
        val clean = TapChat.sanitizeAlternates("primary", raw)
        assertEquals(listOf("alt1", "alt2", "alt3"), clean)
        assertEquals(TapChat.MAX_CANDIDATES - 1, clean.size)
    }

    @Test
    fun `resumeWithFallback enforces MAX_CANDIDATES cap even with unbounded input`() = runBlocking {
        val tried = mutableListOf<String>()
        val many = (1..20).map { "id-$it" }
        try {
            TapChat.resumeWithFallback("primary", many) { id ->
                tried += id
                throw notFound()
            }
            fail("expected RpcError")
        } catch (_: RpcError) {
            // expected
        }
        assertEquals(TapChat.MAX_CANDIDATES, tried.size)
        assertEquals(listOf("primary", "id-1", "id-2", "id-3"), tried)
    }

    @Test
    fun `ChatAlternateIds hands off once and evicts oldest entries when over capacity`() {
        ChatAlternateIds.put("agent:main:x", listOf(" local-abc ", "agent:main:x", ""))
        assertEquals(listOf("local-abc"), ChatAlternateIds.take("agent:main:x"))
        assertEquals(emptyList<String>(), ChatAlternateIds.take("agent:main:x"))

        for (i in 1..20) {
            ChatAlternateIds.put("k$i", listOf("alt-$i"))
        }
        assertEquals(emptyList<String>(), ChatAlternateIds.take("k1"))
        assertEquals(listOf("alt-20"), ChatAlternateIds.take("k20"))
    }

    @Test
    fun `VisibleChat matches when an alert's alternate session id is the chat on screen`() {
        VisibleChat.show(live = "live-1", stored = "local-abc", profile = "mira")
        assertTrue(
            VisibleChat.matches(
                sessionId = "agent:main:local:dm:local-abc",
                storedSessionId = null,
                profile = "mira",
                alternateSessionIds = listOf("agent:main:local:dm:local-abc", "local-abc"),
            ),
        )
        assertFalse(
            VisibleChat.matches(
                sessionId = "agent:main:local:dm:local-abc",
                storedSessionId = null,
                profile = "other-bot",
                alternateSessionIds = listOf("local-abc"),
            ),
        )
    }

    @Test
    fun `a waiting row keeps all its ids (capped) and its workstream`() {
        val response = Json.parseToJsonElement(
            """
            {"waiting": [{
              "id": "w1", "kind": "approval", "title": "Run it?",
              "session_ids": ["agent:main:x", " local-abc ", "agent:main:x", "", "extra-3", "extra-4", "extra-5"],
              "work": "W2"
            }]}
            """.trimIndent(),
        ).jsonObject
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(response, "default")
        assertEquals(1, alerts.size)
        assertEquals("agent:main:x", alerts[0].sessionId)
        assertEquals(listOf("agent:main:x", "local-abc", "extra-3", "extra-4"), alerts[0].sessionIds)
        assertEquals("W2", alerts[0].workRef)
    }

    @Test
    fun `a waiting row with a leading blank in session_ids still picks the first non-empty id`() {
        val response = Json.parseToJsonElement(
            """{"waiting": [{"id": "w3", "kind": "approval", "session_ids": ["", " ", "local-abc"]}]}""",
        ).jsonObject
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(response, "default")
        assertEquals(1, alerts.size)
        assertEquals("local-abc", alerts[0].sessionId)
        assertEquals(listOf("local-abc"), alerts[0].sessionIds)
    }

    @Test
    fun `a waiting row ignores non-string entries in session_ids`() {
        val response = Json.parseToJsonElement(
            """{"waiting": [{"id": "w4", "kind": "approval", "session_ids": [123, true, "local-abc", null]}]}""",
        ).jsonObject
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(response, "default")
        assertEquals(1, alerts.size)
        assertEquals("local-abc", alerts[0].sessionId)
        assertEquals(listOf("local-abc"), alerts[0].sessionIds)
    }

    @Test
    fun `NotificationActions pushTap preserves alternateSessionIds from session_ids`() {
        val payload = Json.parseToJsonElement(
            """
            {
              "conduit": {
                "type": "approval.needed",
                "profile": "mira",
                "session_id": "agent:main:local:dm:local-abc",
                "session_ids": ["agent:main:local:dm:local-abc", "local-abc", 42]
              }
            }
            """.trimIndent(),
        ).jsonObject
        val tap = NotificationActions.pushTap(
            payload = payload,
            records = emptyList(),
            knownGatewayIds = emptySet(),
            keysProvisioned = false,
        )
        assertEquals("agent:main:local:dm:local-abc", tap?.sessionId)
        assertEquals("mira", tap?.profile)
        assertEquals(listOf("local-abc"), tap?.alternateSessionIds)
    }

    @Test
    fun `a waiting row without work names none`() {
        val response: JsonObject = Json.parseToJsonElement(
            """{"waiting": [{"id": "w2", "kind": "approval", "session_ids": ["s1"]}]}""",
        ).jsonObject
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(response, "default")
        assertEquals(null, alerts[0].workRef)
    }
}
