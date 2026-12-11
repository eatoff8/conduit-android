package app.conduit.android.push

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DirectHostPushWatcherTest {

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun `pollOnce parses waiting approvals, open questions, replies, and push-level pulse cards with deduplication`() = runBlocking {
        val waitingPayload = json(
            """
            {
              "waiting": [
                {
                  "id": "apr-1",
                  "kind": "approval",
                  "title": "Deploy script",
                  "summary": "Run ./deploy.sh prod",
                  "session_ids": ["sess-1"]
                },
                {
                  "id": "call-1",
                  "kind": "call",
                  "title": "Status check",
                  "call": {"kind": "done", "title": "Nightly build"},
                  "session_ids": ["sess-2"]
                },
                {
                  "id": "ignored-1",
                  "kind": "unknown_kind",
                  "title": "Skip me"
                }
              ],
              "questions": [
                {
                  "id": "q-open",
                  "status": "open",
                  "chat_title": "Release prep",
                  "text": "Which region first?",
                  "session_ids": ["sess-3"]
                },
                {
                  "id": "q-closed",
                  "status": "answered",
                  "chat_title": "Old chat",
                  "text": "Already handled"
                }
              ],
              "replies": [
                {
                  "id": "rep-1",
                  "session_id": "sess-4",
                  "session_title": "Architecture",
                  "body": "Here is the summary."
                }
              ]
            }
            """.trimIndent(),
        )
        val pulsePayload = json(
            """
            {
              "cards": [
                {
                  "id": 101,
                  "kind": "noticed",
                  "level": "push",
                  "title": "Build turned green",
                  "news": "CI passed on main.",
                  "chat_id": "pulse-chat-1"
                },
                {
                  "id": 102,
                  "kind": "noticed",
                  "level": "quiet",
                  "title": "Low priority",
                  "news": "Should not notify."
                },
                {
                  "id": 103,
                  "kind": "brief",
                  "level": "push",
                  "seen_at": "2026-12-10T08:00:00Z",
                  "title": "Already seen"
                },
                {
                  "id": 104,
                  "kind": "followup",
                  "level": "push",
                  "private": true,
                  "title": "Private reminder",
                  "why": "Secret personal info"
                }
              ]
            }
            """.trimIndent(),
        )

        val requests = mutableListOf<Pair<String, String>>()
        val dashboard = DashboardRequest { _, path, profile, _, _ ->
            requests += path to profile
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> waitingPayload
                DirectHostPushWatcher.PULSE_FEED_PATH -> pulsePayload
                else -> JsonObject(emptyMap())
            }
        }
        val announced = mutableListOf<DirectAlert>()
        val memory = DirectPollMemory(InMemoryPushStore())
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "work" },
            isSignedIn = { true },
            memory = memory,
            onAlert = { announced += it },
        )

        val firstCount = watcher.pollOnce()
        assertEquals(6, firstCount)
        assertEquals(6, announced.size)

        // Pulse feed is strictly root-scoped ("default"), while waiting uses active profile ("work").
        assertEquals(
            listOf(
                DirectHostPushWatcher.WAITING_PATH to "work",
                DirectHostPushWatcher.PULSE_FEED_PATH to "default",
            ),
            requests,
        )

        assertEquals("approval.needed", announced[0].type)
        assertEquals("sess-1", announced[0].sessionId)
        assertEquals("call.requested", announced[1].type)
        assertEquals("input.needed", announced[2].type)
        assertEquals("Which region first?", announced[2].body)
        assertEquals("response.ready", announced[3].type)
        assertEquals("pulse.noticed", announced[4].type)
        assertEquals("Build turned green", announced[4].title)
        assertEquals("pulse.followup", announced[5].type)
        assertTrue(announced[5].isPrivatePulse)

        // Second sweep produces zero duplicate notifications.
        val secondCount = watcher.pollOnce()
        assertEquals(0, secondCount)
        assertEquals(6, announced.size)
    }

    @Test
    fun `404 endpoint backs off quietly while remaining endpoint keeps polling`() = runBlocking {
        var nowMs = 1_000L
        var waitingCalls = 0
        var pulseCalls = 0
        val dashboard = DashboardRequest { _, path, _, _, _ ->
            when (path) {
                DirectHostPushWatcher.WAITING_PATH -> {
                    waitingCalls += 1
                    throw DashboardHttpException(404, "Not found")
                }
                DirectHostPushWatcher.PULSE_FEED_PATH -> {
                    pulseCalls += 1
                    json("""{"cards":[]}""")
                }
                else -> JsonObject(emptyMap())
            }
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            unsupportedBackoffMs = 60_000L,
            clock = { nowMs },
        )

        assertEquals(0, watcher.pollOnce())
        assertEquals(1, waitingCalls)
        assertEquals(1, pulseCalls)

        // Within backoff window: waiting endpoint is skipped without spamming.
        nowMs += 10_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(1, waitingCalls)
        assertEquals(2, pulseCalls)

        // After backoff expires: waiting endpoint is retried once.
        nowMs += 60_000L
        assertEquals(0, watcher.pollOnce())
        assertEquals(2, waitingCalls)
        assertEquals(3, pulseCalls)
    }

    @Test
    fun `transient network failures apply exponential backoff and reset on recovery`() = runBlocking {
        var shouldFail = true
        val dashboard = DashboardRequest { _, _, _, _, _ ->
            if (shouldFail) throw IOException("offline")
            JsonObject(emptyMap())
        }
        val watcher = DirectHostPushWatcher(
            dashboard = dashboard,
            activeProfile = { "default" },
            isSignedIn = { true },
            memory = DirectPollMemory(),
            onAlert = {},
            pollIntervalMs = 10_000L,
            maxBackoffMs = 80_000L,
        )

        assertEquals(10_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(20_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(40_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(80_000L, watcher.nextDelayMs())
        watcher.pollOnce()
        assertEquals(80_000L, watcher.nextDelayMs())

        shouldFail = false
        watcher.pollOnce()
        assertEquals(10_000L, watcher.nextDelayMs())
    }

    @Test
    fun `formatDirectAlert honors Generic, ChatNames, and Previews lock-screen privacy`() {
        val alert = DirectAlert(
            id = "wait:work:1",
            type = "approval.needed",
            profile = "work",
            sessionId = "s-1",
            sessionTitle = "Deploy DB",
            title = "Deploy DB",
            body = "rm -rf /tmp/old",
        )

        val generic = PushNotifier.formatDirectAlert(alert, NotificationDetail.Generic)
        assertEquals("Approval needed", generic.title)
        assertNull(generic.subtitle)
        assertFalse(generic.body.orEmpty().contains("rm -rf"))
        assertFalse(generic.title.orEmpty().contains("Deploy DB"))

        val chatNames = PushNotifier.formatDirectAlert(alert, NotificationDetail.ChatNames)
        assertTrue(chatNames.title.orEmpty().contains("Deploy DB"))
        assertEquals("Work", chatNames.subtitle)
        assertFalse(chatNames.body.orEmpty().contains("rm -rf"))

        val previews = PushNotifier.formatDirectAlert(alert, NotificationDetail.Previews)
        assertTrue(previews.title.orEmpty().contains("Deploy DB"))
        assertEquals("rm -rf /tmp/old", previews.body)

        // Private Pulse card never leaks title or body even in Previews mode (including generic pulse.card).
        val privatePulse = DirectAlert(
            id = "pulse:5",
            type = "pulse.card",
            profile = "default",
            sessionId = null,
            title = "Secret birthday gift",
            body = "Sensitive lab result",
            isPrivatePulse = true,
        )
        val formattedPulse = PushNotifier.formatDirectAlert(privatePulse, NotificationDetail.Previews)
        assertEquals("Pulse", formattedPulse.title)
        assertFalse(formattedPulse.title.orEmpty().contains("Secret"))
        assertEquals("Pulse has something for you.", formattedPulse.body)
        assertFalse(formattedPulse.body.orEmpty().contains("Sensitive"))
    }
}
