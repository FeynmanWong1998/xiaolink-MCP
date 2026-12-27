package io.agentbridge.mcp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.util.Collections

class McpServerTest {

    private class Reply(
        val status: Int,
        val body: String,
        val bytes: ByteArray,
        val headers: Map<String, String>,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
        fun json(): Json = Json.parse(body)
        fun jsonObj(): Json.Obj = json() as Json.Obj
    }

    private val token = "test-token-123"
    private var port = 0
    private lateinit var server: McpServer
    private var lastArgs: Json.Obj? = null
    private var lastQuery: Map<String, String>? = null
    private val logLines: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val echoSchema: Json.Obj = Json.parse(
        """{"type":"object","properties":{"msg":{"type":"string"},"n":{"type":"number"}},"required":["msg"]}"""
    ) as Json.Obj

    @Before
    fun setUp() {
        lastArgs = null
        lastQuery = null
        logLines.clear()

        val tools = listOf(
            Tool("echo", "Echo the received arguments", echoSchema) { args ->
                lastArgs = args
                Json.of(
                    linkedMapOf(
                        "echo" to (args["msg"] ?: Json.Null),
                        "n" to (args["n"] ?: Json.Null),
                    )
                )
            },
            Tool("fail", "Always throws", Json.of(mapOf("type" to Json.Str("object")))) { _ ->
                throw IllegalStateException("boom from tool")
            },
        )
        val routes = listOf(
            Route("/files") { query ->
                lastQuery = query
                when (query["id"]) {
                    "404" -> RouteResponse(
                        status = 404,
                        contentType = "application/json",
                        body = "{\"error\":\"missing\"}".toByteArray(Charsets.UTF_8),
                    )
                    else -> RouteResponse(
                        status = 200,
                        contentType = "application/octet-stream",
                        body = "0123456789".toByteArray(Charsets.UTF_8),
                    )
                }
            }
        )

        server = McpServer(
            port = 0,
            token = { token },
            tools = tools,
            routes = routes,
            log = { line -> logLines.add(line) },
        )
        server.start()
        port = server.boundPort
        assertTrue("server must bind an ephemeral port", port > 0)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    // ------------------------------------------------------------- transport

    private fun http(
        method: String,
        path: String,
        body: String? = null,
        auth: String? = "Bearer $token",
        headers: Map<String, String> = emptyMap(),
    ): Reply {
        val conn = URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.useCaches = false
        conn.instanceFollowRedirects = false
        if (auth != null) conn.setRequestProperty("Authorization", auth)
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val map = HashMap<String, String>()
        for ((name, values) in conn.headerFields) {
            if (name == null) continue
            map[name.lowercase()] = values.joinToString(", ")
        }
        conn.disconnect()
        return Reply(status, String(bytes, Charsets.UTF_8), bytes, map)
    }

    private fun rpc(payload: String, headers: Map<String, String> = emptyMap()): Reply =
        http("POST", "/mcp", payload, headers = headers)

    private fun rpcResult(reply: Reply): Json.Obj {
        assertEquals(200, reply.status)
        val json = reply.jsonObj()
        assertEquals("2.0", json.str("jsonrpc"))
        assertNull("unexpected JSON-RPC error: ${json["error"]?.let { Json.write(it) }}", json["error"])
        return json.obj("result")!!
    }

    private fun waitForLog(predicate: (String) -> Boolean): String? {
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            val hit = synchronized(logLines) { logLines.firstOrNull(predicate) }
            if (hit != null) return hit
            Thread.sleep(10)
        }
        return null
    }

    // ---------------------------------------------------------- initialize

