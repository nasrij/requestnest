package dev.requestnest.core

object Curl {
    private val SHORT_WITH_VALUE = "XHdFubAeomwxcEKTrCDQYyzt".toSet()
    private val LONG_WITH_VALUE = setOf(
        "request", "header", "data", "data-raw", "data-binary", "data-ascii", "data-urlencode", "json", "form", "form-string",
        "user", "url", "cookie", "user-agent", "referer", "max-time", "connect-timeout", "output", "write-out", "proxy", "cert",
        "key", "cacert", "capath", "retry", "retry-delay", "resolve", "oauth2-bearer", "cookie-jar", "upload-file", "range",
        "config", "interface", "max-redirs", "ciphers", "proxy-user", "limit-rate", "dump-header",
    )
    private val SHORT_TO_LONG = mapOf(
        'X' to "request", 'H' to "header", 'd' to "data", 'F' to "form", 'u' to "user", 'b' to "cookie", 'A' to "user-agent",
        'e' to "referer", 'm' to "max-time", 'k' to "insecure", 'G' to "get", 'I' to "head", 'T' to "upload-file",
    )

    fun looksLike(text: String) = Regex("^\\s*(\\$\\s*)?curl(\\.exe)?\\s").containsMatchIn(text)

    fun parse(command: String): RequestSpec {
        val args = tokenize(command.trim().removePrefix("$").trim())
        require(args.isNotEmpty() && args[0].removeSuffix(".exe") == "curl") { "This does not start with \"curl\"." }
        val options = mutableListOf<Pair<String, String>>()
        val urls = mutableListOf<String>()
        var i = 1
        fun value(name: String): String {
            i++
            return args.getOrNull(i) ?: throw IllegalArgumentException("The curl option $name needs a value.")
        }
        while (i < args.size) {
            val a = args[i]
            when {
                a.startsWith("--") -> {
                    val name = a.drop(2).substringBefore('=')
                    options += name to when {
                        name !in LONG_WITH_VALUE -> ""
                        '=' in a -> a.substringAfter('=')
                        else -> value(a)
                    }
                }
                a.startsWith("-") && a.length > 1 -> {
                    var j = 1
                    while (j < a.length) {
                        val c = a[j]
                        val name = SHORT_TO_LONG[c] ?: c.toString()
                        if (c in SHORT_WITH_VALUE) {
                            options += name to if (j + 1 < a.length) a.substring(j + 1) else value("-$c")
                            break
                        }
                        options += name to ""
                        j++
                    }
                }
                else -> urls += a
            }
            i++
        }

        val spec = RequestSpec(auth = Auth(AuthType.NONE))
        var method: String? = null
        val data = mutableListOf<String>()
        var jsonFlag = false
        var asQuery = false
        for ((name, v) in options) when (name) {
            "request" -> method = v.uppercase()
            "header" -> if (':' in v) spec.headers += Field(key = v.substringBefore(':').trim(), value = v.substringAfter(':').trim())
            "data", "data-ascii", "data-binary" ->
                if (v.startsWith("@")) spec.body = Body(BodyMode.FILE, filePath = v.drop(1)) else data += v
            "data-raw" -> data += v
            "json" -> { data += v; jsonFlag = true }
            "data-urlencode" -> data += if ('=' in v) {
                val k = v.substringBefore('=')
                (if (k.isEmpty()) "" else "$k=") + Urls.encode(v.substringAfter('='))
            } else Urls.encode(v)
            "form", "form-string" -> {
                val k = v.substringBefore('=')
                val x = v.substringAfter('=', "")
                spec.body.mode = BodyMode.MULTIPART
                spec.body.multipart += if (name == "form" && x.startsWith("@")) {
                    Field(key = k, value = x.drop(1).substringBefore(';').trim('"'), isFile = true)
                } else Field(key = k, value = x)
            }
            "user" -> spec.auth = Auth(AuthType.BASIC, username = v.substringBefore(':'), password = v.substringAfter(':', ""))
            "oauth2-bearer" -> spec.auth = Auth(AuthType.BEARER, token = v)
            "cookie" -> spec.headers += Field(key = "Cookie", value = v)
            "user-agent" -> spec.headers += Field(key = "User-Agent", value = v)
            "referer" -> spec.headers += Field(key = "Referer", value = v)
            "insecure" -> spec.verifySsl = false
            "max-time" -> v.toDoubleOrNull()?.let { spec.timeoutSeconds = Math.ceil(it).toInt().coerceAtLeast(1) }
            "url" -> urls += v
            "get" -> asQuery = true
            "head" -> method = method ?: "HEAD"
            "upload-file" -> { spec.body = Body(BodyMode.FILE, filePath = v); method = method ?: "PUT" }
        }
        spec.url = urls.firstOrNull() ?: throw IllegalArgumentException("No URL found in the curl command.")
        if (data.isNotEmpty()) {
            val joined = data.joinToString("&")
            if (asQuery) {
                spec.url += (if ('?' in spec.url) "&" else "?") + joined
            } else {
                setData(spec, joined, jsonFlag)
            }
        }
        // RequestNest adds this content type itself, with the right boundary.
        if (spec.body.mode == BodyMode.MULTIPART) spec.headers.removeAll { it.key.equals("Content-Type", true) }
        spec.method = method ?: if (spec.body.mode != BodyMode.NONE) "POST" else "GET"
        spec.params = Urls.syncParams(spec.url, emptyList())
        spec.pathVars = Urls.syncPathVars(spec.url, emptyList())
        return spec
    }

