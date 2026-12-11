package app.conduit.android.push

import org.junit.Assert.assertEquals
import org.junit.Test

class PushTransportTest {

    @Test
    fun `AUTO prefers FCM only when both Firebase and relay URL are present`() {
        assertEquals(
            ActivePushTransport.FCM,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.AUTO,
                fcmAvailable = true,
                hasRelayUrl = true,
                unifiedPushDistributorSelected = true,
            ),
        )
    }

    @Test
    fun `AUTO falls back to UnifiedPush when distributor is chosen and FCM or relay is missing`() {
        assertEquals(
            ActivePushTransport.UNIFIED_PUSH,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.AUTO,
                fcmAvailable = true,
                hasRelayUrl = false,
                unifiedPushDistributorSelected = true,
            ),
        )
        assertEquals(
            ActivePushTransport.UNIFIED_PUSH,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.AUTO,
                fcmAvailable = false,
                hasRelayUrl = true,
                unifiedPushDistributorSelected = true,
            ),
        )
    }

    @Test
    fun `AUTO falls back to DIRECT on day one with zero relay URL and zero Firebase`() {
        assertEquals(
            ActivePushTransport.DIRECT,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.AUTO,
                fcmAvailable = false,
                hasRelayUrl = false,
                unifiedPushDistributorSelected = false,
            ),
        )
        assertEquals(
            ActivePushTransport.DIRECT,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.AUTO,
                fcmAvailable = true,
                hasRelayUrl = false,
                unifiedPushDistributorSelected = false,
            ),
        )
        assertEquals(
            ActivePushTransport.DIRECT,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.AUTO,
                fcmAvailable = false,
                hasRelayUrl = true,
                unifiedPushDistributorSelected = false,
            ),
        )
    }

    @Test
    fun `explicit preferences override automatic fallback`() {
        assertEquals(
            ActivePushTransport.DIRECT,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.DIRECT,
                fcmAvailable = true,
                hasRelayUrl = true,
                unifiedPushDistributorSelected = true,
            ),
        )
        assertEquals(
            ActivePushTransport.UNIFIED_PUSH,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.UNIFIED_PUSH,
                fcmAvailable = true,
                hasRelayUrl = true,
                unifiedPushDistributorSelected = false,
            ),
        )
        assertEquals(
            ActivePushTransport.FCM,
            PushTransportResolver.resolve(
                preference = PushTransportPreference.FCM,
                fcmAvailable = false,
                hasRelayUrl = false,
                unifiedPushDistributorSelected = true,
            ),
        )
    }

    @Test
    fun `preference keys round-trip and default unknown values to AUTO`() {
        for (pref in PushTransportPreference.entries) {
            assertEquals(pref, PushTransportPreference.fromKey(pref.key))
        }
        assertEquals(PushTransportPreference.AUTO, PushTransportPreference.fromKey(null))
        assertEquals(PushTransportPreference.AUTO, PushTransportPreference.fromKey("unknown"))
    }
}
