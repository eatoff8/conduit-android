package app.conduit.android.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Verifies cursor/selection reconciliation in [ComposerTextFieldSync] so dictation and other
 * external text insertions land the cursor at the end while manual mid-sentence edits, IME
 * composition, and rapid typing survive asynchronous `StateFlow` recomposition lag.
 */
class ComposerCursorSyncTest {

    private fun composeFrame(
        sync: ComposerTextFieldSync,
        current: TextFieldValue,
        externalText: String,
    ): TextFieldValue {
        val preview = sync.preview(current, externalText)
        val committed = sync.commitExternal(current, externalText)
        assertEquals(preview, committed)
        return committed
    }

    @Test
    fun `dictation inserting into empty composer moves cursor to end`() {
        val sync = ComposerTextFieldSync("")
        val empty = TextFieldValue(text = "", selection = TextRange(0))

        val synced = composeFrame(sync, empty, "hello from dictation")

        assertEquals("hello from dictation", synced.text)
        assertEquals(TextRange("hello from dictation".length), synced.selection)
        assertNull(synced.composition)
    }

    @Test
    fun `dictation streaming progressive words keeps cursor at end`() {
        val sync = ComposerTextFieldSync("")
        val first = composeFrame(sync, TextFieldValue("", TextRange(0)), "hello")
        val second = composeFrame(sync, first, "hello world")
        val third = composeFrame(sync, second, "hello world today")

        assertEquals(TextRange("hello world today".length), third.selection)
        assertNull(third.composition)
    }

    @Test
    fun `dictation appending to existing draft moves cursor to end even if cursor was at start`() {
        val sync = ComposerTextFieldSync("Check logs")
        val cursorAtStart = TextFieldValue(text = "Check logs", selection = TextRange(0))

        val synced = composeFrame(sync, cursorAtStart, "Check logs please")

        assertEquals("Check logs please", synced.text)
        assertEquals(TextRange("Check logs please".length), synced.selection)
    }

    @Test
    fun `lagging external text during mid-sentence typing preserves cursor and IME composition`() {
        val sync = ComposerTextFieldSync("hello world")
        val typed = TextFieldValue(
            text = "hello brave world",
            selection = TextRange(11),
            composition = TextRange(6, 11),
        )
        sync.recordLocalEdit(typed.text)

        // Frame 1: Composer recomposes synchronously before collectAsStateWithLifecycle delivers
        // the new string; externalText is still the stale "hello world".
        val duringLag = composeFrame(sync, typed, "hello world")
        assertSame(typed, duringLag)
        assertEquals(TextRange(11), duringLag.selection)
        assertEquals(TextRange(6, 11), duringLag.composition)

        // Frame 2: StateFlow catches up with "hello brave world"; cursor & composition stay intact.
        val caughtUp = composeFrame(sync, duringLag, "hello brave world")
        assertSame(typed, caughtUp)
        assertEquals(TextRange(11), caughtUp.selection)
        assertEquals(TextRange(6, 11), caughtUp.composition)
    }

    @Test
    fun `rapid multi-key mid-sentence typing survives delayed and conflated StateFlow updates`() {
        val sync = ComposerTextFieldSync("hi !")

        val key1 = TextFieldValue("hia !", selection = TextRange(3), composition = TextRange(2, 3))
        sync.recordLocalEdit(key1.text)
        val key2 = TextFieldValue("hiab !", selection = TextRange(4), composition = TextRange(2, 4))
        sync.recordLocalEdit(key2.text)
        val key3 = TextFieldValue("hiabc !", selection = TextRange(5), composition = TextRange(2, 5))
        sync.recordLocalEdit(key3.text)

        // Stale frame before any StateFlow emission arrives
        val stale = composeFrame(sync, key3, "hi !")
        assertSame(key3, stale)

        // Delayed echo of key1 arrives while user is already at key3
        val afterKey1Echo = composeFrame(sync, stale, "hia !")
        assertSame(key3, afterKey1Echo)

        // StateFlow conflates key2 and jumps straight to key3
        val afterKey3Echo = composeFrame(sync, afterKey1Echo, "hiabc !")
        assertSame(key3, afterKey3Echo)
        assertEquals(TextRange(5), afterKey3Echo.selection)
        assertEquals(TextRange(2, 5), afterKey3Echo.composition)
    }

    @Test
    fun `genuine external update while local edit is in flight moves cursor to end`() {
        val sync = ComposerTextFieldSync("fo")
        val typed = TextFieldValue("foo", selection = TextRange(3))
        sync.recordLocalEdit("foo")

        // Send clears the composer before "foo" echoes back
        val cleared = composeFrame(sync, typed, "")
        assertEquals("", cleared.text)
        assertEquals(TextRange(0), cleared.selection)
        assertNull(cleared.composition)

        // Subsequent dictation moves cursor to end even if it matches an earlier local draft
        val dictated = composeFrame(sync, cleared, "foo")
        assertEquals("foo", dictated.text)
        assertEquals(TextRange(3), dictated.selection)
    }

    @Test
    fun `manual text selection range is preserved when text is unchanged`() {
        val sync = ComposerTextFieldSync("select this word")
        val selected = TextFieldValue(
            text = "select this word",
            selection = TextRange(7, 11),
        )

        val synced = composeFrame(sync, selected, "select this word")

        assertSame(selected, synced)
        assertEquals(TextRange(7, 11), synced.selection)
    }

    @Test
    fun `slash and mention replacements move cursor to end and clear composition`() {
        val slashSync = ComposerTextFieldSync("/mod")
        val typingSlash = TextFieldValue(
            text = "/mod",
            selection = TextRange(4),
            composition = TextRange(1, 4),
        )
        val slashPicked = composeFrame(slashSync, typingSlash, "/model ")
        assertEquals("/model ", slashPicked.text)
        assertEquals(TextRange(7), slashPicked.selection)
        assertNull(slashPicked.composition)

        val mentionSync = ComposerTextFieldSync("Ask @cu")
        val typingMention = TextFieldValue(
            text = "Ask @cu",
            selection = TextRange(7),
            composition = TextRange(5, 7),
        )
        val mentionPicked = composeFrame(mentionSync, typingMention, "Ask @curie ")
        assertEquals("Ask @curie ", mentionPicked.text)
        assertEquals(TextRange(11), mentionPicked.selection)
        assertNull(mentionPicked.composition)
    }

    @Test
    fun `preview is pure and repeatable before SideEffect commits`() {
        val sync = ComposerTextFieldSync("")
        val empty = TextFieldValue("", TextRange(0))

        val preview1 = sync.preview(empty, "dictated")
        val preview2 = sync.preview(empty, "dictated")
        val committed = sync.commitExternal(empty, "dictated")

        assertEquals(TextFieldValue("dictated", TextRange(8)), preview1)
        assertEquals(preview1, preview2)
        assertEquals(preview1, committed)
    }

    @Test
    fun `clearing composer on send resets cursor to zero`() {
        val sync = ComposerTextFieldSync("Send me")
        val filled = TextFieldValue(text = "Send me", selection = TextRange(7))

        val cleared = composeFrame(sync, filled, "")

        assertEquals("", cleared.text)
        assertEquals(TextRange(0), cleared.selection)
        assertNull(cleared.composition)
    }
}