    private fun setData(spec: RequestSpec, data: String, json: Boolean) {
        val header = spec.headers.firstOrNull { it.key.equals("Content-Type", true) }
        val type = header?.value?.lowercase().orEmpty()
        val t = data.trim()
        when {
            json || "json" in type || (type.isEmpty() && (t.startsWith("{") || t.startsWith("["))) -> {
                spec.body = Body(BodyMode.JSON, text = data)
                if (type.substringBefore(';').trim() == "application/json") spec.headers.remove(header)
            }
            "xml" in type -> spec.body = Body(BodyMode.XML, text = data)
            type.isEmpty() || "x-www-form-urlencoded" in type -> {
                fun dec(s: String) = runCatching { java.net.URLDecoder.decode(s, Charsets.UTF_8) }.getOrDefault(s)
                spec.body = Body(BodyMode.FORM, form = data.split('&').filter { it.isNotEmpty() }
                    .map { Field(key = dec(it.substringBefore('=')), value = dec(it.substringAfter('=', ""))) }.toMutableList())
                spec.headers.remove(header)
            }
            else -> spec.body = Body(BodyMode.TEXT, text = data)
        }
    }

    /** Splits a command the way a POSIX shell does, including `$'...'` strings and line continuations. */
    fun tokenize(s: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var started = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    when {
                        s.startsWith("\\\r\n", i) -> i++
                        s[i + 1] != '\n' -> { cur.append(s[i + 1]); started = true }
                    }
                    i++
                }
                c == '$' && s.getOrNull(i + 1) == '\'' -> {
                    started = true
                    i += 2
                    while (i < s.length && s[i] != '\'') {
                        if (s[i] == '\\' && i + 1 < s.length) {
                            i++
                            when (val e = s[i]) {
                                'n' -> cur.append('\n')
                                't' -> cur.append('\t')
                                'r' -> cur.append('\r')
                                'u', 'x' -> {
                                    val max = if (e == 'u') 4 else 2
                                    val hex = s.substring(i + 1).take(max).takeWhile { Character.digit(it, 16) >= 0 }
                                    if (hex.isEmpty()) cur.append('\\').append(e) else cur.append(hex.toInt(16).toChar())
                                    i += hex.length
                                }
                                else -> cur.append(e)
                            }
                        } else cur.append(s[i])
                        i++
                    }
                }
                c == '\'' -> {
                    started = true
                    val end = s.indexOf('\'', i + 1).let { if (it < 0) s.length else it }
                    cur.append(s, i + 1, end)
                    i = end
                }
                c == '"' -> {
                    started = true
                    i++
                    while (i < s.length && s[i] != '"') {
                        if (s[i] == '\\' && i + 1 < s.length && s[i + 1] in "\"\\$`\n") {
                            i++
                            if (s[i] != '\n') cur.append(s[i])
                        } else cur.append(s[i])
                        i++
                    }
                }
                c.isWhitespace() -> if (started || cur.isNotEmpty()) {
                    out += cur.toString()
                    cur.clear()
                    started = false
                }
                else -> cur.append(c)
            }
            i++
        }
        if (started || cur.isNotEmpty()) out += cur.toString()
        return out
    }
}
