package app.conduit.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontWeight
import app.conduit.android.ui.render.InlineMarkdownPalette
import app.conduit.android.ui.render.InlineMarkdownParser
import app.conduit.android.ui.render.MarkdownBlock
import app.conduit.android.ui.render.MarkdownDocumentParser
import app.conduit.android.ui.render.TextSegment
import app.conduit.android.ui.render.splitMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Release notes are the raw GitHub release body (Markdown), and the
 * What's-new card now renders them through [MarkdownContent]. There is no
 * Compose-UI test harness for this screen (no ui-test-junit4 dependency), so
 * this covers the two halves that are JVM-testable in the existing style:
 * [releaseNotesForDisplay]'s Markdown-safe truncation, and MarkdownContent's
 * own pipeline (`splitMarkdown` -> [MarkdownDocumentParser] ->
 * [InlineMarkdownParser], as in MarkdownContent's TextSegment branch)
 * turning a v0.2.4-shaped body into headings/bold/lists/links instead of
 * literal markers.
 */
class UpdatesSettingsScreenTest {

    private val palette = InlineMarkdownPalette.create(
        textColor = Color(0xFFF5F5F7),
        accentColor = Color(0xFFE0AA47),
        attentionColor = Color(0xFFF5A63D),
        isDark = true,
        usesAccentSurface = false,
    )

    // Shaped like the v0.2.4 GitHub release body: a Highlights heading and
    // bold-led bullet, then GitHub's auto-generated What's Changed list.
    private val releaseNotes = """
        ## Highlights
        - **Bot-profile calls ring over Direct Connection** (#158): a test call now rings this phone as a full-screen incoming call.

        ---

        ## What's Changed
        * fix(calls): Direct test call rings this phone for bot profiles by @twbluenaxela in https://github.com/twbluenaxela/conduit-android/pull/158


        **Full Changelog**: https://github.com/twbluenaxela/conduit-android/compare/v0.2.3...v0.2.4
    """.trimIndent()

    @Test
    fun releaseNotesPipelineRendersHeadingsBoldListsAndLinksNotLiteralMarkers() {
        val preview = releaseNotesForDisplay(releaseNotes)
        assertEquals(releaseNotes, preview)

        val blocks = splitMarkdown(preview)
            .filterIsInstance<TextSegment>()
            .flatMap { MarkdownDocumentParser.parse(it.text) }

        // Headings parse as headings, not literal "## ..." lines.
        assertEquals(MarkdownBlock.Heading(2, "Highlights"), blocks.first())
        assertTrue(blocks.contains(MarkdownBlock.Heading(2, "What's Changed")))
        assertTrue(
            "no block may keep a literal heading marker: $blocks",
            blocks.none { block ->
                (block is MarkdownBlock.Paragraph && block.text.startsWith("#")) ||
                    (block is MarkdownBlock.ListBlock && block.items.any { it.text.startsWith("#") })
            },
        )

        val listItems = blocks.filterIsInstance<MarkdownBlock.ListBlock>().flatMap { it.items }
        assertTrue(listItems.any { it.text.contains("Bot-profile calls ring") })
        assertTrue(listItems.any { it.text.contains("fix(calls): Direct test call rings") })

        // Bold in the Highlights bullet renders as a bold span, markers gone.
        val highlightItem = listItems.first { it.text.contains("Bot-profile calls ring") }
        val highlight = InlineMarkdownParser.parse(highlightItem.text, palette)
        assertFalse("bold markers must not show literally: ${highlight.text}", highlight.text.contains("**"))
        assertEquals(
            "Bot-profile calls ring over Direct Connection (#158): a test call now rings this phone as a full-screen incoming call.",
            highlight.text,
        )
        val boldStart = highlight.text.indexOf("Bot-profile calls ring over Direct Connection")
        assertTrue(
            "expected a Bold span over the lead phrase: ${highlight.spanStyles}",
            highlight.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold &&
                    it.start <= boldStart &&
                    it.end >= boldStart + "Bot-profile calls ring over Direct Connection".length
            },
        )

        // GitHub's auto changelog: the bare PR URL is a working link annotation.
        val changelogItem = listItems.first { it.text.contains("fix(calls):") }
        val changelog = InlineMarkdownParser.parse(changelogItem.text, palette)
        val changelogUrls = changelog.getLinkAnnotations(0, changelog.length)
            .map { (it.item as LinkAnnotation.Url).url }
        assertTrue(
            "expected the PR URL as a link, got $changelogUrls from '${changelog.text}'",
            changelogUrls.contains("https://github.com/twbluenaxela/conduit-android/pull/158"),
        )

        // The bold "Full Changelog" paragraph renders bold text plus its link.
        val changelogParagraph = blocks.filterIsInstance<MarkdownBlock.Paragraph>()
            .first { it.text.contains("Full Changelog") }
        val fullChangelog = InlineMarkdownParser.parse(changelogParagraph.text, palette)
        assertFalse(fullChangelog.text.contains("**"))
        assertTrue(fullChangelog.text.startsWith("Full Changelog:"))
        assertTrue(
            fullChangelog.spanStyles.any { it.item.fontWeight == FontWeight.Bold },
        )
        val fullChangelogUrls = fullChangelog.getLinkAnnotations(0, fullChangelog.length)
            .map { (it.item as LinkAnnotation.Url).url }
        assertTrue(
            fullChangelogUrls.contains(
                "https://github.com/twbluenaxela/conduit-android/compare/v0.2.3...v0.2.4",
            ),
        )

        // Explicit Markdown links render as their label, not "[label](url)".
        val linked = InlineMarkdownParser.parse(
            "See [#158](https://github.com/twbluenaxela/conduit-android/pull/158)",
            palette,
        )
        assertEquals("See #158", linked.text)
        assertEquals(
            "https://github.com/twbluenaxela/conduit-android/pull/158",
            (linked.getLinkAnnotations(0, linked.length).single().item as LinkAnnotation.Url).url,
        )
    }

    @Test
    fun releaseNotesPreviewTruncatesAtLineBoundaryKeepingHighlightsIntact() {
        val highlights = "## Highlights\n- **Bold lead** (#158): a complete bullet line.\n"
        val fillerLine = "- a filler bullet line with some words"
        val notes = highlights +
            (fillerLine + "\n").repeat(40) +
            "- [cut](https://example.com/" + "x".repeat(200) + ")\n" +
            "- after the cut\n"
        assertTrue("fixture must exceed the preview cap", notes.length > 1200)

        val preview = releaseNotesForDisplay(notes)

        assertTrue("preview must stay within the cap: ${preview.length}", preview.length <= 1200)
        assertTrue("Highlights block must survive intact", preview.startsWith(highlights))
        assertEquals(
            "preview must end on a complete line, not a mid-link/mid-token cut",
            fillerLine,
            preview.substringAfterLast('\n'),
        )
        assertFalse("the line past the boundary must be dropped whole", preview.contains("example.com"))
        assertFalse(preview.contains("after the cut"))
    }

    @Test
    fun releaseNotesPreviewKeepsShortNotesAndFallsBackForSingleLongLine() {
        assertEquals(releaseNotes, releaseNotesForDisplay(releaseNotes))
        assertEquals("", releaseNotesForDisplay(""))

        // No line boundary inside the cap: fall back to the plain cap rather
        // than returning an empty preview.
        val singleLine = "x".repeat(2000)
        assertEquals(1200, releaseNotesForDisplay(singleLine).length)
    }
}
