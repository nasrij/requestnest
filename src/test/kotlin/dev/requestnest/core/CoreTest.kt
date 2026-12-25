package dev.requestnest.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream

class CoreTest {
    private lateinit var server: HttpServer
    private lateinit var other: HttpServer
    private val engine = Engine()
    private val base get() = "http://localhost:${server.address.port}"

    private fun HttpExchange.reply(code: Int, body: ByteArray, vararg headers: Pair<String, String>) {
        headers.forEach { (k, v) -> responseHeaders.add(k, v) }
        sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) responseBody.write(body)
        close()
    }

    /** Answers with what was received, one item per line. */
    private fun HttpExchange.echo() {
        val body = String(requestBody.readAllBytes())
        val h = requestHeaders.entries.sortedBy { it.key }.joinToString("\n") { "${it.key.lowercase()}: ${it.value.joinToString()}" }
        reply(200, "$requestMethod $requestURI\n$h\n\n$body".toByteArray(), "Content-Type" to "text/plain")
    }

    @Before fun start() {
        fun make() = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply { executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } } }
        server = make()
        other = make()
        for (s in listOf(server, other)) s.createContext("/echo") { it.echo() }
        server.createContext("/json") { it.reply(201, """{"token":"abc","items":[{"id":7},{"id":8}],"n":1.50}""".toByteArray(), "Content-Type" to "application/json", "X-Trace" to "t1") }
        server.createContext("/gzip") {
            val b = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { g -> g.write("héllo".toByteArray()) } }
            it.reply(200, b.toByteArray(), "Content-Encoding" to "gzip", "Content-Type" to "text/plain; charset=utf-8")
        }
        server.createContext("/to-same") { it.reply(302, ByteArray(0), "Location" to "/echo?x=1") }
        server.createContext("/to-307") { it.reply(307, ByteArray(0), "Location" to "/echo") }
        server.createContext("/to-other") { it.reply(302, ByteArray(0), "Location" to "http://localhost:${other.address.port}/echo") }
        server.createContext("/loop") { it.reply(302, ByteArray(0), "Location" to "/loop") }
        server.createContext("/set-cookie") { it.reply(204, ByteArray(0), "Set-Cookie" to "sid=42; Path=/") }
        server.createContext("/slow") { Thread.sleep(5000); it.reply(200, "late".toByteArray()) }
        server.start()
        other.start()
    }

    @After fun stop() { server.stop(0); other.stop(0) }

    private fun send(spec: RequestSpec, auth: Auth = spec.auth, vars: Map<String, String> = emptyMap()) =
        engine.send(RequestBuilder.prepare(spec, auth, Resolver(listOf(vars))), spec)

    // variables and URLs

    @Test fun `variables nest, prefer the first scope and report unknown names`() {
        val r = Resolver(listOf(mapOf("host" to "{{sub}}.test", "a" to "1"), mapOf("sub" to "api", "a" to "2")))
        assertEquals("api.test/1/{{nope}}", r.resolve("{{host}}/{{ a }}/{{nope}}"))
        assertEquals(setOf("nope"), r.unresolved)
        Resolver(listOf(mapOf("x" to "{{x}}"))).resolve("{{x}}") // must end
        assertEquals(36, r.resolve("{{\$guid}}").length)
    }

    @Test fun `query text and rows stay in sync`() {
        val old = listOf(Field(key = "a", value = "1", description = "first"), Field(enabled = false, key = "off", value = "x"))
        val synced = Urls.syncParams("{{base}}/p?a=2&b={{v}}", old)
        assertEquals(listOf("a=2", "b={{v}}", "off=x"), synced.map { "${it.key}=${it.value}" })
        assertEquals("first", synced[0].description)
        assertEquals("{{base}}/p?a=2&b={{v}}#frag", Urls.withQuery("{{base}}/p?old=1#frag", synced))
        assertEquals("/p?q=a%26b", Urls.withQuery("/p", listOf(Field(key = "q", value = "a&b"))))
    }

    @Test fun `path variables ignore ports and are encoded`() {
        assertEquals(listOf("id", "post"), Urls.pathVarNames("http://localhost:8080/users/:id/posts/:post?x=:no"))
        assertEquals(listOf("id"), Urls.pathVarNames("{{base}}/users/:id"))
        assertEquals("http://h:80/u/a%2Fb", Urls.fillPathVars("http://h:80/u/:id", listOf(Field(key = "id", value = "a/b"))) { it })
    }

    @Test fun `normalize encodes once and adds a scheme`() {
        assertEquals("http://localhost:80/a%20b?q=%C3%A9%20x&k[]=1", Urls.normalize("localhost:80/a%20b?q=é x&k[]=1"))
        assertEquals("https://h/%F0%9F%98%80", Urls.normalize("https://h/😀"))
        assertEquals("http://h?u=http://z", Urls.normalize("h?u=http://z"))
    }

    // sending

    @Test fun `sends method, query, headers and JSON`() {
        val t = send(RequestSpec("PATCH", "$base/echo?q={{q}}", headers = mutableListOf(Field(key = "X-A", value = "{{q}}"), Field(false, "X-Off", "1")),
            body = Body(BodyMode.JSON, "{\"v\":\"{{q}}\"}")), vars = mapOf("q" to "a b")).text
        assertTrue(t, t.startsWith("PATCH /echo?q=a%20b"))
        assertTrue("x-a: a b" in t && "x-off" !in t && "content-type: application/json" in t && t.endsWith("{\"v\":\"a b\"}"))
    }

    @Test fun `auth kinds`() {
        val s = RequestSpec(url = "$base/echo?a=1#f")
        assertTrue("authorization: Bearer tok" in send(s, Auth(AuthType.BEARER, token = "{{t}}"), mapOf("t" to "tok")).text)
        assertTrue("authorization: Basic dTpw" in send(s, Auth(AuthType.BASIC, username = "u", password = "p")).text)
        assertTrue("/echo?a=1&key=v%261\n" in send(s, Auth(AuthType.API_KEY, keyName = "key", keyValue = "v&1", keyInQuery = true)).text)
        assertTrue("x-key: v" in send(s, Auth(AuthType.API_KEY, keyName = "X-Key", keyValue = "v")).text)
    }

    @Test fun `form, multipart, graphql and file bodies`() {
        assertTrue(send(RequestSpec("POST", "$base/echo", body = Body(BodyMode.FORM, form = mutableListOf(Field(key = "a b", value = "1&2"))))).text.endsWith("a+b=1%262"))
        val f = Files.createTempFile("up", ".txt").also { Files.writeString(it, "FILE!") }
        val m = send(RequestSpec("POST", "$base/echo", body = Body(BodyMode.MULTIPART, multipart = mutableListOf(
            Field(key = "t", value = "v"), Field(key = "f", value = f.toString(), isFile = true))))).text
        val boundary = Regex("boundary=(\\S+)").find(m)!!.groupValues[1]
        assertTrue(m, m.contains("--$boundary\r\nContent-Disposition: form-data; name=\"t\"\r\n\r\nv\r\n") && m.endsWith("FILE!\r\n--$boundary--\r\n"))
        assertTrue(send(RequestSpec("POST", "$base/echo", body = Body(BodyMode.FILE, filePath = f.toString()))).text.endsWith("FILE!"))
        val g = Body(BodyMode.GRAPHQL, graphqlQuery = "{ me }", graphqlVariables = "{\"a\":null}")
        assertTrue(send(RequestSpec("POST", "$base/echo", body = g)).text.endsWith("""{"query":"{ me }","variables":{"a":null}}"""))
    }

    @Test fun `gzip is decoded`() = assertEquals("héllo", send(RequestSpec(url = "$base/gzip")).text)

    @Test fun `redirects change POST to GET, and 307 keeps the body`() {
        val post = RequestSpec("POST", "$base/to-same", body = Body(BodyMode.JSON, "{}"))
        send(post).let { assertTrue(it.text.startsWith("GET /echo?x=1")); assertEquals(1, it.redirects.size) }
        assertTrue(send(post.copy(url = "$base/to-307")).text.let { it.startsWith("POST") && it.endsWith("{}") })
        assertEquals(302, send(post.copy(followRedirects = false)).status)
        assertThrows(java.io.IOException::class.java) { send(RequestSpec(url = "$base/loop")) }
    }

    @Test fun `credentials do not follow a redirect to another site`() {
        val bearer = Auth(AuthType.BEARER, token = "secret")
        assertTrue("secret" in send(RequestSpec(url = "$base/to-same"), bearer).text)
        assertFalse("secret" in send(RequestSpec(url = "$base/to-other"), bearer).text)
        assertFalse("secret" in send(RequestSpec(url = "$base/to-other"), Auth(AuthType.API_KEY, keyName = "X-K", keyValue = "secret")).text)
    }

    @Test fun `cookies are kept between requests`() {
        send(RequestSpec(url = "$base/set-cookie"))
        assertTrue("sid=42" in send(RequestSpec(url = "$base/echo")).text)
    }

    @Test fun `restricted headers warn, bad input is explained`() {
        val r = send(RequestSpec(url = "$base/echo", headers = mutableListOf(Field(key = "Host", value = "x"))))
        assertTrue(r.warnings.single().contains("Host"))
        assertThrows(IllegalArgumentException::class.java) { send(RequestSpec(url = "")) }
        assertThrows(IllegalArgumentException::class.java) { send(RequestSpec(url = "{{base}}/x")) }
        assertThrows(IllegalArgumentException::class.java) { send(RequestSpec(url = "ftp://h/x")) }
        val refused = assertThrows(java.io.IOException::class.java) { send(RequestSpec(url = "http://localhost:1/")) }
        assertEquals("Could not connect. Is the server running?", Engine.describe(refused))
    }

    @Test fun `timeout and cancel`() {
        assertThrows(java.net.http.HttpTimeoutException::class.java) { send(RequestSpec(url = "$base/slow", timeoutSeconds = 1)) }
        val result = CompletableFuture<Throwable?>()
        val t = Thread { result.complete(runCatching { send(RequestSpec(url = "$base/slow")) }.exceptionOrNull()) }.apply { start() }
        Thread.sleep(300)
        val at = System.nanoTime()
        t.interrupt()
        assertTrue(result.get() is InterruptedException)
        assertTrue((System.nanoTime() - at) / 1_000_000 < 2000)
    }

    // checks

    @Test fun `checks and captures`() {
        val res = send(RequestSpec(url = "$base/json"))
        val checks = listOf(
            Check(expected = "201"), Check(source = Source.JSON, path = "$.items[-1].id", expected = "8"), Check(source = Source.JSON, path = "n", expected = "1.5"),
            Check(source = Source.JSON, path = "$.items.length()", op = Op.GREATER, expected = "1"), Check(source = Source.HEADER, path = "x-trace", op = Op.EXISTS),
            Check(source = Source.TIME, op = Op.LESS, expected = "5000"), Check(source = Source.BODY, op = Op.MATCHES, expected = "tok.n"),
            Check(source = Source.JSON, path = "$.missing", op = Op.EXISTS), Check(source = Source.JSON, path = "$.[", op = Op.EXISTS), Check(source = Source.BODY, op = Op.MATCHES, expected = "("),
        )
        assertEquals(List(7) { true } + List(3) { false }, Checks.run(checks, res, Resolver(emptyList())).map { it.passed })
        val (vars, problems) = Checks.capture(listOf(Capture(path = "$.token", variable = "t"), Capture(path = "$.zip", variable = "z")), res)
        assertEquals(mapOf("t" to "abc"), vars)
        assertEquals(1, problems.size)
    }

    @Test fun `pretty JSON keeps the content`() {
        val src = """{"a":[1.0,2],"b":{},"c":"x\"{,}","a":1e400,"d":[ ]}"""
        val p = Json.pretty(src)
        assertEquals(src.replace(" ", ""), p.replace(Regex("[ \n]"), ""))
        assertTrue(p.startsWith("{\n  \"a\": [\n    1.0,\n    2\n  ],"))
        assertEquals("\"open", Json.pretty("\"open"))
    }

    // curl

    @Test fun `curl from browser developer tools`() {
        val s = Curl.parse("curl 'https://api.test/v1/users?page=2' \\\n  -H 'content-type: application/json' \\\n  -H 'x-a: it'\\''s' \\\n --data-raw $'{\"n\":\"a\\u0041\\'\"}' --compressed -k")
        assertEquals("POST https://api.test/v1/users?page=2", "${s.method} ${s.url}")
        assertEquals("it's", s.headers.single().value)
        assertEquals("{\"n\":\"aA'\"}", s.body.text)
        assertEquals(BodyMode.JSON, s.body.mode)
        assertFalse(s.verifySsl)
        assertEquals("2", s.params.single().value)
    }

    @Test fun `curl options`() {
        val s = Curl.parse("curl -sSLXPUT -u me:pa:ss -d a=1 -d 'b=x%20y' --url=http://h/x -o out.txt")
        assertEquals(listOf("PUT", "http://h/x", "me", "pa:ss"), listOf(s.method, s.url, s.auth.username, s.auth.password))
        assertEquals("x y", s.body.form[1].value)
        assertEquals("http://h/?q=a", Curl.parse("curl -G http://h/ -d q=a").url)
        assertTrue(Curl.parse("curl http://h -F 'f=@/tmp/a.png;type=image/png' -F x=1").body.multipart[0].isFile)
        assertThrows(IllegalArgumentException::class.java) { Curl.parse("curl -H") }
        assertThrows(IllegalArgumentException::class.java) { Curl.parse("wget http://h") }
    }

    @Test fun `generated curl can be read back`() {
        val s = RequestSpec("POST", "http://h/a", headers = mutableListOf(Field(key = "X", value = "it's")), body = Body(BodyMode.TEXT, "l1\nl'2 \$x"))
        val back = Curl.parse(Snippet.CURL.render(RequestBuilder.prepare(s, Auth(), Resolver(emptyList()))))
        assertEquals(s.body.text, back.body.text)
        assertEquals("it's", back.headers.first().value)
        assertTrue("\\\$x" in Snippet.KOTLIN.render(RequestBuilder.prepare(s, Auth(), Resolver(emptyList()))))
    }

    // Postman files

    private val sample = """
    {"info":{"name":"Shop","description":{"content":"docs"},"schema":"https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},
     "auth":{"type":"bearer","bearer":[{"key":"token","value":"{{tok}}","type":"string"}]},
     "variable":[{"key":"base","value":"http://h"}],
     "item":[{"name":"Users","item":[
        {"name":"Get","event":[{"listen":"test","script":{"exec":["pm.test('x')"]}}],
         "request":{"method":"GET","header":[{"key":"A","value":"1","disabled":true}],
          "url":{"raw":"{{base}}/u/:id?q=1","host":["{{base}}"],"path":["u",":id"],"query":[{"key":"q","value":"1"},{"key":"z","value":"2","disabled":true}],"variable":[{"key":"id","value":"5"}]}}},
        {"name":"Make","request":{"method":"POST","auth":{"type":"noauth"},"header":[],"url":"{{base}}/u","body":{"mode":"raw","raw":"{}","options":{"raw":{"language":"json"}}}}}]},
      {"name":"Up","request":{"method":"POST","auth":{"type":"oauth2"},"url":{"protocol":"https","host":["a","b"],"port":"8443","path":["x"],"query":[{"key":"k","value":null}]},
        "body":{"mode":"formdata","formdata":[{"key":"f","type":"file","src":["/a/b"]}]}}}]}"""

    @Test fun `reads a Postman collection`() {
        val c = PostmanFormat.import(sample) as PostmanFormat.Imported.Collection
        assertEquals("{{tok}}", c.node.auth.token)
        val get = c.node.children[0].children[0].request!!
        assertEquals(listOf(true, false), get.params.map { it.enabled })
        assertEquals("5", get.pathVars.single().value)
        assertEquals(AuthType.INHERIT, get.auth.type)
        assertEquals(AuthType.NONE, c.node.children[0].children[1].request!!.auth.type)
        val up = c.node.children[1].request!!
        assertEquals("https://a.b:8443/x?k", up.url)
        assertTrue(up.body.multipart[0].isFile)
        assertEquals(2, c.notes.size)
    }

    @Test fun `exports and reads back without loss`() {
        val c = (PostmanFormat.import(sample) as PostmanFormat.Imported.Collection).node
        c.children[0].children[1].request!!.apply { checks += Check(expected = "201"); captures += Capture(path = "$.id", variable = "uid") }
        val text = PostmanFormat.export(c)
        assertTrue("pm.environment.set" in text)
        val back = (PostmanFormat.import(text) as PostmanFormat.Imported.Collection).node
        fun strip(n: Node): Any = listOf(n.name, n.description, n.request, n.auth, n.variables.map { it.key to it.value }, n.postmanEvents, n.children.map(::strip))
        assertEquals(strip(c), strip(back))
    }

    @Test fun `environments round trip without secrets`() {
        val e = Environment(name = "Dev", variables = mutableListOf(Variable(key = "a", value = "1"), Variable(key = "s", value = "hidden", secret = true)))
        val text = PostmanFormat.export(e)
        assertFalse("hidden" in text)
        assertTrue((PostmanFormat.import(text) as PostmanFormat.Imported.Env).environment.variables[1].secret)
        assertThrows(IllegalArgumentException::class.java) { PostmanFormat.import("[]") }
        assertThrows(IllegalArgumentException::class.java) { PostmanFormat.import("{\"a\":1}") }
        assertNull(JsonPath.find(JsonPath.parse("{}")!!, "$.a.b"))
    }

    // files

    @Test fun `never overwrites a file that something else changed`() {
        val path = Files.createTempDirectory("sync").resolve("sub/a.json")
        val f = SyncedFile(path)
        assertNull(f.read())
        assertTrue(f.write("one\n"))
        assertFalse(f.changedOutside())
        Files.writeString(path, "theirs\n")
        assertFalse(f.write("two\n"))
        assertEquals("theirs\n", f.read())
        assertTrue(f.write("two\n"))
        Files.writeString(path, "two\r\n")
        assertFalse(f.changedOutside())
        Files.delete(path)
        assertTrue(f.changedOutside())
        assertFalse(f.write("three\n"))
    }

    @Test fun `takes over data of the old plugin name once`() {
        val root = Files.createTempDirectory("legacy")
        val old = Files.createDirectory(root.resolve(".dispatch"))
        val new = root.resolve(".requestnest")
        LegacyData.copy(old, new)
        assertFalse(Files.exists(new))
        Files.writeString(old.resolve("collections.json"), "{\"name\":\"Dispatch\"}")
        Files.writeString(old.resolve(".gitignore"), "# Dispatch: x\n*\n")
        LegacyData.copy(old, new)
        assertEquals("{\"name\":\"Dispatch\"}", Files.readString(new.resolve("collections.json")))
        assertEquals("# RequestNest: x\n*\n", Files.readString(new.resolve(".gitignore")))
        Files.writeString(new.resolve("collections.json"), "newer")
        LegacyData.copy(old, new)
        assertEquals("newer", Files.readString(new.resolve("collections.json")))
        assertTrue(Files.exists(old.resolve("collections.json")))
    }

    @Test fun `reads checks exported under the old plugin name`() {
        val text = """{"info":{"name":"X"},"item":[{"name":"A","request":{"method":"GET","url":"http://h"},
            "event":[{"listen":"test","script":{"exec":["// Generated by Dispatch from its checks","x"]}}],
            "_dispatch":{"checks":[{"enabled":true,"source":"STATUS","path":"","op":"EQUALS","expected":"200"}]}}]}"""
        val r = (PostmanFormat.import(text) as PostmanFormat.Imported.Collection).node.children[0].request!!
        assertEquals("200", r.checks.single().expected)
        assertNull(r.postmanEvents)
    }
}
