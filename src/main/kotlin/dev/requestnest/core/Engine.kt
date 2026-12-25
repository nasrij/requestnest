package dev.requestnest.core

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublisher
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager

sealed class Payload {
    data object None : Payload()
    data class Text(val text: String) : Payload()
    data class Multipart(val parts: List<Field>) : Payload()
    data class File(val path: String) : Payload()
}

/** A request with all variables filled in. */
data class Prepared(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val payload: Payload,
    /** Lower-case names of headers that must not follow a redirect to another site. */
    val credentialHeaders: Set<String>,
    val warnings: List<String>,
)

class Response(
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val millis: Long,
    val url: String,
    val httpVersion: String,
    val sentHeaders: List<Pair<String, String>>,
    val redirects: List<String>,
    val warnings: List<String>,
) {
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, true) }?.second
    val contentType: String get() = header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()

    val text: String by lazy {
        val cs = Regex("charset=\"?([^\";\\s]+)", RegexOption.IGNORE_CASE).find(header("Content-Type").orEmpty())
            ?.let { runCatching { Charset.forName(it.groupValues[1]) }.getOrNull() }
        String(body, cs ?: Charsets.UTF_8)
    }

    val isBinary: Boolean by lazy {
        val t = contentType
        when {
            t.startsWith("text/") || listOf("json", "xml", "javascript", "urlencoded").any { it in t } -> false
            else -> body.take(2000).any { it.toInt() == 0 }
        }
    }
}

data class CheckResult(val description: String, val passed: Boolean, val detail: String)

object RequestBuilder {
    fun prepare(spec: RequestSpec, auth: Auth, r: Resolver): Prepared {
        val warnings = mutableListOf<String>()
        require(spec.url.isNotBlank()) { "Enter a URL first." }
        var url = r.resolve(Urls.fillPathVars(spec.url.trim(), spec.pathVars) { r.resolve(it) })
        val headers = spec.headers.filter { it.enabled && it.key.isNotBlank() }
            .map { r.resolve(it.key.trim()) to r.resolve(it.value) }.toMutableList()
        fun has(name: String) = headers.any { it.first.equals(name, true) }
        val credentials = mutableSetOf("authorization", "cookie", "proxy-authorization")

        when (auth.type) {
            AuthType.BEARER -> if (!has("Authorization")) headers += "Authorization" to "Bearer " + r.resolve(auth.token).trim()
            AuthType.BASIC -> if (!has("Authorization")) {
                val raw = r.resolve(auth.username) + ":" + r.resolve(auth.password)
                headers += "Authorization" to "Basic " + Base64.getEncoder().encodeToString(raw.toByteArray())
            }
            AuthType.API_KEY -> if (auth.keyName.isNotBlank()) {
                val k = r.resolve(auth.keyName).trim()
                val v = r.resolve(auth.keyValue)
                if (auth.keyInQuery) {
                    val base = url.substringBefore('#')
                    val sep = if ('?' in base) "&" else "?"
                    url = base + sep + Urls.encode(k) + "=" + Urls.encode(v) + url.substring(base.length)
                } else {
                    headers += k to v
                    credentials += k.lowercase()
                }
            }
            AuthType.NONE, AuthType.INHERIT -> {}
        }

        val b = spec.body
        val rows = { list: List<Field> -> list.filter { it.enabled && it.key.isNotBlank() } }
        val (type, payload) = when (b.mode) {
            BodyMode.NONE -> null to Payload.None
            BodyMode.JSON -> "application/json" to Payload.Text(r.resolve(b.text))
            BodyMode.TEXT -> "text/plain; charset=utf-8" to Payload.Text(r.resolve(b.text))
            BodyMode.XML -> "application/xml" to Payload.Text(r.resolve(b.text))
            BodyMode.FORM -> "application/x-www-form-urlencoded" to Payload.Text(rows(b.form).joinToString("&") {
                java.net.URLEncoder.encode(r.resolve(it.key), Charsets.UTF_8) + "=" +
                    java.net.URLEncoder.encode(r.resolve(it.value), Charsets.UTF_8)
            })
            // The content type carries a boundary, so it is added on sending.
            BodyMode.MULTIPART -> null to Payload.Multipart(rows(b.multipart).map {
                it.copy(key = r.resolve(it.key), value = r.resolve(it.value))
            })
            BodyMode.GRAPHQL -> "application/json" to Payload.Text(graphql(b, r))
            BodyMode.FILE -> "application/octet-stream" to Payload.File(r.resolve(b.filePath))
        }
        if (type != null && !has("Content-Type")) headers += "Content-Type" to type
        if (r.unresolved.isNotEmpty()) warnings += "No value for: " + r.unresolved.joinToString(", ") { "{{$it}}" }
        return Prepared(spec.method.trim().uppercase().ifEmpty { "GET" }, Urls.normalize(url), headers, payload, credentials, warnings)
    }

