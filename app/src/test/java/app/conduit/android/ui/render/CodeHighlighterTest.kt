package app.conduit.android.ui.render

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeHighlighterTest {

    private fun AnnotatedString.spanColorFor(token: String): Color? {
        val start = text.indexOf(token)
        assertTrue("Token '$token' not found in '$text'", start >= 0)
        val end = start + token.length
        return spanStyles.firstOrNull { it.start == start && it.end == end }?.item?.color
    }

    private fun AnnotatedString.spanFor(token: String) =
        spanStyles.firstOrNull {
            val start = text.indexOf(token)
            start >= 0 && it.start == start && it.end == start + token.length
        }?.item

    @Test
    fun emptyInputReturnsEmptyAnnotatedStringWithNoSpans() {
        val result = CodeHighlighter.highlight("", "kotlin", isDark = true)
        assertEquals("", result.text)
        assertTrue(result.spanStyles.isEmpty())
    }

    @Test
    fun kotlinSnippetHighlightsKeywordsTypesStringsCommentsNumbersAnnotations() {
        val code = """
            @Composable
            fun greet(name: String): Int {
                // greeting count
                /* multi
                   line */
                val msg = "Hello, \"Conduit\""
                val raw = ${"\"\"\""}triple${"\"\"\""}
                return 42 + 0xFF
            }
        """.trimIndent()
        val palette = CodePalette.Dark
        val result = CodeHighlighter.highlight(code, "kotlin", isDark = true)

        assertEquals(code, result.text)
        assertEquals(palette.annotation, result.spanColorFor("@Composable"))
        assertEquals(palette.keyword, result.spanColorFor("fun"))
        assertEquals(FontWeight.Medium, result.spanFor("fun")?.fontWeight)
        assertEquals(palette.keyword, result.spanColorFor("val"))
        assertEquals(palette.keyword, result.spanColorFor("return"))
        assertEquals(palette.type, result.spanColorFor("String"))
        assertEquals(palette.type, result.spanColorFor("Int"))
        assertEquals(palette.comment, result.spanColorFor("// greeting count"))
        assertEquals(FontStyle.Italic, result.spanFor("// greeting count")?.fontStyle)
        assertEquals(palette.comment, result.spanColorFor("/* multi\n       line */"))
        assertEquals(palette.string, result.spanColorFor("\"Hello, \\\"Conduit\\\"\""))
        assertEquals(palette.string, result.spanColorFor("\"\"\"triple\"\"\""))
        assertEquals(palette.number, result.spanColorFor("42"))
        assertEquals(palette.number, result.spanColorFor("0xFF"))
    }

    @Test
    fun pythonSnippetHighlightsHashCommentsDocstringsAndKeywords() {
        val code = """
            # Compute sum
            def add(x, y):
                '''Adds two values'''
                if x is None:
                    return 0.5
                return x + y
        """.trimIndent()
        val palette = CodePalette.Dark
        val result = CodeHighlighter.highlight(code, "python", isDark = true)

        assertEquals(code, result.text)
        assertEquals(palette.comment, result.spanColorFor("# Compute sum"))
        assertEquals(palette.keyword, result.spanColorFor("def"))
        assertEquals(palette.string, result.spanColorFor("'''Adds two values'''"))
        assertEquals(palette.keyword, result.spanColorFor("if"))
        assertEquals(palette.keyword, result.spanColorFor("is"))
        assertEquals(palette.keyword, result.spanColorFor("None"))
        assertEquals(palette.keyword, result.spanColorFor("return"))
        assertEquals(palette.number, result.spanColorFor("0.5"))
    }

    @Test
    fun jsonSnippetHighlightsStringsNumbersBooleansAndPreservesUrls() {
        val code = """{"url": "https://example.com", "count": 12, "ratio": 1.5e-2, "ok": true, "err": null}"""
        val palette = CodePalette.Light
        val result = CodeHighlighter.highlight(code, "json", isDark = false)

        assertEquals(code, result.text)
        assertEquals(palette.string, result.spanColorFor("\"url\""))
        assertEquals(palette.string, result.spanColorFor("\"https://example.com\""))
        assertEquals(palette.number, result.spanColorFor("12"))
        assertEquals(palette.number, result.spanColorFor("1.5e-2"))
        assertEquals(palette.keyword, result.spanColorFor("true"))
        assertEquals(palette.keyword, result.spanColorFor("null"))
    }

    @Test
    fun shellSnippetHighlightsShebangCommentsKeywordsAndStrings() {
        val code = """
            #!/usr/bin/env bash
            # Deploy release
            if [ -n "prod" ]; then
                echo 'done'
            fi
        """.trimIndent()
        val palette = CodePalette.Dark
        val result = CodeHighlighter.highlight(code, "sh", isDark = true)

        assertEquals(code, result.text)
        assertEquals(palette.comment, result.spanColorFor("#!/usr/bin/env bash"))
        assertEquals(palette.comment, result.spanColorFor("# Deploy release"))
        assertEquals(palette.keyword, result.spanColorFor("if"))
        assertEquals(palette.string, result.spanColorFor("\"prod\""))
        assertEquals(palette.keyword, result.spanColorFor("then"))
        assertEquals(palette.keyword, result.spanColorFor("echo"))
        assertEquals(palette.string, result.spanColorFor("'done'"))
        assertEquals(palette.keyword, result.spanColorFor("fi"))
    }

    @Test
    fun jsBacktickAndSqlDashCommentsHighlightCorrectly() {
        val js = "const msg = `hello \${name}`"
        val jsRes = CodeHighlighter.highlight(js, "ts", isDark = true)
        assertEquals(CodePalette.Dark.keyword, jsRes.spanColorFor("const"))
        assertEquals(CodePalette.Dark.string, jsRes.spanColorFor("`hello \${name}`"))

        val sql = "-- active users\nselect id from users where active = true"
        val sqlRes = CodeHighlighter.highlight(sql, "sql", isDark = false)
        assertEquals(CodePalette.Light.comment, sqlRes.spanColorFor("-- active users"))
        assertEquals(CodePalette.Light.keyword, sqlRes.spanColorFor("select"))
        assertEquals(CodePalette.Light.keyword, sqlRes.spanColorFor("from"))
        assertEquals(CodePalette.Light.keyword, sqlRes.spanColorFor("where"))
    }

    @Test
    fun unclosedQuotesAndBlockCommentsTerminateSafely() {
        val cases = listOf(
            "val s = \"unclosed string",
            "val c = 'unclosed single",
            "val t = `unclosed template",
            "val raw = \"\"\"unclosed triple",
            "val esc = \"trailing backslash\\",
            "val x = 1 /* unclosed block comment\nstill comment",
        )
        for (snippet in cases) {
            val result = CodeHighlighter.highlight(snippet, "kotlin", isDark = true)
            assertEquals(snippet, result.text)
            assertTrue("Expected at least one span for: $snippet", result.spanStyles.isNotEmpty())
            assertEquals(
                "Final span should reach end of input for: $snippet",
                snippet.length,
                result.spanStyles.last().end,
            )
        }
    }

    @Test
    fun darkAndLightPalettesUseDistinctColors() {
        val code = "fun answer(): Int = 42 // ok"
        val dark = CodeHighlighter.highlight(code, "kotlin", isDark = true)
        val light = CodeHighlighter.highlight(code, "kotlin", isDark = false)

        assertTrue(dark.spanColorFor("fun") != light.spanColorFor("fun"))
        assertTrue(dark.spanColorFor("Int") != light.spanColorFor("Int"))
        assertTrue(dark.spanColorFor("42") != light.spanColorFor("42"))
    }

    @Test
    fun longQuotedStringScansLinearlyWithoutOverflow() {
        val huge = "\"" + "a\\\"".repeat(10_000) + "\""
        val result = CodeHighlighter.highlight(huge, "json", isDark = true)
        assertEquals(huge, result.text)
        assertEquals(1, result.spanStyles.size)
        assertEquals(0, result.spanStyles[0].start)
        assertEquals(huge.length, result.spanStyles[0].end)
    }
}
