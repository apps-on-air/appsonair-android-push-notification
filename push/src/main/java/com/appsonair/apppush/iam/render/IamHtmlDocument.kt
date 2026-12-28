package com.appsonair.apppush.iam.render

/**
 * Turns a message's HTML into the document the WebView loads (§5.2, §8.7):
 *
 * 1. The SDK's Content-Security-Policy meta tag, first in `<head>`. Always added, even when the
 *    page has its own: CSP policies combine, so ours can only make the page stricter, never looser.
 * 2. The bridge bootstrap right after it, before any page script.
 * 3. `data-aoa-theme` on `<html>`, so the first paint already uses the right theme (M16).
 * 4. The `color-scheme` meta tag: `light dark` only for a page that handles themes itself. Any
 *    other page gets `light`: in dark mode the browser's default text is white, which can't be
 *    read on the light card such a page draws.
 *
 * Works on fragments too: a missing `<html>` or `<head>` is added. Pure string work.
 */
internal object IamHtmlDocument {

    const val CSP =
        "default-src 'none'; img-src https: data:; style-src 'unsafe-inline' https:; font-src https: data:; " +
            "script-src 'unsafe-inline'; media-src https:; connect-src 'none'; frame-src 'none'; form-action 'none'"

    private val HTML_TAG = Regex("<html(\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    private val HEAD_TAG = Regex("<head(\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    private val DOCTYPE = Regex("^\\s*<!doctype[^>]*>", RegexOption.IGNORE_CASE)
    private val THEME_ATTR = Regex("\\sdata-aoa-theme\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)", RegexOption.IGNORE_CASE)

    /** The opt-out tag a page uses when it scales its own text by `init.font_scale`. */
    const val PAGE_FONT_SCALE_META = "<meta name=\"aoa-font-scale\" content=\"page\">"

    /** A page that mentions any of these handles light and dark itself. */
    private val THEME_AWARE = Regex("data-aoa-theme|prefers-color-scheme|color-scheme", RegexOption.IGNORE_CASE)

    private val META_TAG = Regex("<meta\\s[^>]*>", RegexOption.IGNORE_CASE)
    private val NAME_FONT_SCALE = Regex("\\sname\\s*=\\s*([\"']?)aoa-font-scale\\1(?=[\\s/>])", RegexOption.IGNORE_CASE)
    private val CONTENT_PAGE = Regex("\\scontent\\s*=\\s*([\"']?)page\\1(?=[\\s/>])", RegexOption.IGNORE_CASE)

    /**
     * True when the page declares [PAGE_FONT_SCALE_META] (open decision 5): it applies the font
     * scale itself, so the WebView must not scale text as well (`textZoom` 100). Without the tag
     * the system font scale is applied through `textZoom`.
     */
    fun pageScalesText(html: String): Boolean =
        META_TAG.findAll(html).any { NAME_FONT_SCALE.containsMatchIn(it.value) && CONTENT_PAGE.containsMatchIn(it.value) }

    fun prepare(html: String, bootstrapScript: String, theme: String): String {
        val safeTheme = if (theme == IamRenderEnvironment.THEME_DARK) theme else IamRenderEnvironment.THEME_LIGHT
        val colorScheme = if (THEME_AWARE.containsMatchIn(html)) "light dark" else "light"
        val injected = "<meta http-equiv=\"Content-Security-Policy\" content=\"$CSP\">" +
            "<meta name=\"color-scheme\" content=\"$colorScheme\">" +
            "<script>$bootstrapScript</script>"

        var doc = html
        val head = HEAD_TAG.find(doc)
        doc = if (head != null) {
            doc.substring(0, head.range.last + 1) + injected + doc.substring(head.range.last + 1)
        } else {
            val htmlTag = HTML_TAG.find(doc)
            if (htmlTag != null) {
                doc.substring(0, htmlTag.range.last + 1) + "<head>$injected</head>" + doc.substring(htmlTag.range.last + 1)
            } else {
                val doctype = DOCTYPE.find(doc)
                val prefix = doctype?.value ?: "<!doctype html>"
                val rest = if (doctype != null) doc.substring(doctype.range.last + 1) else doc
                "$prefix<html><head>$injected</head><body>$rest</body></html>"
            }
        }
        return withTheme(doc, safeTheme)
    }

    /** Sets `data-aoa-theme` on the `<html>` tag, replacing a value the page set itself. */
    private fun withTheme(doc: String, theme: String): String {
        val tag = HTML_TAG.find(doc) ?: return doc
        val attrs = THEME_ATTR.replace(tag.groupValues[1], "")
        val newTag = "<html$attrs data-aoa-theme=\"$theme\">"
        return doc.substring(0, tag.range.first) + newTag + doc.substring(tag.range.last + 1)
    }
}
