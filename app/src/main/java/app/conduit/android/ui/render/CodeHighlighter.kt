package app.conduit.android.ui.render

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import java.util.Locale

/** Theme-aware token colors for syntax-highlighted code blocks. */
data class CodePalette(
    val plain: Color,
    val keyword: Color,
    val string: Color,
    val comment: Color,
    val number: Color,
    val type: Color,
    val annotation: Color,
) {
    companion object {
        val Dark = CodePalette(
            plain = Color(0xFFF5F5F7),
            keyword = Color(0xFFBD87FA),
            string = Color(0xFF61CD80),
            comment = Color(0xFF8E8E93),
            number = Color(0xFFF5A63D),
            type = Color(0xFF6194FA),
            annotation = Color(0xFFED6BA3),
        )

        val Light = CodePalette(
            plain = Color(0xFF1C1C1E),
            keyword = Color(0xFF7042C0),
            string = Color(0xFF1B7A3D),
            comment = Color(0xFF6C6C70),
            number = Color(0xFFB35F00),
            type = Color(0xFF1F5CCC),
            annotation = Color(0xFFC23070),
        )
    }
}

/**
 * Linear-time, pure-Kotlin syntax highlighter for fenced and indented code blocks.
 * Hand-scanned so arbitrarily large outputs or unclosed literals never backtrack or overflow.
 */
object CodeHighlighter {

    private val HASH_COMMENT_LANGS = setOf(
        "py", "python", "sh", "bash", "zsh", "shell", "fish",
        "yaml", "yml", "toml", "rb", "ruby", "r", "pl", "perl",
        "dockerfile", "makefile", "make", "ini", "conf",
    )

    private val DASH_COMMENT_LANGS = setOf("sql", "lua", "hs", "haskell")

    private val SQL_KEYWORDS = setOf(
        "SELECT", "FROM", "WHERE", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE",
        "JOIN", "LEFT", "RIGHT", "INNER", "OUTER", "ON", "CREATE", "ALTER", "DROP",
        "TABLE", "INDEX", "VIEW", "ORDER", "GROUP", "BY", "HAVING", "LIMIT", "OFFSET",
        "AS", "AND", "OR", "NOT", "NULL", "IS", "IN", "EXISTS", "DISTINCT", "UNION",
        "PRIMARY", "KEY", "FOREIGN", "REFERENCES", "ASC", "DESC", "CASE", "WHEN", "THEN", "ELSE", "END",
    )

    private val KEYWORDS = setOf(
        // Kotlin & Java
        "fun", "val", "var", "class", "object", "interface", "enum", "sealed", "data",
        "return", "if", "else", "when", "for", "while", "do", "try", "catch", "finally",
        "throw", "throws", "import", "package", "private", "public", "internal", "protected",
        "override", "suspend", "companion", "null", "true", "false", "this", "super",
        "in", "is", "as", "by", "init", "constructor", "abstract", "final", "static", "void",
        "extends", "implements", "switch", "case", "break", "continue", "new", "lateinit",
        "open", "operator", "inline", "reified", "typealias", "where",
        // Swift
        "func", "let", "struct", "protocol", "extension", "guard", "defer", "actor",
        "nil", "self", "Self", "async", "await", "fileprivate", "mutating", "weak",
        // Python
        "def", "lambda", "from", "with", "yield", "pass", "None", "True", "False",
        "elif", "and", "or", "not", "del", "global", "nonlocal", "assert", "raise", "except",
        // JS & TS
        "function", "const", "export", "default", "typeof", "undefined", "of", "readonly",
        // Rust & Go
        "fn", "pub", "mut", "impl", "use", "mod", "crate", "trait", "match", "loop", "unsafe",
        "type", "go", "select", "chan", "range", "map",
        // Shell
        "fi", "then", "esac", "done", "local", "unset", "shift", "exit", "echo", "source", "set", "until",
    ) + SQL_KEYWORDS

    fun palette(isDark: Boolean): CodePalette = if (isDark) CodePalette.Dark else CodePalette.Light

    fun highlight(code: String, language: String? = null, isDark: Boolean = true): AnnotatedString =
        highlight(code, language, palette(isDark))

