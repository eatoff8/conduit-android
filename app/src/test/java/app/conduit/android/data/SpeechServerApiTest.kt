package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class SpeechServerApiTest {

    private class FakeRequest(
        private val handler: (method: String, path: String, profile: String, body: JsonObject?) -> JsonObject,
    ) : DashboardRequest {
        var lastMethod = ""
        var lastPath = ""
        var lastProfile = ""
        var lastBody: JsonObject? = null

        override suspend fun request(
            method: String,
            path: String,
            profile: String,
            query: List<Pair<String, String>>,
            body: JsonObject?,
        ): JsonObject {
            lastMethod = method
            lastPath = path
            lastProfile = profile
            lastBody = body
            return handler(method, path, profile, body)
        }
    }

    @Test
    fun parsesFullAndPartialSpeechServerStatus() {
        val full = SpeechServerStatus.parse(
            buildJsonObject {
                put("configured", true)
                put("available", true)
                put("url", "wss://speech.example/v1/realtime")
                put("has_key", true)
                put("drive_turns", true)
                put("own_model", false)
                put("reason", "warming up")
            },
        )
        assertTrue(full.configured)
        assertTrue(full.available)
        assertEquals("wss://speech.example/v1/realtime", full.url)
        assertTrue(full.hasKey)
        assertEquals(true, full.driveTurns)
        assertEquals(false, full.ownModel)
        assertEquals("warming up", full.reason)
        assertFalse(full.pluginMissing)

        val fallback = SpeechServerStatus.parse(
            buildJsonObject {
                put("url", "")
                put("detail", "No server configured")
            },
        )
        assertFalse(fallback.configured)
        assertFalse(fallback.available)
        assertNull(fallback.url)
        assertFalse(fallback.hasKey)
        assertNull(fallback.driveTurns)
        assertNull(fallback.ownModel)
        assertEquals("No server configured", fallback.reason)
    }

    @Test
    fun parsesTestResultAndFormatsUserMessages() {
        val okWithLatency = SpeechServerTestResult.parse(
            buildJsonObject {
                put("connected", true)
                put("latency_ms", 142.8)
                putJsonObject("abilities") { put("answers_alone", true) }
            },
        )
        assertTrue(okWithLatency.connected)
        assertEquals(142, okWithLatency.latencyMilliseconds)
        assertEquals(true, okWithLatency.answersAlone)
        assertEquals("Connected. Your speech server answered in 142 ms.", okWithLatency.message)

        val okNoLatency = SpeechServerTestResult(connected = true, latencyMilliseconds = null, reason = null, answersAlone = null)
        assertEquals("Connected to your speech server.", okNoLatency.message)

        val failedWithReason = SpeechServerTestResult.parse(
            buildJsonObject {
                put("connected", false)
                put("detail", "Connection refused")
            },
        )
        assertEquals("Connection refused", failedWithReason.message)

        val failedGeneric = SpeechServerTestResult(connected = false, latencyMilliseconds = null, reason = null, answersAlone = null)
        assertEquals("Could not reach your speech server.", failedGeneric.message)
    }

    @Test
    fun statusMapsPluginMissingAndPluginOffAndRethrowsOtherHttpErrors() = runBlocking {
        val okReq = FakeRequest { _, _, _, _ ->
            buildJsonObject {
                put("configured", true)
                put("available", true)
            }
        }
        val api = SpeechServerApi(okReq, { "work" }) { _, _ -> true }
        val status = api.status()
        assertTrue(status.available)
        assertEquals("GET", okReq.lastMethod)
        assertEquals(SpeechServerApi.STATUS_PATH, okReq.lastPath)
        assertEquals("work", okReq.lastProfile)

        val missingApi = SpeechServerApi(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(404, "Not Found") },
            { "default" },
        ) { _, _ -> true }
        assertTrue(missingApi.status().pluginMissing)

        val offDetail = "The conduit_push plugin is disabled for this profile."
        val offApi = SpeechServerApi(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(404, offDetail) },
            { "default" },
        ) { _, _ -> true }
        val off = offApi.status()
        assertTrue(off.pluginMissing)
        assertEquals(offDetail, off.reason)

        val serverErrorApi = SpeechServerApi(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(500, "Internal error") },
            { "default" },
        ) { _, _ -> true }
        try {
            serverErrorApi.status()
            fail("Expected DashboardHttpException")
        } catch (e: DashboardHttpException) {
            assertEquals(500, e.status)
        }
    }

    @Test
    fun testCatchesExpectedFailuresAndRethrowsCancellation() = runBlocking {
        val missingApi = SpeechServerApi(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(404, "Not Found") },
            { "default" },
        ) { _, _ -> true }
        val missingResult = missingApi.test()
        assertFalse(missingResult.connected)
        assertEquals(SpeechServerStatus.pluginMissingReason, missingResult.reason)

        val ioApi = SpeechServerApi(
            FakeRequest { _, _, _, _ -> throw IOException("socket closed") },
            { "default" },
        ) { _, _ -> true }
        val ioResult = ioApi.test()
        assertFalse(ioResult.connected)
        assertEquals("socket closed", ioResult.reason)

        val cancelApi = SpeechServerApi(
            FakeRequest { _, _, _, _ -> throw CancellationException("cancelled") },
            { "default" },
        ) { _, _ -> true }
        try {
            cancelApi.test()
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun saveHelpersWriteExpectedProfileSettingKeysAndValues() = runBlocking {
        val saved = ArrayList<Pair<String, ProfileSettingValue>>()
        val api = SpeechServerApi(
            FakeRequest { _, _, _, _ -> JsonObject(emptyMap()) },
            { "default" },
        ) { key, value ->
            saved += key to value
            true
        }

        assertTrue(api.saveUrl("  wss://speech.local  "))
        assertTrue(api.saveKey(""))
        assertTrue(api.saveDrivesTurns(true))

        assertEquals(
            listOf(
                SpeechServerApi.URL_KEY to ProfileSettingValue.Text("wss://speech.local"),
                SpeechServerApi.API_KEY_KEY to ProfileSettingValue.Text(""),
                SpeechServerApi.DRIVE_TURNS_KEY to ProfileSettingValue.Bool(true),
            ),
            saved,
        )
    }
}
