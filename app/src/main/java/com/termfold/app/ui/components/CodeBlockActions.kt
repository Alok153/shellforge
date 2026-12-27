package com.termfold.app.ui.components

import java.util.Locale

/**
 * Pure helpers for the fenced-code action bar: language-aware filenames/MIME, live-preview
 * detection and safe project path validation. Shared by the Compose UI and JVM tests.
 */
object CodeBlockActions {
    private val previewableLanguages = setOf("html", "htm", "svg", "markdown", "md")

    private val languageAliases = mapOf(
        "htm" to "html",
        "html" to "html",
        "svg" to "svg",
        "md" to "markdown",
        "markdown" to "markdown",
        "js" to "javascript",
        "jsx" to "javascript",
        "ts" to "typescript",
        "tsx" to "typescript",
        "py" to "python",
        "python" to "python",
        "kt" to "kotlin",
        "kts" to "kotlin",
        "kotlin" to "kotlin",
        "java" to "java",
        "c" to "c",
        "cpp" to "cpp",
        "c++" to "cpp",
        "cs" to "csharp",
        "csharp" to "csharp",
        "go" to "go",
        "golang" to "go",
        "rs" to "rust",
        "rust" to "rust",
        "rb" to "ruby",
        "ruby" to "ruby",
        "php" to "php",
        "swift" to "swift",
        "sh" to "shell",
        "bash" to "shell",
        "shell" to "shell",
        "zsh" to "shell",
        "json" to "json",
        "yaml" to "yaml",
        "yml" to "yaml",
        "toml" to "toml",
        "xml" to "xml",
        "css" to "css",
        "scss" to "scss",
        "sql" to "sql",
        "dart" to "dart",
        "lua" to "lua",
        "r" to "r",
        "gradle" to "gradle",
        "groovy" to "groovy",
    )

    fun canonical(language: String): String {
        val cleaned = language.trim().lowercase(Locale.US).substringAfter(' ').trim()
        return languageAliases[cleaned] ?: cleaned
    }

    fun isPreviewable(language: String): Boolean =
        canonical(language) in setOf("html", "svg", "markdown")

    fun suggestedFilename(language: String): String = when (canonical(language)) {
        "html" -> "index.html"
        "css" -> "style.css"
        "javascript" -> "script.js"
        "typescript" -> "main.ts"
        "python" -> "main.py"
        "kotlin" -> "Main.kt"
        "java" -> "Main.java"
        "c" -> "main.c"
        "cpp" -> "main.cpp"
        "csharp" -> "Program.cs"
        "go" -> "main.go"
        "rust" -> "main.rs"
        "ruby" -> "main.rb"
        "php" -> "index.php"
        "swift" -> "main.swift"
        "shell" -> "script.sh"
        "json" -> "data.json"
        "yaml" -> "config.yaml"
        "toml" -> "config.toml"
        "xml" -> "data.xml"
        "svg" -> "image.svg"
        "markdown" -> "README.md"
        "sql" -> "query.sql"
        "dart" -> "main.dart"
        "lua" -> "main.lua"
        "r" -> "script.R"
        "scss" -> "style.scss"
        "gradle" -> "build.gradle"
        "groovy" -> "script.groovy"
        else -> "code.txt"
    }

    fun mimeType(language: String): String = when (canonical(language)) {
        "html" -> "text/html"
        "css" -> "text/css"
        "scss" -> "text/x-scss"
        "javascript" -> "text/javascript"
        "typescript" -> "text/x-typescript"
        "python" -> "text/x-python"
        "kotlin" -> "text/x-kotlin"
        "java" -> "text/x-java-source"
        "c" -> "text/x-c"
        "cpp" -> "text/x-c++src"
        "csharp" -> "text/x-csharp"
        "go" -> "text/x-go"
        "rust" -> "text/x-rust"
        "ruby" -> "text/x-ruby"
        "php" -> "application/x-httpd-php"
        "swift" -> "text/x-swift"
        "shell" -> "application/x-sh"
        "json" -> "application/json"
        "yaml" -> "application/yaml"
        "toml" -> "application/toml"
        "xml" -> "application/xml"
        "svg" -> "image/svg+xml"
        "markdown" -> "text/markdown"
        "sql" -> "application/sql"
        "dart" -> "application/dart"
        "lua" -> "text/x-lua"
        "r" -> "text/x-r"
        "gradle" -> "text/x-groovy"
        "groovy" -> "text/x-groovy"
        else -> "text/plain"
    }