    private fun graphql(b: Body, r: Resolver): String {
        val o = JsonObject()
        o.add("query", JsonPrimitive(r.resolve(b.graphqlQuery)))
        val vars = r.resolve(b.graphqlVariables)
        if (vars.isNotBlank()) {
            val parsed = JsonPath.parse(vars)
            require(parsed != null && parsed.isJsonObject) { "GraphQL variables must be a JSON object." }
            o.add("variables", parsed)
        }
        return com.google.gson.GsonBuilder().disableHtmlEscaping().serializeNulls().create().toJson(o)
    }
}

/** Sends requests. Blocking: call it from a background thread, and interrupt the thread to cancel. */
class Engine {
    val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    private val verifying by lazy { client(true) }
    private val trusting by lazy { client(false) }

    fun send(p: Prepared, spec: RequestSpec): Response {
        val client = if (spec.verifySsl) verifying else trusting
        val warnings = p.warnings.toMutableList()
        var uri = toUri(p.url)
        var method = p.method
        var payload = p.payload
        var headers = p.headers
        val redirects = mutableListOf<String>()
        val start = System.nanoTime()
        while (true) {
            val (req, sent) = build(uri, method, headers, payload, spec.timeoutSeconds, warnings)
            val res = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
            val raw = res.body().use { readLimited(it) }
            val location = res.headers().firstValue("Location").orElse(null)
            if (spec.followRedirects && location != null && res.statusCode() in setOf(301, 302, 303, 307, 308)) {
                if (redirects.size >= 10) throw IOException("Stopped after 10 redirects.")
                val next = uri.resolve(toUriReference(location))
                if (next.scheme?.lowercase() !in setOf("http", "https")) throw IOException("Refused a redirect to $next")
                redirects += next.toString()
                // Same rules as browsers: 303 always becomes GET, 301 and 302 do so for POST.
                if ((res.statusCode() == 303 && method != "HEAD") || (res.statusCode() in 301..302 && method == "POST")) {
                    method = "GET"
                    payload = Payload.None
                    headers = headers.filter { !it.first.lowercase().startsWith("content-") }
                }
                if (origin(next) != origin(uri)) headers = headers.filter { it.first.lowercase() !in p.credentialHeaders }
                uri = next
                continue
            }
            val millis = (System.nanoTime() - start) / 1_000_000
            val resHeaders = res.headers().map().flatMap { (k, vs) -> vs.map { k to it } }.filter { !it.first.startsWith(":") }
            val encoding = res.headers().firstValue("Content-Encoding").orElse("")
            val body = try {
                decode(raw, encoding)
            } catch (e: IOException) {
                warnings += "Could not decompress the response (${e.message}); showing it as received."
                raw
            }
            return Response(
                res.statusCode(), resHeaders, body, millis, uri.toString(),
                if (res.version() == HttpClient.Version.HTTP_2) "HTTP/2" else "HTTP/1.1", sent, redirects, warnings.distinct(),
            )
        }
    }

    private fun toUri(url: String): URI {
        val uri = try {
            URI(url)
        } catch (e: java.net.URISyntaxException) {
            throw IllegalArgumentException("This is not a valid URL: $url")
        }
        require(uri.scheme?.lowercase() in setOf("http", "https")) { "Only http and https URLs are supported: $url" }
        require(uri.host != null) { "The URL has no valid host: $url" }
        return uri
    }

    private fun toUriReference(location: String): URI =
        runCatching { URI(location) }.getOrElse { URI(location.replace(" ", "%20").replace("|", "%7C")) }

