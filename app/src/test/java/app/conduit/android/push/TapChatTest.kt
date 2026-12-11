package app.conduit.android.push

import app.conduit.android.net.RpcError
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** Issue #145: a workstream approval's tap must open a chat Hermes can resume. */
class TapChatTest {

    private fun notFound() = RpcError(code = -32000, message = "not_found", data = null, method = "session.resume")

    @Test
    fun `a tap with one id opens it without asking Hermes`() = runBlocking {
        var asked = 0
        val chat = TapChat.resolve(PushTap(sessionId = "a", profile = null)) { asked += 1 }
        assertEquals("a", chat)
        assertEquals(0, asked)
    }

    @Test
    fun `not_found on the first id opens the next one`() = runBlocking {
        val tried = mutableListOf<String>()
        val tap = PushTap(sessionId = "agent:main:x", profile = "default", alternateSessionIds = listOf("local-abc"))
        val chat = TapChat.resolve(tap) { id ->
            tried += id
            if (id == "agent:main:x") throw notFound()
        }
        assertEquals("local-abc", chat)
        assertEquals(listOf("agent:main:x", "local-abc"), tried)
    }

    @Test
    fun `a network failure keeps the tap's own id`() = runBlocking {
        val tap = PushTap(sessionId = "a", profile = null, alternateSessionIds = listOf("b"))
        val chat = TapChat.resolve(tap) { throw IOException("offline") }
        assertEquals("a", chat)
    }

    @Test
    fun `every id not found keeps the tap's own id`() = runBlocking {
        val tap = PushTap(sessionId = "a", profile = null, alternateSessionIds = listOf("b", "c"))
        val chat = TapChat.resolve(tap) { throw notFound() }
        assertEquals("a", chat)
    }

    @Test
    fun `a waiting row keeps all its ids and its workstream`() {
        val response = Json.parseToJsonElement(
            """
            {"waiting": [{
              "id": "w1", "kind": "approval", "title": "Run it?",
              "session_ids": ["agent:main:x", " local-abc ", "agent:main:x", ""],
              "work": "W2"
            }]}
            """.trimIndent(),
        ).jsonObject
        val alerts = DirectHostPushWatcher.parseWaitingAlerts(response, "default")
        assertEquals(1, alerts.size)
        assertEquals("agent:main:x", alerts[0].sessionId)
        assertEquals(listOf("agent:main:x", "local-abc"), alerts[0].sessionIds)
        assertEquals("W2", alerts[0].workRef)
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