    fun extensionFor(language: String): String {
        val name = suggestedFilename(language)
        val dot = name.lastIndexOf('.')
        return if (dot >= 0) name.substring(dot) else ".txt"
    }

    /**
     * Validates a filename the user typed for a Workbench project. Rejects absolute paths,
     * traversal (`..`), separators, NUL and hidden/blank names; guarantees the result stays
     * directly inside the selected project directory.
     */
    fun safeFilename(raw: String, language: String = ""): String? {
        var name = raw.trim()
        if (name.isBlank()) return null
        if (name.any { it == '\u0000' || it == '/' || it == '\\' }) return null
        if (name == "." || name == ".." || name.startsWith(".")) return null
        if (name.contains("..")) return null
        if (name.length > 120) return null
        if (Regex("""[<>:"|?*\u0000-\u001f]""").containsMatchIn(name)) return null
        if (language.isNotBlank() && !name.contains('.')) {
            name += extensionFor(language)
        }
        return name
    }

    /** True when [target] resolves inside [projectDir] without traversing outside it. */
    fun isInsideProject(projectDir: java.io.File, target: java.io.File): Boolean = runCatching {
        val root = projectDir.canonicalFile
        val child = target.canonicalFile
        child.path.startsWith(root.path + java.io.File.separator)
    }.getOrDefault(false)

    /** Script injected into Live Preview pages to report uncaught JS errors/rendering failures. */
    fun jsErrorHook(): String = """
        <script>
        (function(){
          function send(message){
            try { if (window.AndroidPreview && AndroidPreview.reportError) AndroidPreview.reportError(String(message).slice(0, 400)); } catch (e) {}
          }
          window.onerror = function(msg, src, line, col){
            send(msg + (line ? " (line " + line + (col ? ":" + col : "") + ")" : ""));
            return false;
          };
          window.addEventListener('unhandledrejection', function(e){
            var reason = e && e.reason;
            send('Unhandled rejection: ' + ((reason && reason.message) || reason));
          });
        })();
        </script>
    """.trimIndent()

