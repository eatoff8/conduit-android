package app.conduit.android.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceMarkersTest {

    @Test
    fun recognizesAllCanonicalMarkersRegardlessOfCaseAndSpacing() {
        val valid = listOf(
            "[SILENT]",
            "[silent]",
            "  [SILENT]  ",
            "SILENT",
            "silent",
            "NO_REPLY",
            "no_reply",
            "NO REPLY",
            "no   reply",
            "[静默]",
            "静默",
            "[沉默]",
            "沉默",
        )
        for (marker in valid) {
            assertTrue("Expected marker: $marker", SilenceMarkers.isMarker(marker))
            assertEquals("Expected empty shown text for: $marker", "", SilenceMarkers.shown(marker))
        }
    }

    @Test
    fun toleratesEdgePunctuationButRejectsMalformedBrackets() {
        assertTrue(SilenceMarkers.isMarker("*[SILENT]*"))
        assertTrue(SilenceMarkers.isMarker(".NO_REPLY!"))
        assertTrue(SilenceMarkers.isMarker("\"silent\""))
        assertTrue(SilenceMarkers.isMarker("—[静默]—"))

        // Square brackets are kept so malformed brackets do not turn into a bare marker.
        assertFalse(SilenceMarkers.isMarker("[SILENT"))
        assertFalse(SilenceMarkers.isMarker("SILENT]"))
        assertFalse(SilenceMarkers.isMarker("[NO_REPLY]"))
    }

    @Test
    fun rejectsBlankProseAndOverlongStrings() {
        assertFalse(SilenceMarkers.isMarker(""))
        assertFalse(SilenceMarkers.isMarker("   \n\t  "))
        assertFalse(SilenceMarkers.isMarker("I will stay SILENT about this."))
        assertFalse(SilenceMarkers.isMarker("Reply with [SILENT] when done."))
        assertFalse(SilenceMarkers.isMarker("!".repeat(60) + "SILENT"))
    }

    @Test
    fun stripsTrailingMarkerOnItsOwnLineAfterRealReply() {
        assertEquals(
            "All set, nothing else needed.",
            SilenceMarkers.strippingTrailingMarker("All set, nothing else needed.\n[SILENT]"),
        )
        assertEquals(
            "Line one\nLine two",
            SilenceMarkers.strippingTrailingMarker("Line one\nLine two\n\nNO_REPLY  \n"),
        )
        assertEquals(
            "Done.",
            SilenceMarkers.shown("Done.\n*[SILENT]*\n"),
        )
    }

    @Test
    fun preservesReplyWhenNoTrailingMarkerOrWhenBareMarker() {
        val singleLine = "Hello [SILENT] world"
        assertEquals(singleLine, SilenceMarkers.strippingTrailingMarker(singleLine))
        assertEquals(singleLine, SilenceMarkers.shown(singleLine))

        val middleMarker = "[SILENT]\nActually, here is an update."
        assertEquals(middleMarker, SilenceMarkers.strippingTrailingMarker(middleMarker))
        assertEquals(middleMarker, SilenceMarkers.shown(middleMarker))

        // strippingTrailingMarker leaves a bare marker intact; shown() hides it.
        assertEquals("[SILENT]", SilenceMarkers.strippingTrailingMarker("[SILENT]"))
        assertEquals("", SilenceMarkers.shown("[SILENT]"))
    }
}
