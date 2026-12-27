package io.agentbridge.mcp

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tool exposed over MCP (`tools/list` / `tools/call`). [handler] runs on the
 * server's HTTP worker thread and may block on IO.
 */
class Tool(
    val name: String,
    val description: String,
    val inputSchema: Json.Obj,
    val handler: (Json.Obj) -> Json,
)

/** A plain HTTP response produced by a [Route]. */
class RouteResponse(
    val status: Int = 200,
    val contentType: String = "application/octet-stream",
    val body: ByteArray,
)

/** A GET route, matched by path prefix (query string is parsed and decoded). */
class Route(
    val path: String,
    val handler: (query: Map<String, String>) -> RouteResponse,
)

/**
 * Tiny dependency-free HTTP/1.1 server: JSON-RPC 2.0 over `POST /mcp`, plus
 * optional GET [routes] (e.g. file download with single-range support).
 * Every request must carry an `Authorization: Bearer <token>` header.
 */
class McpServer(
    private val port: Int,               // 0=临时端口，用 boundPort 取
    private val token: () -> String,     // 每请求求值；空白=拒绝一切
    private val tools: List<Tool>,
    private val routes: List<Route> = emptyList(),
    private val serverName: String = "agentbridge-mcp",
    private val serverVersion: String = "0.1.0",
    private val log: (String) -> Unit = {},
) {
    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var actualPort: Int = -1

    val boundPort: Int get() = actualPort

    fun start() {
        if (running) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        serverSocket = socket
        actualPort = socket.localPort
        running = true
        val counter = AtomicInteger(0)
        executor = Executors.newFixedThreadPool(HTTP_POOL_SIZE) { r ->
            Thread(r, "mcp-http-${counter.incrementAndGet()}").apply { isDaemon = true }
        }
        acceptThread = Thread({ acceptLoop(socket) }, "mcp-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor?.shutdownNow() }
        executor = null
        acceptThread?.let { t ->
            runCatching { t.join(1000) }
        }
        acceptThread = null
    }

    // ---------------------------------------------------------------- accept

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: SocketException) {
                if (running) log("accept failed: ${e.message}")
                break
            } catch (e: IOException) {
                if (running) log("accept failed: ${e.message}")
                continue
            }
            val pool = executor
            if (pool == null || pool.isShutdown) {
                runCatching { client.close() }
                continue
            }
            try {
                pool.execute { handleConnection(client) }
            } catch (e: Exception) {
                runCatching { client.close() }
            }
        }
    }

    // -------------------------------------------------------------- connection

    private fun handleConnection(client: Socket) {
        val started = System.nanoTime()
        var method = "-"
        var path = "-"
        var status = 0
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            client.tcpNoDelay = true
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())

            val requestLine = readLine(input)
            if (requestLine.isNullOrEmpty()) {
                status = 400
                return
            }
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                status = 400
                respond(output, 400, "text/plain", "Bad Request".toByteArray(StandardCharsets.UTF_8))
                return
            }
            method = parts[0].uppercase()
            val target = parts[1]
            path = target.substringBefore('?')

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val name = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                val existing = headers[name]
                headers[name] = if (existing == null) value else "$existing, $value"
                if (headers.size > MAX_HEADERS) {
                    status = 400
                    respond(output, 400, "text/plain", "Too many headers".toByteArray(StandardCharsets.UTF_8))
                    return
                }
            }

            // Honour Expect: 100-continue so clients do not stall before the body.
            if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            }

            val contentLength = headers["content-length"]?.let { it.trim().toLongOrNull() }
            if (contentLength != null && contentLength < 0) {
                status = 400
                respond(output, 400, "application/json", errorBody("bad content-length"))
                return
            }
            if (contentLength != null && contentLength > MAX_BODY_BYTES) {
                status = 413
                respond(output, 413, "application/json", errorBody("request body too large"))
                return
            }
            val body = if (contentLength == null || contentLength == 0L) {
                ByteArray(0)
            } else {
                if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                    status = 400
                    respond(output, 400, "application/json", errorBody("chunked body unsupported"))
                    return
                }
                readBody(input, contentLength.toInt())
            }

            val response = dispatch(method, target, path, headers, body)
            status = response.status
            respond(output, response.status, response.contentType, response.body, response.headers)
        } catch (e: SocketTimeoutException) {
            status = 408
            log("timeout: ${e.message}")
        } catch (e: IOException) {
            if (status == 0) status = 500
            runCatching { log("io error: ${e.message}") }
        } catch (e: Exception) {
            status = 500
            runCatching {
                val output = BufferedOutputStream(client.getOutputStream())
                respond(output, 500, "application/json", errorBody("internal error: ${e.message}"))
            }
        } finally {
            runCatching { client.close() }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            runCatching { log("$method $path $status ${elapsedMs}ms") }
        }
    }

    private fun readBody(input: InputStream, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length)
        val buf = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read < 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun readLine(input: InputStream, max: Int = MAX_LINE_LENGTH): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            if (sb.length >= max) throw IOException("request line too long")
            sb.append(b.toChar())
        }
    }

    // --------------------------------------------------------------- dispatch

    private class HttpResult(
        val status: Int,
        val contentType: String?,
        val body: ByteArray,
        val headers: Map<String, String> = emptyMap(),
    )

    private fun dispatch(
        method: String,
        target: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray,
    ): HttpResult {
        if (path == "/mcp") {
            if (!authorized(headers)) return unauthorized()
            return when (method) {
                "POST" -> handleRpc(body)
                "GET", "HEAD" -> HttpResult(
                    status = 405,
                    contentType = "application/json",
                    body = errorBody("SSE is not supported; use POST /mcp"),
                    headers = mapOf("Allow" to "POST"),
                )
                else -> HttpResult(
                    status = 405,
                    contentType = "application/json",
                    body = errorBody("method not allowed"),
                    headers = mapOf("Allow" to "POST"),
                )
            }
        }

        val route = routes
            .filter { path.startsWith(it.path) }
            .maxByOrNull { it.path.length }
            ?: return HttpResult(404, "application/json", errorBody("not found"))

        if (!authorized(headers)) return unauthorized()
        if (method != "GET") {
            return HttpResult(
                status = 405,
                contentType = "application/json",
                body = errorBody("method not allowed"),
                headers = mapOf("Allow" to "GET"),
            )
        }

        val query = parseQuery(target.substringAfter('?', ""))
        val routed = try {
            route.handler(query)
        } catch (e: Exception) {
            return HttpResult(500, "application/json", errorBody("route failed: ${e.message}"))
        }
        val total = routed.body.size
        val rangeHeader = headers["range"]
        if (rangeHeader != null && routed.status == 200 && total > 0) {
            val range = parseRange(rangeHeader, total)
            if (range != null) {
                val slice = routed.body.copyOfRange(range.first, range.second + 1)
                return HttpResult(
                    status = 206,
                    contentType = routed.contentType,
                    body = slice,
                    headers = mapOf("Content-Range" to "bytes ${range.first}-${range.second}/$total"),
                )
            }
        }
        return HttpResult(routed.status, routed.contentType, routed.body)
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val expected = token()
        if (expected.isBlank()) return false
        val provided = headers["authorization"] ?: return false
        return provided == "Bearer $expected"
    }

    private fun unauthorized(): HttpResult =
        HttpResult(401, "application/json", errorBody("unauthorized"))

    private fun errorBody(message: String): ByteArray =
        "{\"error\":${Json.write(Json.Str(message))}}".toByteArray(StandardCharsets.UTF_8)

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val key = decode(pair.substringBefore('='))
            val value = decode(pair.substringAfter('=', ""))
            out[key] = value
        }
        return out
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrNull() ?: s

    /** Parses a single `bytes=a-b` / `bytes=a-` range; null when unusable. */
    private fun parseRange(header: String, total: Int): Pair<Int, Int>? {
        val spec = header.trim()
        if (!spec.startsWith("bytes=")) return null
        val value = spec.removePrefix("bytes=").trim()
        if (value.contains(',')) return null // single range only
        val dash = value.indexOf('-')
        if (dash < 0) return null
        val first = value.substring(0, dash).trim()
        val last = value.substring(dash + 1).trim()
        return try {
            if (first.isEmpty()) {
                // Suffix form (bytes=-N): last N bytes.
                val n = last.toInt()
                if (n <= 0) null else maxOf(0, total - n) to (total - 1)
            } else {
                val start = first.toInt()
                val end = if (last.isEmpty()) total - 1 else minOf(last.toInt(), total - 1)
                if (start < 0 || start >= total || end < start) null else start to end
            }
        } catch (e: NumberFormatException) {
            null
        }
    }

    // -------------------------------------------------------------- JSON-RPC

    private fun handleRpc(body: ByteArray): HttpResult {
        val text = String(body, StandardCharsets.UTF_8)
        val parsed: Json = try {
            Json.parse(text)
        } catch (e: Json.JsonException) {
            return jsonResponse(rpcError(null, -32700, "Parse error: ${e.message}"))
        }
        val request = parsed as? Json.Obj
            ?: return jsonResponse(rpcError(null, -32600, "Invalid Request: body must be a JSON object"))

        val id: Json? = request["id"]
        val hasId = request.entries.containsKey("id")
        val method = request.str("method")

        // Notifications (no id) always get an empty 202, per Streamable HTTP transport.
        if (!hasId) {
            return HttpResult(202, null, ByteArray(0))
        }
        if (method == null) {
            return jsonResponse(rpcError(id, -32600, "Invalid Request: missing method"))
        }

        return when (method) {
            "initialize" -> {
                val params = request.obj("params")
                val protocolVersion = params?.str("protocolVersion")?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_PROTOCOL_VERSION
                val result = obj(
                    "protocolVersion" to Json.Str(protocolVersion),
                    "capabilities" to obj(
                        "tools" to obj("listChanged" to Json.Bool(false)),
                    ),
                    "serverInfo" to obj(
                        "name" to Json.Str(serverName),
                        "version" to Json.Str(serverVersion),
                    ),
                )
                jsonResponse(
                    rpcResult(id, result),
                    headers = mapOf("Mcp-Session-Id" to UUID.randomUUID().toString()),
                )
            }

            "ping" -> jsonResponse(rpcResult(id, Json.Obj()))

            "tools/list" -> {
                val list = Json.Arr(tools.mapTo(mutableListOf<Json>()) { t ->
                    obj(
                        "name" to Json.Str(t.name),
                        "description" to Json.Str(t.description),
                        "inputSchema" to t.inputSchema,
                    )
                })
                jsonResponse(rpcResult(id, obj("tools" to list)))
            }

            "tools/call" -> {
                val params = request.obj("params")
                val name = params?.str("name")
                val arguments = params?.obj("arguments") ?: Json.Obj()
                val tool = if (name == null) null else tools.firstOrNull { it.name == name }
                if (tool == null) {
                    jsonResponse(rpcError(id, -32602, "Unknown tool: ${name ?: "<missing>"}"))
                } else {
                    val result = try {
                        val value = tool.handler(arguments)
                        obj(
                            "content" to Json.arrOf(
                                obj("type" to Json.Str("text"), "text" to Json.Str(Json.write(value))),
                            ),
                            "structuredContent" to value,
                        )
                    } catch (e: Exception) {
                        val message = e.message ?: e.javaClass.simpleName
                        obj(
                            "content" to Json.arrOf(
                                obj("type" to Json.Str("text"), "text" to Json.Str(message)),
                            ),
                            "isError" to Json.Bool(true),
                        )
                    }
                    jsonResponse(rpcResult(id, result))
                }
            }

            else -> jsonResponse(rpcError(id, -32601, "Method not found: $method"))
        }
    }

    private fun jsonResponse(payload: Json, headers: Map<String, String> = emptyMap()): HttpResult =
        HttpResult(
            status = 200,
            contentType = "application/json",
            body = Json.write(payload).toByteArray(StandardCharsets.UTF_8),
            headers = headers,
        )

    private fun rpcResult(id: Json?, result: Json): Json.Obj = obj(
        "jsonrpc" to Json.Str("2.0"),
        "id" to (id ?: Json.Null),
        "result" to result,
    )

    private fun rpcError(id: Json?, code: Int, message: String): Json.Obj = obj(
        "jsonrpc" to Json.Str("2.0"),
        "id" to (id ?: Json.Null),
        "error" to obj(
            "code" to Json.Num(code.toString()),
            "message" to Json.Str(message),
        ),
    )

    private fun obj(vararg pairs: Pair<String, Json>): Json.Obj {
        val map = LinkedHashMap<String, Json>()
        for ((k, v) in pairs) map[k] = v
        return Json.Obj(map)
    }

    // --------------------------------------------------------------- response

    private fun respond(
        output: OutputStream,
        status: Int,
        contentType: String?,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val head = StringBuilder(160)
        head.append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n")
        if (contentType != null) head.append("Content-Type: ").append(contentType).append("\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) head.append(k).append(": ").append(v).append("\r\n")
        head.append("\r\n")
        output.write(head.toString().toByteArray(StandardCharsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        413 -> "Content Too Large"
        416 -> "Range Not Satisfiable"
        else -> "Internal Server Error"
    }

    private companion object {
        const val HTTP_POOL_SIZE = 8
        const val SOCKET_TIMEOUT_MS = 30_000
        const val MAX_BODY_BYTES = 8 * 1024 * 1024
        const val MAX_HEADERS = 128
        const val MAX_LINE_LENGTH = 8192
        const val DEFAULT_PROTOCOL_VERSION = "2025-06-18"
    }
}