    private fun origin(u: URI): String {
        val scheme = u.scheme.lowercase()
        val port = if (u.port > 0) u.port else if (scheme == "https") 443 else 80
        return "$scheme://${u.host?.lowercase()}:$port"
    }

    private fun build(
        uri: URI, method: String, headers: List<Pair<String, String>>, payload: Payload, timeout: Int, warnings: MutableList<String>,
    ): Pair<HttpRequest, List<Pair<String, String>>> {
        var all = headers
        val publisher: BodyPublisher = when (payload) {
            Payload.None -> BodyPublishers.noBody()
            is Payload.Text -> BodyPublishers.ofString(payload.text)
            is Payload.File -> BodyPublishers.ofFile(existing(payload.path))
            is Payload.Multipart -> {
                val boundary = "requestnest-" + newId()
                // A hand-written multipart header has no usable boundary, so it is replaced.
                all = all.filter { !it.first.equals("Content-Type", true) } + ("Content-Type" to "multipart/form-data; boundary=$boundary")
                multipart(payload.parts, boundary)
            }
        }
        fun has(n: String) = all.any { it.first.equals(n, true) }
        if (!has("User-Agent")) all = all + ("User-Agent" to "RequestNest")
        if (!has("Accept")) all = all + ("Accept" to "*/*")
        if (!has("Accept-Encoding")) all = all + ("Accept-Encoding" to "gzip, deflate")

        val b = HttpRequest.newBuilder(uri)
            // Plain http stays on 1.1: the upgrade headers for HTTP/2 confuse some servers.
            .version(if (uri.scheme.equals("https", true)) HttpClient.Version.HTTP_2 else HttpClient.Version.HTTP_1_1)
            .timeout(Duration.ofSeconds(timeout.coerceAtLeast(1).toLong()))
            .method(method, publisher)
        val sent = mutableListOf<Pair<String, String>>()
        for ((k, v) in all) {
            if (k.lowercase() in RESTRICTED) {
                warnings += "The $k header is set automatically, so your value was not sent."
                continue
            }
            try {
                b.header(k, v)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Header \"$k\" has a name or value that HTTP does not allow.")
            }
            sent += k to v
        }
        return b.build() to sent
    }

    private fun existing(path: String): Path {
        require(path.isNotBlank()) { "Choose a file to send." }
        val p = Path.of(path)
        require(Files.isRegularFile(p)) { "File not found: $path" }
        return p
    }

    private fun multipart(parts: List<Field>, boundary: String): BodyPublisher {
        fun quote(s: String) = s.replace("\"", "%22").replace("\r", "%0D").replace("\n", "%0A")
        val pubs = mutableListOf<BodyPublisher>()
        for (f in parts) {
            val head = "--$boundary\r\nContent-Disposition: form-data; name=\"${quote(f.key)}\""
            if (f.isFile) {
                val p = existing(f.value)
                val type = Files.probeContentType(p) ?: "application/octet-stream"
                pubs += BodyPublishers.ofString("$head; filename=\"${quote(p.fileName.toString())}\"\r\nContent-Type: $type\r\n\r\n")
                pubs += BodyPublishers.ofFile(p)
                pubs += BodyPublishers.ofString("\r\n")
            } else {
                pubs += BodyPublishers.ofString("$head\r\n\r\n${f.value}\r\n")
            }
        }
        pubs += BodyPublishers.ofString("--$boundary--\r\n")
        return BodyPublishers.concat(*pubs.toTypedArray())
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            out.write(buf, 0, n)
            if (out.size() > MAX_BODY) throw IOException("The response is larger than ${MAX_BODY / 1024 / 1024} MB.")
        }
    }

    private fun decode(raw: ByteArray, encoding: String): ByteArray = when {
        raw.isEmpty() -> raw
        encoding.equals("gzip", true) -> readLimited(GZIPInputStream(ByteArrayInputStream(raw)))
        encoding.equals("deflate", true) -> readLimited(InflaterInputStream(ByteArrayInputStream(raw)))
        else -> raw
    }

    private fun client(verify: Boolean): HttpClient {
        val b = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).cookieHandler(cookies)
            .connectTimeout(Duration.ofSeconds(30))
        ProxySelector.getDefault()?.let { b.proxy(it) }
        val ctx = SSLContext.getInstance("TLS")
        if (verify) {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            ctx.init(null, tmf.trustManagers, null)
        } else {
            ctx.init(null, arrayOf(TrustEverything), null)
        }
        return b.sslContext(ctx).build()
    }

    /** Used only for requests where the user switched certificate checks off. */
    private object TrustEverything : X509ExtendedTrustManager() {
        override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?) {}
        override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?) {}
        override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?, s: Socket?) {}
        override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?, s: Socket?) {}
        override fun checkClientTrusted(c: Array<X509Certificate>?, a: String?, e: SSLEngine?) {}
        override fun checkServerTrusted(c: Array<X509Certificate>?, a: String?, e: SSLEngine?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        const val MAX_BODY = 50 * 1024 * 1024
        private val RESTRICTED = setOf("connection", "content-length", "expect", "host", "upgrade", "transfer-encoding")

        fun describe(e: Throwable): String = when (e) {
            is java.net.http.HttpConnectTimeoutException -> "Could not connect in time."
            is java.net.http.HttpTimeoutException -> "The server did not answer in time. The limit is in the Settings tab."
            is java.net.ConnectException -> when (e.cause) {
                is java.nio.channels.UnresolvedAddressException -> "Host not found. Check the URL and your connection."
                else -> "Could not connect. Is the server running?"
            }
            is java.net.UnknownHostException -> "Host not found: ${e.message}"
            is javax.net.ssl.SSLException -> "Secure connection failed: ${e.message}. For a test server with its own certificate, " +
                "switch off \"Verify SSL certificate\" in the Settings tab."
            is InterruptedException -> "Cancelled."
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}

object Checks {
    fun run(checks: List<Check>, res: Response, r: Resolver): List<CheckResult> = checks.filter { it.enabled }.map { c ->
        val expected = r.resolve(c.expected)
        val subject = when (c.source) {
            Source.HEADER, Source.JSON -> "${c.source.label} ${c.path}"
            else -> c.source.label
        }
        val name = if (c.op == Op.EXISTS) "$subject exists" else "$subject ${c.op.label} $expected"
        try {
            val actual = read(c.source, r.resolve(c.path), res)
            CheckResult(name, matches(c.op, actual, expected), if (actual == null) "not found" else "was ${actual.take(200)}")
        } catch (e: IllegalArgumentException) {
            CheckResult(name, false, e.message ?: "invalid check")
        }
    }

    /** Returns the variables to set, and a message for each capture that found nothing. */
    fun capture(captures: List<Capture>, res: Response): Pair<Map<String, String>, List<String>> {
        val found = linkedMapOf<String, String>()
        val problems = mutableListOf<String>()
        for (c in captures.filter { it.enabled && it.variable.isNotBlank() }) {
            val v = try {
                read(c.source, c.path, res)
            } catch (e: IllegalArgumentException) {
                null
            }
            if (v == null) problems += "Nothing to save in {{${c.variable}}}: ${c.source.label} ${c.path} not found."
            else found[c.variable.trim()] = v
        }
        return found to problems
    }

    private fun read(s: Source, path: String, res: Response): String? = when (s) {
        Source.STATUS -> res.status.toString()
        Source.TIME -> res.millis.toString()
        Source.HEADER -> res.header(path.trim())
        Source.BODY -> res.text
        Source.JSON -> JsonPath.parse(res.text)?.let { JsonPath.find(it, path) }?.let(JsonPath::text)
    }

    private fun matches(op: Op, actual: String?, expected: String): Boolean {
        if (op == Op.EXISTS) return actual != null
        if (actual == null) return op == Op.NOT_EQUALS
        val a = actual.toBigDecimalOrNull()
        val e = expected.trim().toBigDecimalOrNull()
        return when (op) {
            Op.EQUALS -> actual == expected || (a != null && e != null && a.compareTo(e) == 0)
            Op.NOT_EQUALS -> !matches(Op.EQUALS, actual, expected)
            Op.CONTAINS -> expected in actual
            Op.MATCHES -> Regex(expected).containsMatchIn(actual)
            Op.LESS -> a != null && e != null && a < e
            Op.GREATER -> a != null && e != null && a > e
            Op.EXISTS -> true
        }
    }
}
