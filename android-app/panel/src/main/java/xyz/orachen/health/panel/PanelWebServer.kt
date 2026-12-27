package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Serves the panel's own web UI (the same assets the WebView loads) over plain HTTP so a desktop
 * browser can open the web / desktop layout of the dashboard: on the phone itself or through
 * `adb forward`, and on the local network when LAN access is enabled.
 *
 * Routes:
 *  - `/` and `/static/...` assets (index.html gets a tiny native-bridge shim injected)
 *  - `/api/v1/dashboard/...` read-only dashboard API (same Python handlers as the WebView)
 *  - `/api/v1/local/...` sync status / theme / haptic; actions that need the phone UI are declined
 */
internal class PanelWebServer(
    private val host: String,
    port: Int,
    private val context: Context,
    private val database: File,
) : Closeable {
    private val listener = ServerSocket().apply {
        try {
            reuseAddress = true
            bind(InetSocketAddress(host, port), 16)
        } catch (error: IOException) {
            close()
            throw error
        }
    }
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS, SynchronousQueue())

    val localPort: Int get() = listener.localPort

    fun start() {
        Thread({
            while (!listener.isClosed) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                clients.add(socket)
                try {
                    pool.execute {
                        try {
                            socket.use(::handle)
                        } catch (_: IOException) {
                            // Client disconnected or timed out.
                        } catch (_: Exception) {
                            runCatching { write(socket, 500, """{"error":"服务内部错误"}""") }
                        } finally {
                            clients.remove(socket)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    clients.remove(socket)
                    runCatching { socket.close() }
                }
            }
        }, "health-web-listener").start()
    }

    private data class Request(val method: String, val target: String, val headers: Map<String, String>)

    private fun handle(socket: Socket) {
        socket.soTimeout = 10_000
        val input = socket.getInputStream().buffered()
        val request = try { readHead(input) } catch (_: IllegalArgumentException) {
            write(socket, 400, """{"error":"Bad request"}""")
            return
        } ?: return
        var remaining = request.headers["content-length"]?.toIntOrNull() ?: 0
        if (remaining !in 0..262_144) {
            write(socket, 413, """{"error":"Request too large"}""")
            return
        }
        while (remaining > 0) {
            val skipped = input.skip(remaining.toLong())
            if (skipped <= 0) break
            remaining -= skipped.toInt()
        }
        rejectForeignRequest(socket, request)?.let { return }
        val rawPath = request.target.substringBefore('?')
        val query = request.target.substringAfter('?', "")
        val path = try { URLDecoder.decode(rawPath, "UTF-8") } catch (_: IllegalArgumentException) {
            return write(socket, 400, """{"error":"Bad path"}""")
        }
        when {
            path == "/api/v1/dashboard/" || path.startsWith("/api/v1/dashboard/") ->
                if (request.method != "GET") write(socket, 405, """{"error":"Method not allowed"}""", extra = "Allow: GET\r\n")
                else serveDashboard(socket, path, query)
            path.startsWith("/api/v1/local/") -> serveLocal(socket, request.method, path, query)
            path == "/" || path == "/index.html" ->
                if (request.method != "GET") write(socket, 405, """{"error":"Method not allowed"}""", extra = "Allow: GET\r\n")
                else serveIndex(socket)
            path == "/__web/bridge.js" ->
                if (request.method != "GET") write(socket, 405, """{"error":"Method not allowed"}""", extra = "Allow: GET\r\n")
                else write(socket, 200, WEB_BRIDGE_JS, "application/javascript")
            request.method == "GET" -> serveAsset(socket, path)
            else -> write(socket, 405, """{"error":"Method not allowed"}""", extra = "Allow: GET\r\n")
        }
    }

    /**
     * Rejects cross-origin / DNS-rebinding requests: the Host header must name this device on the
     * listening port, and a browser Origin (when present) must match that origin.
     */
    private fun rejectForeignRequest(socket: Socket, request: Request): Unit? {
        val hostHeader = request.headers["host"]?.lowercase(Locale.ROOT) ?: ""
        if (hostHeader !in allowedHosts()) {
            write(socket, 403, """{"error":"Forbidden"}""")
            return Unit
        }
        val origin = request.headers["origin"]?.lowercase(Locale.ROOT)
        if (origin != null && origin != "http://$hostHeader") {
            write(socket, 403, """{"error":"Forbidden"}""")
            return Unit
        }
        return null
    }

    private fun allowedHosts(): Set<String> {
        val port = listener.localPort
        val names = LinkedHashSet<String>()
        names.add("127.0.0.1:$port")
        names.add("localhost:$port")
        names.add("[::1]:$port")
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList().asSequence()
                .filter { it.isUp }
                .flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>()
                .forEach { names.add("${it.hostAddress}:$port") }
        }
        return names
    }

    private fun serveDashboard(socket: Socket, path: String, query: String) {
        val result = try {
            JSONArray(panelPython(context).callAttr("request", database.path, path, query).toString())
        } catch (_: Exception) {
            write(socket, 500, """{"error":"离线面板暂时无法读取数据"}""")
            return
        }
        val status = result.optInt(0, 200)
        val mime = result.optString(1, "application/json")
        val filename = result.optString(2, "")
        val body = result.optString(3, "")
        val extra = if (filename.isNotEmpty()) {
            "Content-Disposition: attachment; filename=\"${filename.replace("\"", "")}\"\r\n"
        } else ""
        write(socket, status, body, mime, extra)
    }

    private fun serveLocal(socket: Socket, method: String, path: String, query: String) {
        if (method != "GET" && method != "POST") {
            write(socket, 405, """{"error":"Method not allowed"}""", extra = "Allow: GET, POST\r\n")
            return
        }
        val reply: String = when (path) {
            "/api/v1/local/theme" -> {
                val mode = queryParam(query, "mode").let { if (it == "dark") "dark" else "light" }
                """{"theme":"$mode"}"""
            }
            "/api/v1/local/haptic" -> """{"ok":true}"""
            "/api/v1/local/sync-status" -> PanelSyncManager.currentState(context).toJson()
            else -> {
                // Sync / import / clear / open-Huawei-Health need the phone UI; report the sync state
                // with an explanatory message so the page settles instead of hanging.
                val state = JSONObject(PanelSyncManager.currentState(context).toJson())
                state.put("message", "请在手机上的 Health Panel 中操作")
                state.toString()
            }
        }
        write(socket, 200, reply, "application/json")
    }

    private fun queryParam(query: String, key: String): String? = query.split('&').firstOrNull { part ->
        val name = part.substringBefore('=')
        try { URLDecoder.decode(name, "UTF-8") == key } catch (_: IllegalArgumentException) { false }
    }?.let { part ->
        try { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") } catch (_: IllegalArgumentException) { "" }
    }

    private fun serveIndex(socket: Socket) {
        val html = try {
            context.assets.open("index.html").buffered().use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: IOException) {
            write(socket, 404, """{"error":"Not found"}""")
            return
        }
        val injected = html.replaceFirst(Regex("<head[^>]*>"), "$0\n  <script src=\"/__web/bridge.js\"></script>")
        write(socket, 200, injected, "text/html")
    }

    private fun serveAsset(socket: Socket, path: String) {
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        if (!name.matches(Regex("[A-Za-z0-9._/-]+")) || name.split('/').any { it == "." || it == ".." }
            || (name !in setOf("index.html", "icon.svg", "icon.png", "manifest.json") && !name.startsWith("static/"))
        ) {
            write(socket, 404, """{"error":"Not found"}""")
            return
        }
        val mime = when (name.substringAfterLast('.').lowercase(Locale.ROOT)) {
            "html" -> "text/html"
            "js" -> "application/javascript"
            "css" -> "text/css"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "json" -> "application/json"
            "txt" -> "text/plain"
            else -> "application/octet-stream"
        }
        val bytes = try {
            context.assets.open(name).buffered().use { it.readBytes() }
        } catch (_: IOException) {
            write(socket, 404, """{"error":"Not found"}""")
            return
        }
        writeBytes(socket, 200, bytes, mime, "")
    }

    private fun readHead(input: BufferedInputStream): Request? {
        var budget = 16_384
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        fun line(): String? {
            val buffer = ByteArrayOutputStream()
            while (budget-- > 0) {
                if (System.nanoTime() > deadline) throw IllegalArgumentException("HTTP header timeout")
                val byte = input.read()
                if (byte == -1) return null
                if (byte == 10) return buffer.toString(Charsets.US_ASCII.name()).removeSuffix("\r")
                buffer.write(byte)
            }
            throw IllegalArgumentException("HTTP headers too large")
        }
        val first = line()?.split(' ') ?: return null
        require(first.size == 3 && first[2] in setOf("HTTP/1.0", "HTTP/1.1"))
        require(first[0] in setOf("GET", "POST"))
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = line() ?: throw IllegalArgumentException("Incomplete HTTP headers")
            if (header.isEmpty()) return Request(first[0], first[1], headers)
            val split = header.indexOf(':')
            require(split > 0)
            val name = header.substring(0, split).lowercase(Locale.ROOT)
            headers.put(name, header.substring(split + 1).trim())
        }
    }

    private fun write(socket: Socket, status: Int, body: String, mime: String = "application/json", extra: String = "") {
        writeBytes(socket, status, body.toByteArray(Charsets.UTF_8), mime, extra)
    }

    private fun writeBytes(socket: Socket, status: Int, bytes: ByteArray, mime: String, extra: String) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Content Too Large"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        val textual = mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript") || mime.contains("svg")
        val contentType = if (textual && !mime.contains("charset", ignoreCase = true)) "$mime; charset=utf-8" else mime
        socket.getOutputStream().buffered().use {
            it.write(("HTTP/1.1 $status $reason\r\nContent-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\nCache-Control: no-store\r\n" +
                "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n$extra\r\n")
                .toByteArray(Charsets.US_ASCII))
            it.write(bytes)
        }
    }

    override fun close() {
        runCatching { listener.close() }
        pool.shutdownNow()
        clients.forEach { runCatching { it.close() } }
    }

    companion object {
        /**
         * Minimal `window.__panelNative` for the browser: desktop views do not need haptics and
         * phone-only actions (export, MCP management) explain that they live in the app.
         */
        private val WEB_BRIDGE_JS = """
            (function () {
              if (window.__panelNative) return;
              function toast(msg) {
                var el = document.getElementById("toast");
                if (!el) return;
                el.textContent = msg;
                el.classList.remove("hidden");
                clearTimeout(toast.timer);
                toast.timer = setTimeout(function () { el.classList.add("hidden"); }, 2400);
              }
              window.__WEB_PANEL__ = true;
              window.__panelNative = {
                vibrate: function () {},
                setCanGoBack: function () {},
                finishFromBack: function () { history.back(); },
                exportEcg: function () { toast("请在手机上的 Health Panel 内导出文件"); },
                exportData: function () { toast("请在手机上的 Health Panel 内导出文件"); },
                exportWorkoutsTcx: function () { toast("请在手机上的 Health Panel 内导出文件"); },
                mcpState: function () {
                  return JSON.stringify({ port: 0, lan: false, active: false, status: "请在手机 App 内管理 MCP 服务", url: null });
                },
                mcpAction: function () { toast("请在手机上的 Health Panel 内管理 MCP 服务"); },
                saveMcpConfig: function () { toast("请在手机上的 Health Panel 内管理 MCP 服务"); }
              };
            })();
        """.trimIndent()
    }
}