    @Test
    fun initializeReturnsServerInfoAndSessionHeader() {
        val reply = rpc(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"junit","version":"1.0"}}}"""
        )
        val result = rpcResult(reply)

        // JSON-RPC id is echoed byte-identically (Num.raw).
        assertEquals("1", reply.jsonObj().num("id"))
        assertTrue(reply.body.contains("\"id\":1"))

        // protocolVersion echoes what the client asked for.
        assertEquals("2025-03-26", result.str("protocolVersion"))

        // capabilities.tools.listChanged == false.
        val capabilities = result.obj("capabilities")!!
        val toolsCapability = capabilities.obj("tools")!!
        assertEquals(false, toolsCapability.bool("listChanged"))

        // serverInfo reflects constructor defaults.
        val serverInfo = result.obj("serverInfo")!!
        assertEquals("agentbridge-mcp", serverInfo.str("name"))
        assertEquals("0.1.0", serverInfo.str("version"))

        // Mcp-Session-Id is present on initialize only.
        val sessionId = reply.header("mcp-session-id")
        assertNotNull("initialize must carry Mcp-Session-Id", sessionId)
        assertTrue(sessionId!!.isNotBlank())
        assertEquals(36, sessionId.length)
        assertEquals("application/json", reply.header("content-type"))
    }

    @Test
    fun initializeDefaultsProtocolVersionAndAcceptsStatelessFollowUps() {
        val init = rpc("""{"jsonrpc":"2.0","id":"init-1","method":"initialize","params":{}}""")
        val result = rpcResult(init)
        assertEquals("2025-06-18", result.str("protocolVersion"))
        assertEquals(Json.Str("init-1"), init.jsonObj()["id"])
        val sessionId = init.header("mcp-session-id")
        assertNotNull(sessionId)

        // Follow-up requests without any Mcp-Session-Id still work (stateless tolerance).
        val list = rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        assertEquals(200, list.status)
        assertNull("Mcp-Session-Id must only be sent on initialize", list.header("mcp-session-id"))

        // And explicitly sending the session header is accepted too.
        val ping = rpc(
            """{"jsonrpc":"2.0","id":3,"method":"ping"}""",
            headers = mapOf("Mcp-Session-Id" to sessionId!!),
        )
        assertEquals(200, ping.status)
        assertEquals(0, rpcResult(ping).entries.size)
    }

    // ------------------------------------------------------------- tools

    @Test
    fun toolsListContainsRegisteredToolsAndSchema() {
        val reply = rpc("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        val result = rpcResult(reply)
        val tools = result.arr("tools")!!
        assertEquals(2, tools.items.size)

        val echo = tools.items[0] as Json.Obj
        assertEquals("echo", echo.str("name"))
        assertEquals("Echo the received arguments", echo.str("description"))
        assertEquals(echoSchema, echo["inputSchema"])

        val fail = tools.items[1] as Json.Obj
        assertEquals("fail", fail.str("name"))
        assertEquals(Json.of(mapOf("type" to Json.Str("object"))), fail["inputSchema"])
        assertNull(reply.header("mcp-session-id"))
    }

    @Test
    fun toolsCallPassesArgumentsToHandler() {
        val reply = rpc(
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"echo","arguments":{"msg":"héllo 中文","n":7}}}"""
        )
        val result = rpcResult(reply)

        assertEquals("héllo 中文", lastArgs?.str("msg"))
        assertEquals("7", lastArgs?.num("n"))
        assertEquals(2, lastArgs!!.entries.size)
        assertEquals("3", reply.jsonObj().num("id"))

        val content = result.arr("content")!!.items
        assertEquals(1, content.size)
        val first = content[0] as Json.Obj
        assertEquals("text", first.str("type"))
        val text = first.str("text")!!
        assertEquals("{\"echo\":\"héllo 中文\",\"n\":7}", text)

        assertEquals(Json.parse(text), result["structuredContent"])
        assertNull("successful tool calls must not set isError", result.bool("isError"))
    }

    @Test
    fun toolsCallWithoutArgumentsUsesEmptyObject() {
        val reply = rpc("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"echo"}}""")
        val result = rpcResult(reply)
        assertNotNull(lastArgs)
        assertEquals(0, lastArgs!!.entries.size)

        val content = result.arr("content")!!.items[0] as Json.Obj
        assertEquals("{\"echo\":null,\"n\":null}", content.str("text"))
    }

    @Test
    fun toolsCallHandlerExceptionBecomesIsErrorResult() {
        val reply = rpc(
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"fail","arguments":{}}}"""
        )
        val result = rpcResult(reply)
        assertEquals(true, result.bool("isError"))
        assertFalse(result.has("structuredContent"))

        val content = result.arr("content")!!.items[0] as Json.Obj
        assertEquals("text", content.str("type"))
        assertTrue(content.str("text")!!.contains("boom from tool"))
    }

    @Test
    fun toolsCallUnknownToolReturnsInvalidParams() {
        val reply = rpc(
            """{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"nope","arguments":{}}}"""
        )
        assertEquals(200, reply.status)
        val json = reply.jsonObj()
        assertNull(json["result"])
        assertEquals("6", json.num("id"))
        val error = json.obj("error")!!
        assertEquals("-32602", error.num("code"))
        assertTrue(error.str("message")!!.contains("nope"))
    }

    // ------------------------------------------------------------- errors

    @Test
    fun authRejectsMissingAndWrongToken() {
        val body = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""

        val missing = http("POST", "/mcp", body, auth = null)
        assertEquals(401, missing.status)

        val wrong = http("POST", "/mcp", body, auth = "Bearer wrong-token")
        assertEquals(401, wrong.status)

        val wrongScheme = http("POST", "/mcp", body, auth = token)
        assertEquals(401, wrongScheme.status)

        val prefixOnly = http("POST", "/mcp", body, auth = "Bearer $token extra")
        assertEquals(401, prefixOnly.status)

        // Routes require the same token.
        val routeMissing = http("GET", "/files?id=1", auth = null)
        assertEquals(401, routeMissing.status)
        val routeWrong = http("GET", "/files?id=1", auth = "Bearer nope")
        assertEquals(401, routeWrong.status)
        assertNull("unauthorized requests must not reach the route handler", lastQuery)

        val ok = http("POST", "/mcp", body, auth = "Bearer $token")
        assertEquals(200, ok.status)
    }

    @Test
    fun blankTokenRefusesEverything() {
        val other = McpServer(
            port = 0,
            token = { "   " },
            tools = emptyList(),
        )
        other.start()
        try {
            val payload = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
            fun call(auth: String?): Int {
                val conn = URI("http://127.0.0.1:${other.boundPort}/mcp").toURL().openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 5_000
                conn.readTimeout = 5_000
                conn.doOutput = true
                if (auth != null) conn.setRequestProperty("Authorization", auth)
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val status = conn.responseCode
                conn.disconnect()
                return status
            }
            assertEquals(401, call(null))
            assertEquals(401, call("Bearer anything"))
            assertEquals(401, call("Bearer "))
        } finally {
            other.stop()
        }
    }

    @Test
    fun unknownPathReturns404() {
        assertEquals(404, http("GET", "/nope").status)
        assertEquals(404, http("POST", "/nope", "{}").status)
        // /files-something is not under the /files prefix... unless prefix matching applies;
        // /other is definitively unmatched.
        assertEquals(404, http("GET", "/other/files").status)
    }

    @Test
    fun getMcpReturns405() {
        val reply = http("GET", "/mcp")
        assertEquals(405, reply.status)
    }

    @Test
    fun notificationsReturn202WithEmptyBody() {
        val reply = rpc("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertEquals(202, reply.status)
        assertEquals(0, reply.bytes.size)
        assertEquals("0", reply.header("content-length"))

        val cancelled = rpc("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":1}}""")
        assertEquals(202, cancelled.status)
        assertEquals(0, cancelled.bytes.size)
    }

    @Test
    fun unknownMethodReturns32601() {
        val reply = rpc("""{"jsonrpc":"2.0","id":9,"method":"resources/list"}""")
        assertEquals(200, reply.status)
        val json = reply.jsonObj()
        assertNull(json["result"])
        assertEquals("9", json.num("id"))
        val error = json.obj("error")!!
        assertEquals("-32601", error.num("code"))
        assertTrue(error.str("message")!!.contains("resources/list"))
    }

    @Test
    fun malformedBodyReturns32700WithNullId() {
        val reply = rpc("""{"jsonrpc":"2.0","id":1,"method":""")
        assertEquals(200, reply.status)
        val json = reply.jsonObj()
        assertEquals("2.0", json.str("jsonrpc"))
        assertTrue(json.has("id"))
        assertEquals(Json.Null, json["id"])
        val error = json.obj("error")!!
        assertEquals("-32700", error.num("code"))

        val notObject = rpc("""[1,2,3]""")
        val json2 = notObject.jsonObj()
        assertEquals("-32600", json2.obj("error")!!.num("code"))
        assertEquals(Json.Null, json2["id"])

        val missingMethod = rpc("""{"jsonrpc":"2.0","id":10}""")
        assertEquals("-32600", missingMethod.jsonObj().obj("error")!!.num("code"))
        assertEquals("10", missingMethod.jsonObj().num("id"))
    }

    // ------------------------------------------------------------- routes

    @Test
    fun routeQueryIsDecodedAndServed() {
        val reply = http("GET", "/files?id=42")
        assertEquals(200, reply.status)
        assertEquals("application/octet-stream", reply.header("content-type"))
        assertEquals("10", reply.header("content-length"))
        assertEquals("0123456789", reply.body)
        assertEquals(mapOf("id" to "42"), lastQuery)
        assertNull(reply.header("content-range"))
        assertNull(reply.header("mcp-session-id"))

        val decoded = http("GET", "/files?id=a%20b&name=%E4%B8%AD%E6%96%87")
        assertEquals(200, decoded.status)
        assertEquals("a b", lastQuery?.get("id"))
        assertEquals("中文", lastQuery?.get("name"))

        val missing = http("GET", "/files?id=404")
        assertEquals(404, missing.status)
        assertEquals("{\"error\":\"missing\"}", missing.body)
    }

    @Test
    fun routeRangeReturns206WithSlice() {
        val reply = http("GET", "/files?id=42", headers = mapOf("Range" to "bytes=2-5"))
        assertEquals(206, reply.status)
        assertEquals("bytes 2-5/10", reply.header("content-range"))
        assertEquals("4", reply.header("content-length"))
        assertEquals("application/octet-stream", reply.header("content-type"))
        assertEquals("2345", reply.body)
        assertEquals("2345", String(reply.bytes, Charsets.UTF_8))
        assertEquals(mapOf("id" to "42"), lastQuery)
    }

    @Test
    fun routeRangeOpenEndedAndClamped() {
        val open = http("GET", "/files", headers = mapOf("Range" to "bytes=7-"))
        assertEquals(206, open.status)
        assertEquals("bytes 7-9/10", open.header("content-range"))
        assertEquals("789", open.body)

        val clamped = http("GET", "/files", headers = mapOf("Range" to "bytes=5-999"))
        assertEquals(206, clamped.status)
        assertEquals("bytes 5-9/10", clamped.header("content-range"))
        assertEquals("56789", clamped.body)

        val suffix = http("GET", "/files", headers = mapOf("Range" to "bytes=-3"))
        assertEquals(206, suffix.status)
        assertEquals("bytes 7-9/10", suffix.header("content-range"))
        assertEquals("789", suffix.body)

        // An unsatisfiable/invalid range falls back to the full body.
        val invalid = http("GET", "/files", headers = mapOf("Range" to "bytes=99-100"))
        assertEquals(200, invalid.status)
        assertEquals("0123456789", invalid.body)
    }

    @Test
    fun routeOnlyAcceptsGet() {
        val reply = http("POST", "/files", "{}")
        assertEquals(405, reply.status)
        assertNull(lastQuery)
    }

    @Test
    fun requestIsLoggedWithMethodPathStatusAndMillis() {
        val reply = rpc("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        assertEquals(200, reply.status)
        val line = waitForLog { it.startsWith("POST /mcp 200 ") && it.endsWith("ms") }
        assertNotNull("expected a 'POST /mcp 200 <n>ms' log line, got $logLines", line)
        assertTrue(Regex("""^POST /mcp 200 \d+ms$""").matches(line!!))

        val missing = http("GET", "/nope")
        assertEquals(404, missing.status)
        val missLine = waitForLog { it.startsWith("GET /nope 404 ") }
        assertNotNull("expected a 'GET /nope 404 <n>ms' log line, got $logLines", missLine)
    }

    @Test
    fun concurrentRequestsAreAllServed() {
        val threads = 6
        val errors = Collections.synchronizedList(mutableListOf<String>())
        val workers = (1..threads).map { i ->
            Thread {
                try {
                    repeat(3) { j ->
                        val reply = rpc("""{"jsonrpc":"2.0","id":${i * 100 + j},"method":"ping"}""")
                        if (reply.status != 200) errors.add("bad status ${reply.status}")
                    }
                } catch (e: Exception) {
                    errors.add("${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
        workers.forEach { it.start() }
        workers.forEach { it.join(15_000) }
        assertTrue("concurrent requests failed: $errors", errors.isEmpty())
    }
}
