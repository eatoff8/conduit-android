package app.conduit.android.push

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedPushProtocolTest {

    @Test
    fun `parseEvent accepts HTTPS and loopback endpoints and rejects insecure cleartext`() {
        val httpsEvent = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_NEW_ENDPOINT,
            token = "tok-1",
            endpoint = "https://ntfy.sh/up123456",
            messageBytes = null,
            messageText = null,
            id = null,
        ) as? UnifiedPushProtocol.Event.NewEndpoint
        assertNotNull(httpsEvent)
        assertEquals("https://ntfy.sh/up123456", httpsEvent!!.endpoint)
        assertEquals("tok-1", httpsEvent.token)

        val loopbackEvent = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_NEW_ENDPOINT,
            token = "tok-1",
            endpoint = "http://127.0.0.1:8080/up",
            messageBytes = null,
            messageText = null,
            id = null,
        )
        assertTrue(loopbackEvent is UnifiedPushProtocol.Event.NewEndpoint)

        val insecure = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_NEW_ENDPOINT,
            token = "tok-1",
            endpoint = "http://ntfy.example.com/up",
            messageBytes = null,
            messageText = null,
            id = null,
        )
        assertNull(insecure)
    }

    @Test
    fun `parseEvent decodes v2 bytesMessage, v1 string message, and wrapped payload JSON`() {
        val directJson = """{"aps":{"alert":{"title":"Reply","body":"Done"}},"conduit":{"type":"response.ready","session_id":"s-1"}}"""
        val v2Event = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_MESSAGE,
            token = "tok-1",
            endpoint = null,
            messageBytes = directJson.toByteArray(Charsets.UTF_8),
            messageText = null,
            id = "msg-42",
        ) as? UnifiedPushProtocol.Event.Message
        assertNotNull(v2Event)
        assertEquals("msg-42", v2Event!!.collapseId)
        assertEquals("response.ready", v2Event.payload["conduit"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        // Wrapped FCM-style payload inside outer JSON string field.
        val wrapped = """{"collapse_id":"c-7","payload":"{\"conduit\":{\"type\":\"approval.needed\"},\"conduit_e2e\":{\"v\":1}}"}"""
        val v1Event = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_MESSAGE,
            token = "tok-1",
            endpoint = null,
            messageBytes = null,
            messageText = wrapped,
            id = null,
        ) as? UnifiedPushProtocol.Event.Message
        assertNotNull(v1Event)
        assertEquals("approval.needed", v1Event!!.payload["conduit"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive(1), v1Event.payload["conduit_e2e"]!!.jsonObject["v"])
    }

    @Test
    fun `tokenMatches fails closed without saved token and rejects spoofed broadcasts`() {
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = null, received = "anything"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = "  ", received = "anything"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = null, received = null))
        assertTrue(UnifiedPushProtocol.tokenMatches(expected = "secret-tok", received = "secret-tok"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = "secret-tok", received = "wrong-tok"))
        assertFalse(UnifiedPushProtocol.tokenMatches(expected = "secret-tok", received = null))
    }

    @Test
    fun `unregistered, failure, and malformed broadcasts parse safely`() {
        val unreg = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_UNREGISTERED,
            token = "tok-1",
            endpoint = null,
            messageBytes = null,
            messageText = null,
            id = null,
        )
        assertTrue(unreg is UnifiedPushProtocol.Event.Unregistered)

        val failed = UnifiedPushProtocol.parseEvent(
            action = UnifiedPushProtocol.ACTION_REGISTRATION_FAILED,
            token = "tok-1",
            endpoint = null,
            messageBytes = null,
            messageText = "NETWORK",
            id = null,
        ) as? UnifiedPushProtocol.Event.RegistrationFailed
        assertEquals("NETWORK", failed?.reason)

        assertNull(
            UnifiedPushProtocol.parseEvent(
                action = UnifiedPushProtocol.ACTION_MESSAGE,
                token = "tok-1",
                endpoint = null,
                messageBytes = "not-json".toByteArray(),
                messageText = null,
                id = null,
            ),
        )
        assertNull(
            UnifiedPushProtocol.parseEvent(
                action = "com.example.UNKNOWN",
                token = "tok-1",
                endpoint = null,
                messageBytes = null,
                messageText = null,
                id = null,
            ),
        )
    }
}
