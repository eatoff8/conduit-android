package app.conduit.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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

    // The What's-new card renders with MarkdownContent(compact = true): the
    // ramp below is the settings-density presentation it gets (settings rows
    // are ConduitTypography's 13-16sp styles), while the default ramp must
    // stay exactly the chat ramp existing callers draw with.

    @Test
    fun compactRampMatchesSettingsDensityAtDefaultScale() {
        val ramp = markdownTypeRamp(compact = true, scale = 1.0f)

        // Body at the 14sp floor with settings leading, tighter spacing.
        assertEquals(14f, ramp.bodySize.value, 0.001f)
        assertEquals(20f, ramp.bodyLineHeight.value, 0.001f)
        assertEquals(12.6f, ramp.inlineCodeSize.value, 0.001f)
        assertEquals(6f, ramp.blockSpacing.value, 0.001f)
        assertEquals(4f, ramp.listItemSpacing.value, 0.001f)

        // Hierarchy preserved, scaled down from chat: H1 > H2 > H3 > body.
        val h1 = ramp.heading(1)
        assertEquals(18f, h1.fontSize.value, 0.001f)
        assertEquals(24f, h1.lineHeight.value, 0.001f)
        assertEquals(FontWeight.Bold, h1.fontWeight)

        val h2 = ramp.heading(2)
        assertEquals(16f, h2.fontSize.value, 0.001f)
        assertEquals(21f, h2.lineHeight.value, 0.001f)
        assertEquals(FontWeight.SemiBold, h2.fontWeight)

        val h3 = ramp.heading(3)
        assertEquals(15f, h3.fontSize.value, 0.001f)
        assertEquals(20f, h3.lineHeight.value, 0.001f)
        assertEquals(FontWeight.SemiBold, h3.fontWeight)

        val h4 = ramp.heading(4)
        assertEquals(14f, h4.fontSize.value, 0.001f)
        assertEquals(20f, h4.lineHeight.value, 0.001f)
        assertEquals(FontWeight.SemiBold, h4.fontWeight)

        assertEquals(6.dp.value, ramp.blockSpacing.value, 0.001f)
        assertEquals(4.dp.value, ramp.listItemSpacing.value, 0.001f)
    }

    @Test
    fun defaultRampIsTheUnchangedChatRamp() {
        val ramp = markdownTypeRamp(compact = false, scale = 1.0f)

        assertEquals(17f, ramp.bodySize.value, 0.001f)
        assertEquals(23f, ramp.bodyLineHeight.value, 0.001f)
        assertEquals(15.3f, ramp.inlineCodeSize.value, 0.001f)
        assertEquals(8f, ramp.blockSpacing.value, 0.001f)
        assertEquals(6f, ramp.listItemSpacing.value, 0.001f)

        assertEquals(22f, ramp.heading(1).fontSize.value, 0.001f)
        assertEquals(28f, ramp.heading(1).lineHeight.value, 0.001f)
        assertEquals(FontWeight.Bold, ramp.heading(1).fontWeight)
        assertEquals(20f, ramp.heading(2).fontSize.value, 0.001f)
        assertEquals(26f, ramp.heading(2).lineHeight.value, 0.001f)
        assertEquals(FontWeight.Bold, ramp.heading(2).fontWeight)
        assertEquals(18f, ramp.heading(3).fontSize.value, 0.001f)
        assertEquals(24f, ramp.heading(3).lineHeight.value, 0.001f)
        assertEquals(FontWeight.SemiBold, ramp.heading(3).fontWeight)
        assertEquals(17f, ramp.heading(6).fontSize.value, 0.001f)
        assertEquals(22f, ramp.heading(6).lineHeight.value, 0.001f)
        assertEquals(FontWeight.SemiBold, ramp.heading(6).fontWeight)
    }

    @Test
    fun compactRampStillHonorsTheUserTextSizeScale() {
        val ramp = markdownTypeRamp(compact = true, scale = 1.3f)

        assertEquals(18.2f, ramp.bodySize.value, 0.001f)
        assertEquals(26f, ramp.bodyLineHeight.value, 0.001f)
        assertEquals(20.8f, ramp.heading(2).fontSize.value, 0.001f)
        // Spacing is density, not text size: it does not scale.
        assertEquals(6f, ramp.blockSpacing.value, 0.001f)
        assertEquals(4f, ramp.listItemSpacing.value, 0.001f)
    }

    @Test
    fun headingColorStepsUpOnlyForCompactOnNormalSurface() {
        val body = Color(0xFF8E8E93)
        val strong = Color(0xFFF5F5F7)

        assertEquals(
            strong,
            markdownHeadingColor(compact = true, usesAccentSurface = false, textColor = body, strongColor = strong),
        )
        assertEquals(
            body,
            markdownHeadingColor(compact = true, usesAccentSurface = true, textColor = body, strongColor = strong),
        )
        assertEquals(
            body,
            markdownHeadingColor(compact = false, usesAccentSurface = false, textColor = body, strongColor = strong),
        )
    }
}
