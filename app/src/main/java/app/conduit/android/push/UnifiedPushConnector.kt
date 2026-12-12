package app.conduit.android.push

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import app.conduit.android.data.tr
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * Pure-Kotlin UnifiedPush Android intent protocol constants, validation, and
 * payload decoding (`org.unifiedpush.android.*`), with zero third-party SDK
 * dependencies.
 */
object UnifiedPushProtocol {
    // Connector -> Distributor actions
    const val ACTION_REGISTER = "org.unifiedpush.android.distributor.ACTION_REGISTER"
    const val ACTION_UNREGISTER = "org.unifiedpush.android.distributor.ACTION_UNREGISTER"

    // Distributor -> Connector actions
    const val ACTION_NEW_ENDPOINT = "org.unifiedpush.android.connector.ACTION_NEW_ENDPOINT"
    const val ACTION_REGISTRATION_FAILED = "org.unifiedpush.android.connector.ACTION_REGISTRATION_FAILED"
    const val ACTION_UNREGISTERED = "org.unifiedpush.android.connector.ACTION_UNREGISTERED"
    const val ACTION_MESSAGE = "org.unifiedpush.android.connector.ACTION_MESSAGE"

    // Standard UnifiedPush extras
    const val EXTRA_TOKEN = "token"
    const val EXTRA_APPLICATION = "application"
    const val EXTRA_PI = "pi"
    const val EXTRA_MESSAGE = "message"
    const val EXTRA_BYTES_MESSAGE = "bytesMessage"
    const val EXTRA_ENDPOINT = "endpoint"
    const val EXTRA_ID = "id"

    /** Decoded incoming UnifiedPush distributor broadcast event. */
    sealed interface Event {
        val token: String?

        data class NewEndpoint(override val token: String?, val endpoint: String) : Event
        data class RegistrationFailed(override val token: String?, val reason: String?) : Event
        data class Unregistered(override val token: String?) : Event
        data class Message(
            override val token: String?,
            val payload: JsonObject,
            val collapseId: String?,
        ) : Event
    }

