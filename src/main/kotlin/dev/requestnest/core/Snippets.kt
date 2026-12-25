package dev.requestnest.core

/** Turns a prepared request into code. */
enum class Snippet(val label: String, val extension: String, val render: (Prepared) -> String) {
    CURL("cURL", "sh", ::curl),
    JAVA("Java HttpClient", "java", ::java),
    KOTLIN("Kotlin HttpClient", "kt", ::kotlin),
    PYTHON("Python requests", "py", ::python),
    JAVASCRIPT("JavaScript fetch", "js", ::javascript);

    override fun toString() = label
}

private fun curl(p: Prepared): String {
    fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
    val lines = mutableListOf("curl -X ${p.method} ${q(p.url)}")
    p.headers.forEach { (k, v) -> lines += "-H ${q("$k: $v")}" }
    when (val b = p.payload) {
        Payload.None -> {}
        is Payload.Text -> lines += "--data-raw ${q(b.text)}"
        is Payload.File -> lines += "--data-binary ${q("@" + b.path)}"
        is Payload.Multipart -> b.parts.forEach {
            lines += if (it.isFile) "-F ${q("${it.key}=@${it.value}")}" else "--form-string ${q("${it.key}=${it.value}")}"
        }
    }
    return lines.joinToString(" \\\n  ")
}

/** Double-quoted literal that is valid in Java, JavaScript and Python. */
private fun str(s: String): String = buildString {
    append('"')
    for (c in s) when {
        c == '"' -> append("\\\"")
        c == '\\' -> append("\\\\")
        c == '\n' -> append("\\n")
        c == '\r' -> append("\\r")
        c == '\t' -> append("\\t")
        c < ' ' -> append("\\u%04x".format(c.code))
        else -> append(c)
    }
    append('"')
}

private fun kstr(s: String) = str(s).replace("$", "\\$")

private fun jvm(p: Prepared, string: (String) -> String, end: String, declare: (String, String) -> String): String = buildString {
    val payload = p.payload
    val publisher = when (payload) {
        Payload.None -> "HttpRequest.BodyPublishers.noBody()"
        is Payload.Text -> "HttpRequest.BodyPublishers.ofString(body)"
        is Payload.File -> "HttpRequest.BodyPublishers.ofFile(Path.of(${string(payload.path)}))"
        is Payload.Multipart -> "HttpRequest.BodyPublishers.noBody()"
    }
    if (payload is Payload.Text) appendLine(declare("body", string(payload.text)))
    if (payload is Payload.Multipart) appendLine("// java.net.http has no multipart support: build the body with a library such as OkHttp.")
    appendLine(declare("request", "HttpRequest.newBuilder(URI.create(${string(p.url)}))").removeSuffix(end))
    p.headers.forEach { (k, v) -> appendLine("    .header(${string(k)}, ${string(v)})") }
    appendLine("    .method(${string(p.method)}, $publisher)")
    appendLine("    .build()$end")
    appendLine(declare("response", "HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())"))
    append("${if (end.isEmpty()) "println" else "System.out.println"}(response.body())$end")
}

private const val IMPORTS = "java.net.URI|java.net.http.HttpClient|java.net.http.HttpRequest|java.net.http.HttpResponse|java.nio.file.Path"

private fun java(p: Prepared) = IMPORTS.split('|').joinToString("\n") { "import $it;" } + "\n\n" +
    jvm(p, ::str, ";") { n, v -> "var $n = $v;" }

private fun kotlin(p: Prepared) = IMPORTS.split('|').joinToString("\n") { "import $it" } + "\n\n" +
    jvm(p, ::kstr, "") { n, v -> "val $n = $v" }

private fun python(p: Prepared): String = buildString {
    appendLine("import requests\n")
    appendLine("response = requests.request(")
    appendLine("    ${str(p.method)},")
    appendLine("    ${str(p.url)},")
    if (p.headers.isNotEmpty()) {
        appendLine("    headers={")
        p.headers.forEach { (k, v) -> appendLine("        ${str(k)}: ${str(v)},") }
        appendLine("    },")
    }
    when (val b = p.payload) {
        Payload.None -> {}
        is Payload.Text -> appendLine("    data=${str(b.text)}.encode(\"utf-8\"),")
        is Payload.File -> appendLine("    data=open(${str(b.path)}, \"rb\"),")
        is Payload.Multipart -> {
            appendLine("    files=[")
            b.parts.forEach {
                appendLine("        (${str(it.key)}, " + (if (it.isFile) "open(${str(it.value)}, \"rb\")" else "(None, ${str(it.value)})") + "),")
            }
            appendLine("    ],")
        }
    }
    appendLine(")")
    append("print(response.status_code, response.text)")
}

private fun javascript(p: Prepared): String = buildString {
    val b = p.payload
    if (b is Payload.Multipart) {
        appendLine("const form = new FormData();")
        b.parts.forEach {
            appendLine(if (it.isFile) "form.append(${str(it.key)}, fileInput.files[0]); // ${it.value.replace('\n', ' ')}"
            else "form.append(${str(it.key)}, ${str(it.value)});")
        }
        appendLine()
    }
    appendLine("const response = await fetch(${str(p.url)}, {")
    appendLine("  method: ${str(p.method)},")
    if (p.headers.isNotEmpty()) {
        appendLine("  headers: {")
        p.headers.forEach { (k, v) -> appendLine("    ${str(k)}: ${str(v)},") }
        appendLine("  },")
    }
    when (b) {
        Payload.None -> {}
        is Payload.Text -> appendLine("  body: ${str(b.text)},")
        is Payload.File -> appendLine("  body: fileInput.files[0], // ${b.path.replace('\n', ' ')}")
        is Payload.Multipart -> appendLine("  body: form,")
    }
    appendLine("});")
    append("console.log(response.status, await response.text());")
}
