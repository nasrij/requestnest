package dev.requestnest.core

/** URL text handling that leaves `{{variables}}` alone. */
object Urls {
    fun parseQuery(url: String): List<Field> {
        val q = url.substringBefore('#').substringAfter('?', "")
        if (q.isEmpty()) return emptyList()
        return q.split('&').filter { it.isNotEmpty() }
            .map { Field(key = it.substringBefore('='), value = it.substringAfter('=', "")) }
    }

    fun withQuery(url: String, params: List<Field>): String {
        val hash = url.indexOf('#').let { if (it < 0) "" else url.substring(it) }
        val base = url.substringBefore('#').substringBefore('?')
        val q = params.filter { it.enabled && it.key.isNotEmpty() }.joinToString("&") {
            val k = escapeSeparators(it.key).replace("=", "%3D")
            if (it.value.isEmpty()) k else k + "=" + escapeSeparators(it.value)
        }
        return base + (if (q.isEmpty()) "" else "?$q") + hash
    }

    /** After the URL text was edited: takes the query from the URL, and keeps descriptions and switched-off rows. */
    fun syncParams(url: String, old: List<Field>): MutableList<Field> {
        val pool = old.filter { it.enabled }.toMutableList()
        val fresh = parseQuery(url).map { p ->
            val match = pool.firstOrNull { it.key == p.key }
            if (match != null) pool.remove(match)
            p.copy(description = match?.description.orEmpty())
        }
        return (fresh + old.filter { !it.enabled }).toMutableList()
    }

    private val PATH_VAR = Regex("(?<=/):([A-Za-z_][A-Za-z0-9_-]*)(?=[/?#.]|$)")

    private fun pathStart(url: String): Int {
        val scheme = url.indexOf("://")
        return url.indexOf('/', if (scheme < 0) 0 else scheme + 3).let { if (it < 0) url.length else it }
    }

    private fun pathEnd(url: String) = url.indexOfAny(charArrayOf('?', '#')).let { if (it < 0) url.length else it }

    fun pathVarNames(url: String): List<String> {
        val s = pathStart(url)
        val e = pathEnd(url)
        return if (s >= e) emptyList() else PATH_VAR.findAll(url.substring(s, e)).map { it.groupValues[1] }.distinct().toList()
    }

    fun syncPathVars(url: String, old: List<Field>): MutableList<Field> =
        pathVarNames(url).map { n -> old.firstOrNull { it.key == n } ?: Field(key = n) }.toMutableList()

    fun fillPathVars(url: String, vars: List<Field>, resolve: (String) -> String): String {
        val s = pathStart(url)
        val e = pathEnd(url)
        if (s >= e) return url
        val path = PATH_VAR.replace(url.substring(s, e)) { m ->
            val v = vars.firstOrNull { it.key == m.groupValues[1] }?.value.orEmpty()
            if (v.isEmpty()) m.value else encode(resolve(v))
        }
        return url.substring(0, s) + path + url.substring(e)
    }

    private fun escapeSeparators(s: String) = s.replace("&", "%26").replace("#", "%23")

    fun encode(s: String): String = java.net.URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    private const val LEGAL = "-._~:/?#[]@!$&'()*+,;="

    /** Adds a missing scheme and percent-encodes characters that URLs do not allow, without double-encoding. */
    fun normalize(raw: String): String {
        var url = raw.trim()
        if ("://" !in url.substringBefore('?')) url = "http://$url"
        val authorityEnd = pathStart(url).coerceAtMost(pathEnd(url))
        val sb = StringBuilder(url.substring(0, authorityEnd))
        var i = authorityEnd
        while (i < url.length) {
            val cp = url.codePointAt(i)
            val c = url[i]
            val isEscape = c == '%' && i + 2 < url.length &&
                Character.digit(url[i + 1], 16) >= 0 && Character.digit(url[i + 2], 16) >= 0
            when {
                isEscape -> sb.append(c)
                // Brackets are common in query strings (a[]=1), but java.net.URI rejects them in a path.
                (c == '[' || c == ']') && i < pathEnd(url) -> sb.append(encode(c.toString()))
                cp < 128 && (c.isLetterOrDigit() || c in LEGAL) -> sb.append(c)
                else -> sb.append(encode(String(Character.toChars(cp))))
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
}