    /** Escapes text for HTML output; never emits raw user markup for Markdown preview. */
    fun escapeHtml(text: String): String = buildString(text.length + 16) {
        text.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun inlineMarkdownToHtml(text: String): String {
        var html = escapeHtml(text)
        html = Regex("""`([^`]+)`""").replace(html) { "<code>${it.groupValues[1]}</code>" }
        html = Regex("""\*\*([^*]+)\*\*""").replace(html) { "<strong>${it.groupValues[1]}</strong>" }
        html = Regex("""__([^_]+)__""").replace(html) { "<strong>${it.groupValues[1]}</strong>" }
        html = Regex("""(^|[^\w*])\*([^*\n]+)\*""").replace(html) { "${it.groupValues[1]}<em>${it.groupValues[2]}</em>" }
        html = Regex("""\[([^\]]+)\]\((https?://[^\s)]+)\)""").replace(html) {
            """<a href="${it.groupValues[2]}" rel="noopener noreferrer">${it.groupValues[1]}</a>"""
        }
        return html
    }

    /** Simple Markdown -> HTML used by the Live Preview sheet (same block model as Chat). */
    fun markdownToHtml(markdown: String): String {
        val blocks = parseMarkdown(markdown)
        val out = StringBuilder()
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> {
                    val tag = "h${block.level.coerceIn(1, 6)}"
                    out.append("<$tag>${inlineMarkdownToHtml(block.text)}</$tag>")
                }
                is MdBlock.Paragraph -> out.append("<p>${inlineMarkdownToHtml(block.text).replace("\n", "<br>")}</p>")
                is MdBlock.ListBlock -> {
                    val tag = if (block.ordered) "ol" else "ul"
                    val startAttr = if (block.ordered && block.start != 1) " start=\"${block.start}\"" else ""
                    out.append("<$tag$startAttr>")
                    block.items.forEach { item ->
                        out.append("<li>${inlineMarkdownToHtml(item.text)}</li>")
                    }
                    out.append("</$tag>")
                }
                is MdBlock.Quote -> out.append("<blockquote>${inlineMarkdownToHtml(block.text).replace("\n", "<br>")}</blockquote>")
                is MdBlock.Code -> {
                    val langClass = block.language.trim().takeIf { it.isNotBlank() }?.let { " class=\"language-${escapeHtml(it)}\"" }.orEmpty()
                    out.append("<pre><code$langClass>${escapeHtml(block.code)}</code></pre>")
                }
                is MdBlock.Table -> {
                    out.append("<table><thead><tr>")
                    block.header.forEach { cell -> out.append("<th>${inlineMarkdownToHtml(cell)}</th>") }
                    out.append("</tr></thead><tbody>")
                    block.rows.forEach { row ->
                        out.append("<tr>")
                        row.forEach { cell -> out.append("<td>${inlineMarkdownToHtml(cell)}</td>") }
                        out.append("</tr>")
                    }
                    out.append("</tbody></table>")
                }
                MdBlock.Rule -> out.append("<hr>")
            }
        }
        return out.toString()
    }

    private fun injectPreviewHead(html: String, hook: String, meta: String): String {
        val headOpen = Regex("(?i)<head[^>]*>").find(html)
        if (headOpen != null) {
            val afterOpen = headOpen.range.last + 1
            var result = html.substring(0, afterOpen) + hook + html.substring(afterOpen)
            val headClose = Regex("(?i)</head\\s*>").find(result)
            result = if (headClose != null) {
                result.substring(0, headClose.range.first) + meta + result.substring(headClose.range.first)
            } else {
                result
            }
            return result
        }
        val htmlOpen = Regex("(?i)<html[^>]*>").find(html)
        if (htmlOpen != null) {
            val afterOpen = htmlOpen.range.last + 1
            return html.substring(0, afterOpen) + "<head>$meta$hook</head>" + html.substring(afterOpen)
        }
        return meta + hook + html
    }

    private val PREVIEW_CSS = """
        :root { color-scheme: dark; }
        html, body { margin: 0; padding: 0; background: #08080A; color: #E8E8EA; }
        body { font-family: -apple-system, Roboto, "Noto Sans", system-ui, sans-serif; line-height: 1.55; font-size: 15px; }
        body.md { padding: 16px 18px 32px; }
        body.svg { min-height: 100vh; display: flex; align-items: center; justify-content: center; box-sizing: border-box; padding: 12px; }
        body.svg svg { max-width: 100%; max-height: 88vh; height: auto; width: auto; }
        body.desktop.md { max-width: 900px; margin: 0 auto; padding: 26px 30px 48px; }
        h1, h2, h3, h4, h5, h6 { line-height: 1.25; margin: 1.1em 0 .45em; color: #fff; }
        h1 { font-size: 1.7em; } h2 { font-size: 1.4em; } h3 { font-size: 1.2em; }
        p { margin: .65em 0; }
        a { color: #7AA2FF; }
        code { font-family: ui-monospace, "Roboto Mono", Menlo, monospace; background: #1A1A20; border-radius: 5px; padding: 1px 5px; font-size: 90%; }
        pre { background: #101014; border: 1px solid #26262E; border-radius: 10px; padding: 12px; overflow: auto; }
        pre code { background: transparent; padding: 0; font-size: 13px; }
        blockquote { border-left: 3px solid #3A3A46; margin: .8em 0; padding: .1em 0 .1em 12px; color: #B4B4C0; }
        table { border-collapse: collapse; margin: .8em 0; width: 100%; }
        th, td { border: 1px solid #303038; padding: 6px 9px; text-align: left; }
        th { background: #17171D; }
        ul, ol { padding-left: 1.45em; }
        hr { border: 0; border-top: 1px solid #2A2A33; margin: 1.1em 0; }
    """.trimIndent()

    /**
     * Builds the self-contained preview document loaded by the sandboxed WebView. HTML previews
     * keep the author's markup and get a viewport meta + JS error hook injected; SVG, Markdown
     * and any other text are wrapped in a dark themed page.
     */
    fun previewDocument(language: String, code: String, desktop: Boolean): String {
        val viewport = if (desktop) "width=1280, initial-scale=1" else "width=device-width, initial-scale=1"
        val meta = "<meta name=\"viewport\" content=\"$viewport\">"
        val hook = jsErrorHook()
        val css = "<style>$PREVIEW_CSS</style>"
        return when (canonical(language)) {
            "html" -> injectPreviewHead(code, hook, meta)
            "svg" -> "<!DOCTYPE html><html><head>$meta$hook$css</head>" +
                "<body class=\"svg${if (desktop) " desktop" else ""}\">$code</body></html>"
            "markdown" -> "<!DOCTYPE html><html><head>$meta$hook$css</head>" +
                "<body class=\"md${if (desktop) " desktop" else ""}\">${markdownToHtml(code)}</body></html>"
            else -> "<!DOCTYPE html><html><head>$meta$hook$css</head>" +
                "<body class=\"md${if (desktop) " desktop" else ""}\"><pre><code>${escapeHtml(code)}</code></pre></body></html>"
        }
    }
}