    fun highlight(code: String, language: String? = null, palette: CodePalette): AnnotatedString {
        if (code.isEmpty()) return AnnotatedString("")
        val lang = language?.trim()?.lowercase(Locale.ROOT)
        val hashComments = lang in HASH_COMMENT_LANGS
        val dashComments = lang in DASH_COMMENT_LANGS
        val isSql = lang == "sql"

        val keywordStyle = SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
        val stringStyle = SpanStyle(color = palette.string)
        val commentStyle = SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
        val numberStyle = SpanStyle(color = palette.number)
        val typeStyle = SpanStyle(color = palette.type)
        val annotationStyle = SpanStyle(color = palette.annotation)

        val builder = AnnotatedString.Builder(code)
        val len = code.length
        var i = 0
        while (i < len) {
            val ch = code[i]
            when {
                // Block comment /* ... */ (unclosed consumes to EOF).
                ch == '/' && i + 1 < len && code[i + 1] == '*' -> {
                    val close = code.indexOf("*/", startIndex = i + 2)
                    val end = if (close >= 0) close + 2 else len
                    builder.addStyle(commentStyle, i, end)
                    i = end
                }
                // Line comment: //, # (shell/python/yaml...), or -- (sql/lua/haskell).
                (ch == '/' && i + 1 < len && code[i + 1] == '/') ||
                    (ch == '#' && hashComments) ||
                    (ch == '-' && dashComments && i + 1 < len && code[i + 1] == '-') -> {
                    var end = i
                    while (end < len && code[end] != '\n') end++
                    builder.addStyle(commentStyle, i, end)
                    i = end
                }
                // Triple-quoted strings """...""" or '''...'''.
                (ch == '"' || ch == '\'') && i + 2 < len && code[i + 1] == ch && code[i + 2] == ch -> {
                    var j = i + 3
                    while (j < len) {
                        if (code[j] == '\\' && j + 1 < len) { j += 2; continue }
                        if (j + 2 < len && code[j] == ch && code[j + 1] == ch && code[j + 2] == ch) { j += 3; break }
                        j++
                    }
                    builder.addStyle(stringStyle, i, j)
                    i = j
                }
                // Single, double, or backtick quoted strings with backslash escapes.
                ch == '"' || ch == '\'' || ch == '`' -> {
                    var j = i + 1
                    while (j < len) {
                        if (code[j] == '\\' && j + 1 < len) { j += 2; continue }
                        if (code[j] == ch) { j++; break }
                        j++
                    }
                    builder.addStyle(stringStyle, i, j)
                    i = j
                }
                // @annotation / @decorator.
                ch == '@' && i + 1 < len && code[i + 1].isLetter() -> {
                    var end = i + 2
                    while (end < len && (code[end].isLetterOrDigit() || code[end] == '_')) end++
                    builder.addStyle(annotationStyle, i, end)
                    i = end
                }
                // Numbers (decimal, float, hex, scientific).
                ch.isDigit() -> {
                    val end = scanNumber(code, i)
                    builder.addStyle(numberStyle, i, end)
                    i = end
                }
                // Identifiers, keywords, and capitalized type names.
                ch.isLetter() || ch == '_' -> {
                    var end = i + 1
                    while (end < len && (code[end].isLetterOrDigit() || code[end] == '_')) end++
                    val word = code.substring(i, end)
                    when {
                        word in KEYWORDS || (isSql && word.uppercase(Locale.ROOT) in SQL_KEYWORDS) ->
                            builder.addStyle(keywordStyle, i, end)
                        word.length > 1 && word[0].isUpperCase() && word.any { it.isLowerCase() } ->
                            builder.addStyle(typeStyle, i, end)
                    }
                    i = end
                }
                else -> i++
            }
        }
        return builder.toAnnotatedString()
    }

    private fun scanNumber(code: String, start: Int): Int {
        val len = code.length
        var end = start
        if (code[end] == '0' && end + 1 < len && (code[end + 1] == 'x' || code[end + 1] == 'X')) {
            end += 2
            while (end < len && (code[end].isDigit() || code[end] in 'a'..'f' || code[end] in 'A'..'F' || code[end] == '_')) end++
            return end
        }
        while (end < len && (code[end].isDigit() || code[end] == '_')) end++
        if (end < len && code[end] == '.' && end + 1 < len && code[end + 1].isDigit()) {
            end++
            while (end < len && (code[end].isDigit() || code[end] == '_')) end++
        }
        if (end < len && (code[end] == 'e' || code[end] == 'E')) {
            var exp = end + 1
            if (exp < len && (code[exp] == '+' || code[exp] == '-')) exp++
            if (exp < len && code[exp].isDigit()) {
                end = exp + 1
                while (end < len && (code[end].isDigit() || code[end] == '_')) end++
            }
        }
        return end
    }
}
