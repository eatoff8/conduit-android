package app.conduit.android.push

import app.conduit.android.data.tr

/**
 * How the user wants Conduit to deliver notifications.
 *
 * Persisted by [key] in [PushStore.transportPreference]. Under [AUTO],
 * [PushTransportResolver] chooses the best ready path without requiring
 * Firebase or a push relay URL on day one.
 */
enum class PushTransportPreference(val key: String, private val titleEn: String, private val summaryEn: String) {
    AUTO(
        key = "auto",
        titleEn = "Automatic",
        summaryEn = "Uses Firebase when configured with a push relay, otherwise UnifiedPush, or Direct Connection to your Hermes host.",
    ),
    DIRECT(
        key = "direct",
        titleEn = "Direct Connection",
        summaryEn = "Connects straight to your Hermes host for replies, Bot Chat, approvals, questions, calls, Pulse, and rooms with no relay or Google services needed.",
    ),
    UNIFIED_PUSH(
        key = "unified_push",
        titleEn = "UnifiedPush",
        summaryEn = "Delivers pushes through an installed UnifiedPush distributor such as ntfy, NextPush, or Sunup.",
    ),
    FCM(
        key = "fcm",
        titleEn = "Firebase (FCM)",
        summaryEn = "Instant low-power push delivery through Firebase Cloud Messaging and a push relay.",
    ),
    ;

    val title: String get() = tr(titleEn)
    val summary: String get() = tr(summaryEn)

    companion object {
        fun fromKey(key: String?): PushTransportPreference =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/** The concrete push delivery path currently active on this device. */
enum class ActivePushTransport(private val titleEn: String) {
    FCM("Firebase (FCM)"),
    UNIFIED_PUSH("UnifiedPush"),
    DIRECT("Direct Connection"),
    ;

    val title: String get() = tr(titleEn)
}

/** An installed UnifiedPush distributor app discovered on this device (e.g., ntfy, NextPush, Sunup). */
data class UnifiedPushDistributor(
    val packageName: String,
    val label: String,
)

/**
 * Resolves the active push transport from user preference and device readiness.
 *
 * Under [PushTransportPreference.AUTO]:
 * 1. [ActivePushTransport.FCM] only when both Firebase is available AND a relay URL is configured;
 * 2. else [ActivePushTransport.UNIFIED_PUSH] when a UnifiedPush distributor has been chosen;
 * 3. else [ActivePushTransport.DIRECT], so notifications work on day one with zero relay URL
 *    and zero Firebase configuration.
 */
object PushTransportResolver {
    fun resolve(
        preference: PushTransportPreference,
        fcmAvailable: Boolean,
        hasRelayUrl: Boolean,
        unifiedPushDistributorSelected: Boolean,
    ): ActivePushTransport = when (preference) {
        PushTransportPreference.FCM -> ActivePushTransport.FCM
        PushTransportPreference.UNIFIED_PUSH -> ActivePushTransport.UNIFIED_PUSH
        PushTransportPreference.DIRECT -> ActivePushTransport.DIRECT
        PushTransportPreference.AUTO -> when {
            fcmAvailable && hasRelayUrl -> ActivePushTransport.FCM
            unifiedPushDistributorSelected -> ActivePushTransport.UNIFIED_PUSH
            else -> ActivePushTransport.DIRECT
        }
    }
}