    /**
     * Parses a raw UnifiedPush broadcast into a typed [Event], or null when
     * the action is unknown or the payload/endpoint is invalid.
     */
    fun parseEvent(
        action: String?,
        token: String?,
        endpoint: String?,
        messageBytes: ByteArray?,
        messageText: String?,
        id: String?,
    ): Event? = when (action) {
        ACTION_NEW_ENDPOINT -> {
            val valid = validateEndpoint(endpoint) ?: return null
            Event.NewEndpoint(token = token?.takeIf { it.isNotBlank() }, endpoint = valid)
        }
        ACTION_REGISTRATION_FAILED -> {
            Event.RegistrationFailed(
                token = token?.takeIf { it.isNotBlank() },
                reason = messageText?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        ACTION_UNREGISTERED -> {
            Event.Unregistered(token = token?.takeIf { it.isNotBlank() })
        }
        ACTION_MESSAGE -> {
            val (payload, envelopeCollapseId) = parseMessageEnvelope(messageBytes, messageText) ?: return null
            val collapseId = id?.trim()?.takeIf { it.isNotEmpty() }
                ?: envelopeCollapseId
                ?: (payload["collapse_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            Event.Message(
                token = token?.takeIf { it.isNotBlank() },
                payload = payload,
                collapseId = collapseId,
            )
        }
        else -> null
    }

    /**
     * Parses a UnifiedPush message body (`bytesMessage` in UnifiedPush v2, or
     * string `message` in v1) into `(payload, collapseId)`, preserving any
     * outer `collapse_id` before unwrapping `"payload"` (supporting both a
     * nested JSON object and a legacy JSON-encoded string).
     */
    fun parseMessageEnvelope(bytes: ByteArray?, text: String?): Pair<JsonObject, String?>? {
        val raw = when {
            bytes != null && bytes.isNotEmpty() -> bytes.toString(Charsets.UTF_8)
            !text.isNullOrBlank() -> text
            else -> return null
        }.trim()
        if (raw.isEmpty()) return null
        val outer = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null

        val outerCollapseId = (outer["collapse_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val inner = when (val wrapped = outer["payload"]) {
            is JsonObject -> wrapped
            is JsonPrimitive -> if (wrapped.isString && !wrapped.contentOrNull.isNullOrBlank()) {
                try {
                    Json.parseToJsonElement(wrapped.contentOrNull!!) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
            } else {
                null
            }
            else -> null
        }
        return (inner ?: outer) to outerCollapseId
    }

    /**
     * Parses a UnifiedPush message body into its unwrapped [JsonObject] payload.
     */
    fun parseMessagePayload(bytes: ByteArray?, text: String?): JsonObject? =
        parseMessageEnvelope(bytes, text)?.first

    /**
     * Validates a UnifiedPush endpoint URL: must be HTTPS (or loopback HTTP
     * for local development), matching [RelayClient.allowsCredentialTransport].
     */
    fun validateEndpoint(url: String?): String? {
        val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        return if (RelayClient.allowsCredentialTransport(parsed)) trimmed else null
    }

    /**
     * Verifies a distributor broadcast carries our registration token, failing
     * closed when no connector token is established so unrelated apps cannot
     * spoof events when UnifiedPush is not configured.
     */
    fun tokenMatches(expected: String?, received: String?): Boolean {
        val saved = expected?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return received?.trim() == saved
    }
}

/** Seam for UnifiedPush distributor discovery and registration so [PushService] stays pure-JVM testable. */
interface UnifiedPushController {
    fun availableDistributors(): List<UnifiedPushDistributor>
    fun register(distributorPackage: String): Boolean
    fun unregister()
}

/** Default no-op controller used in pure-JVM tests without an Android [Context]. */
object NoOpUnifiedPushController : UnifiedPushController {
    override fun availableDistributors(): List<UnifiedPushDistributor> = emptyList()
    override fun register(distributorPackage: String): Boolean = false
    override fun unregister() = Unit
}

/**
 * Android intent implementation of the UnifiedPush connector spec (works with
 * ntfy, NextPush, Sunup, and any compliant distributor without an external SDK).
 */
class UnifiedPushConnector(
    private val context: Context,
    private val store: PushStore,
) : UnifiedPushController {

    override fun availableDistributors(): List<UnifiedPushDistributor> {
        val pm = context.packageManager
        val intent = Intent(UnifiedPushProtocol.ACTION_REGISTER)
        val resolved = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryBroadcastReceivers(intent, 0)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not query UnifiedPush distributors: ${t.javaClass.simpleName}")
            return emptyList()
        }
        val seen = LinkedHashMap<String, UnifiedPushDistributor>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName?.takeIf { it.isNotBlank() } ?: continue
            if (pkg in seen) continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: pkg
            seen[pkg] = UnifiedPushDistributor(packageName = pkg, label = label)
        }
        return seen.values.sortedBy { it.label.lowercase() }
    }

    override fun register(distributorPackage: String): Boolean {
        val target = distributorPackage.trim().takeIf { it.isNotEmpty() } ?: return false
        val previous = store.unifiedPushDistributor
        val switchingDistributor = previous != null && previous != target
        if (switchingDistributor) {
            sendUnregister(previous, store.unifiedPushToken)
            store.unifiedPushEndpoint = null
            store.unifiedPushToken = null
        }
        val token = store.unifiedPushToken?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { store.unifiedPushToken = it }
        store.unifiedPushDistributor = target
        return try {
            val dummyIntent = Intent(context.packageName + ".UNIFIEDPUSH_VERIFY")
            val pi = PendingIntent.getBroadcast(
                context,
                0,
                dummyIntent,
                PendingIntent.FLAG_IMMUTABLE,
            )
            val registerIntent = Intent(UnifiedPushProtocol.ACTION_REGISTER).apply {
                setPackage(target)
                putExtra(UnifiedPushProtocol.EXTRA_TOKEN, token)
                putExtra(UnifiedPushProtocol.EXTRA_APPLICATION, context.packageName)
                putExtra(UnifiedPushProtocol.EXTRA_MESSAGE, tr("Conduit notifications"))
                putExtra(UnifiedPushProtocol.EXTRA_PI, pi)
            }
            context.sendBroadcast(registerIntent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "UnifiedPush REGISTER broadcast failed: ${t.javaClass.simpleName}")
            false
        }
    }

    override fun unregister() {
        val distributor = store.unifiedPushDistributor
        val token = store.unifiedPushToken
        if (!distributor.isNullOrBlank()) {
            sendUnregister(distributor, token)
        }
        store.unifiedPushEndpoint = null
    }

    private fun sendUnregister(distributorPackage: String, token: String?) {
        try {
            val intent = Intent(UnifiedPushProtocol.ACTION_UNREGISTER).apply {
                setPackage(distributorPackage)
                token?.let { putExtra(UnifiedPushProtocol.EXTRA_TOKEN, it) }
                putExtra(UnifiedPushProtocol.EXTRA_APPLICATION, context.packageName)
            }
            context.sendBroadcast(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "UnifiedPush UNREGISTER broadcast failed: ${t.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "ConduitUnifiedPush"
    }
}
