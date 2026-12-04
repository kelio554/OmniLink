package app.omnilink

import android.content.Context
import android.os.Environment
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Loopback-only HTTP API for the Termux companion CLI.
 *
 * The server binds to 127.0.0.1 (never the Wi-Fi/LAN interface). First pairing
 * uses the six-digit PIN already shown in the OmniLink app, then returns a
 * random 256-bit bearer token stored by the Termux CLI.
 */
internal class TermuxBridgeServer(
    private val context: Context,
    private val pairingPin: String,
    private val bearerToken: String
) {
    companion object {
        const val PORT = 43823

        fun generateToken(): String {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }
    }

    private data class FailureWindow(val count: Int, val startedAt: Long)

    @Volatile
    var running: Boolean = false
        private set

    private var server: ServerSocket? = null
    private val pairFailures = ConcurrentHashMap<String, FailureWindow>()

    @Synchronized
    fun start() {
        if (running) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 16)
        server = socket
        running = true
        thread(name = "OmniLink-Termux-Bridge") {
            while (running) {
                try {
                    val client = server?.accept() ?: break
                    thread(name = "OmniLink-Termux-Request") { handle(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) { }
        server = null
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 8_000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            try {
                val request = readLine(input).split(" ", limit = 3)
                if (request.size < 2) {
                    json(output, 400, "bad_request", "รูปแบบ HTTP ไม่ถูกต้อง")
                    return
                }
                val method = request[0].uppercase()
                val path = request[1].substringBefore("?")
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val line = readLine(input)
                    if (line.isEmpty()) break
                    val split = line.split(":", limit = 2)
                    if (split.size == 2) headers[split[0].trim().lowercase()] = split[1].trim()
                }

                val bodyLength = headers["content-length"]?.toIntOrNull() ?: 0
                if (bodyLength !in 0..65_536) {
                    json(output, 413, "body_too_large", "คำขอมีขนาดใหญ่เกินไป")
                    return
                }
                val body = readExact(input, bodyLength)
                val sourceIp = client.inetAddress?.hostAddress ?: "local"

                if (method == "GET" && path == "/health") {
                    json(output, 200, JSONObject()
                        .put("ok", true)
                        .put("service", "OmniLink Termux Bridge")
                        .put("port", PORT)
                        .put("accessibility", OmniAccessibility.isConnected)
                        .put("screenActive", ScreenProjectionService.active))
                    return
                }

                if (method == "POST" && path == "/pair") {
                    pair(sourceIp, body, output)
                    return
                }

                if (!authorized(headers["authorization"])) {
                    json(output, 401, "unauthorized", "ยังไม่ได้ pair หรือ token ไม่ถูกต้อง")
                    return
                }

                when {
                    method == "GET" && path == "/v1/status" -> {
                        json(output, 200, JSONObject()
                            .put("ok", true)
                            .put("accessibility", OmniAccessibility.isConnected)
                            .put("screenActive", ScreenProjectionService.active)
                            .put("bridgeRunning", running))
                    }

                    method == "GET" && path == "/v1/info" -> {
                        val directory = transferDirectory()
                        val result = DeviceControl.execute(context, "INFO", directory)
                        json(output, 200, JSONObject().put("ok", result.startsWith("OK|")).put("result", result))
                    }

                    method == "GET" && path == "/v1/screen" -> {
                        if (!ScreenProjectionService.active) {
                            json(output, 409, "screen_permission_required", "เปิดแชร์หน้าจอใน OmniLink และอนุญาตหน้าต่างของ Android ก่อน")
                            return
                        }
                        var frame = ScreenProjectionService.latestFrame
                        val deadline = System.currentTimeMillis() + 2_000L
                        while (frame == null && ScreenProjectionService.active && System.currentTimeMillis() < deadline) {
                            Thread.sleep(50)
                            frame = ScreenProjectionService.latestFrame
                        }
                        if (frame == null) json(output, 503, "screen_frame_unavailable", "ยังไม่มีภาพหน้าจอจาก Android")
                        else binary(output, 200, "image/jpeg", frame)
                    }

                    method == "POST" && path == "/v1/tap" -> {
                        val data = JSONObject(body.toString(Charsets.UTF_8))
                        val x = data.getDouble("x").toFloat()
                        val y = data.getDouble("y").toFloat()
                        val ok = OmniAccessibility.tap(x, y)
                        actionResult(output, ok, "tap")
                    }

                    method == "POST" && path == "/v1/swipe" -> {
                        val data = JSONObject(body.toString(Charsets.UTF_8))
                        val ok = OmniAccessibility.swipe(
                            data.getDouble("x1").toFloat(),
                            data.getDouble("y1").toFloat(),
                            data.getDouble("x2").toFloat(),
                            data.getDouble("y2").toFloat(),
                            data.optLong("durationMs", 350L)
                        )
                        actionResult(output, ok, "swipe")
                    }

                    method == "POST" && path == "/v1/type" -> {
                        val data = JSONObject(body.toString(Charsets.UTF_8))
                        val ok = OmniAccessibility.typeText(data.getString("text"))
                        actionResult(output, ok, "type")
                    }

                    method == "POST" && path == "/v1/key" -> {
                        val data = JSONObject(body.toString(Charsets.UTF_8))
                        val ok = OmniAccessibility.key(data.getString("key"))
                        actionResult(output, ok, "key")
                    }

                    method == "POST" && path == "/v1/open" -> {
                        val data = JSONObject(body.toString(Charsets.UTF_8))
                        val target = data.optString("url").ifBlank { data.optString("package") }
                        val browser = data.optString("browserPackage").takeIf { it.isNotBlank() }
                        val ok = OmniAccessibility.openTarget(target, browser)
                        actionResult(output, ok, "open")
                    }

                    method == "POST" && path == "/v1/control" -> {
                        val data = JSONObject(body.toString(Charsets.UTF_8))
                        val operation = data.getString("command").trim()
                        require(operation.length in 1..256 && !operation.startsWith("CTRL|")) { "คำสั่ง control ไม่ถูกต้อง" }
                        val result = DeviceControl.execute(context, "CTRL|$operation", transferDirectory())
                        json(output, if (result.startsWith("OK|")) 200 else 400,
                            JSONObject().put("ok", result.startsWith("OK|")).put("result", result))
                    }

                    else -> json(output, 404, "not_found", "ไม่พบ API endpoint")
                }
            } catch (error: SecurityException) {
                json(output, 403, "permission_denied", error.message ?: "Android ไม่อนุญาตคำสั่งนี้")
            } catch (error: IllegalStateException) {
                json(output, 409, "not_ready", error.message ?: "บริการยังไม่พร้อม")
            } catch (error: Exception) {
                json(output, 400, "request_failed", error.message ?: error.javaClass.simpleName)
            }
        }
    }

    private fun pair(sourceIp: String, body: ByteArray, output: BufferedOutputStream) {
        val now = System.currentTimeMillis()
        val previous = pairFailures[sourceIp]
        if (previous != null && now - previous.startedAt < 60_000L && previous.count >= 5) {
            json(output, 429, "rate_limited", "ลอง pair ใหม่หลังจากหนึ่งนาที")
            return
        }
        val suppliedPin = try { JSONObject(body.toString(Charsets.UTF_8)).getString("pin") } catch (_: Exception) { "" }
        val matches = MessageDigest.isEqual(
            suppliedPin.toByteArray(Charsets.UTF_8),
            pairingPin.toByteArray(Charsets.UTF_8)
        )
        if (!matches) {
            val window = if (previous == null || now - previous.startedAt >= 60_000L) {
                FailureWindow(1, now)
            } else {
                FailureWindow(previous.count + 1, previous.startedAt)
            }
            pairFailures[sourceIp] = window
            json(output, 401, "pair_failed", "PIN ไม่ถูกต้อง")
            return
        }
        pairFailures.remove(sourceIp)
        json(output, 200, JSONObject()
            .put("ok", true)
            .put("token", bearerToken)
            .put("api", "http://127.0.0.1:$PORT/v1"))
    }

    private fun authorized(header: String?): Boolean {
        val supplied = header?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substringAfter(" ", "") ?: return false
        return MessageDigest.isEqual(
            supplied.toByteArray(Charsets.UTF_8),
            bearerToken.toByteArray(Charsets.UTF_8)
        )
    }

    private fun actionResult(output: BufferedOutputStream, ok: Boolean, action: String) {
        json(output, if (ok) 200 else 409,
            JSONObject().put("ok", ok).put("action", action)
                .put("message", if (ok) "คำสั่งถูกส่งไปยัง Android แล้ว" else "Android ปฏิเสธหรือไม่สามารถทำคำสั่งได้"))
    }

    private fun transferDirectory(): java.io.File =
        java.io.File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "OmniLink")
            .apply { mkdirs() }

    private fun readLine(input: BufferedInputStream): String {
        val buffer = ByteArrayOutputStream()
        while (buffer.size() < 8_192) {
            val value = input.read()
            if (value < 0) break
            if (value == 10) break
            if (value != 13) buffer.write(value)
        }
        if (buffer.size() >= 8_192) throw IllegalArgumentException("HTTP header line ยาวเกินไป")
        return buffer.toString("UTF-8")
    }

    private fun readExact(input: BufferedInputStream, length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(buffer, offset, length - offset)
            if (count < 0) throw IllegalArgumentException("ข้อมูล HTTP ไม่ครบ")
            offset += count
        }
        return buffer
    }

    private fun json(output: BufferedOutputStream, status: Int, code: String, message: String) {
        json(output, status, JSONObject().put("ok", false).put("error", code).put("message", message))
    }

    private fun json(output: BufferedOutputStream, status: Int, value: JSONObject) {
        binary(output, status, "application/json; charset=utf-8", value.toString().toByteArray(Charsets.UTF_8))
    }

    private fun binary(output: BufferedOutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        output.write(("HTTP/1.1 $status $reason\r\n").toByteArray(Charsets.US_ASCII))
        output.write(("Content-Type: $contentType\r\n").toByteArray(Charsets.US_ASCII))
        output.write(("Content-Length: ${body.size}\r\n").toByteArray(Charsets.US_ASCII))
        output.write("Cache-Control: no-store\r\n".toByteArray(Charsets.US_ASCII))
        output.write("Connection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }
}
