package app.omnilink

import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.net.InetSocketAddress
import java.net.Socket
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class RemotePeerFile(val name: String, val size: Long)

object PeerClient {
    private fun encode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun decode(value: String): ByteArray =
        Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP)

    private fun readLine(input: BufferedInputStream): String {
        val out = StringBuilder()
        while (out.length < 8192) {
            val b = input.read()
            if (b < 0) throw IllegalStateException("อุปกรณ์ปลายทางตัดการเชื่อมต่อ")
            if (b == 10) break
            if (b != 13) out.append(b.toChar())
        }
        return out.toString()
    }

    private fun authenticated(ip: String, pin: String): Triple<Socket, BufferedInputStream, BufferedOutputStream> {
        require(pin.length == 6 && pin.all { it.isDigit() }) { "กรุณาใส่ PIN 6 หลัก" }
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(ip, 43821), 5000)
            socket.soTimeout = 15000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val challenge = readLine(input).split("|")
            if (challenge.size != 2 || challenge[0] != "CHALLENGE") throw IllegalStateException(challenge.joinToString("|"))
            val nonce = decode(challenge[1])
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val proof = encode(mac.doFinal(nonce))
            output.write(("AUTH|" + proof + "\n").toByteArray(Charsets.UTF_8))
            output.flush()
            val auth = readLine(input)
            if (auth != "OK|AUTH") throw SecurityException("PIN ไม่ถูกต้อง: " + auth)
            val sendKey = SecureRecordKeys.derive(pin, nonce, "client-to-server")
            val receiveKey = SecureRecordKeys.derive(pin, nonce, "server-to-client")
            return Triple(socket, BufferedInputStream(SecureRecordInputStream(input, receiveKey)),
                BufferedOutputStream(SecureRecordOutputStream(output, sendKey)))
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    fun request(ip: String, pin: String, command: String, payload: ByteArray? = null): String {
        val (socket, input, output) = authenticated(ip, pin)
        socket.use {
            output.write((command + "\n").toByteArray(Charsets.UTF_8))
            if (payload != null) {
                output.write((payload.size.toString() + "\n").toByteArray(Charsets.UTF_8))
                output.write(payload)
            }
            output.flush()
            val response = readLine(input)
            if (response.startsWith("ERR|")) throw IllegalStateException(response.substringAfter("|"))
            return response
        }
    }

    fun getClipboard(ip: String, pin: String): String {
        val (socket, input, output) = authenticated(ip, pin)
        socket.use {
            output.write("GETCLIP\n".toByteArray(Charsets.UTF_8))
            output.flush()
            val parts = readLine(input).split("|")
            if (parts.size != 3 || parts[0] != "OK" || parts[1] != "CLIP") throw IllegalStateException(parts.joinToString("|"))
            val size = parts[2].toIntOrNull() ?: -1
            require(size in 0..1_000_000) { "ข้อมูลคลิปบอร์ดมีขนาดไม่ถูกต้อง" }
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = input.read(bytes, offset, size - offset)
                if (count < 0) throw IllegalStateException("รับคลิปบอร์ดไม่ครบ")
                offset += count
            }
            return String(bytes, Charsets.UTF_8)
        }
    }

    fun listFiles(ip: String, pin: String): List<RemotePeerFile> {
        val (socket, input, output) = authenticated(ip, pin)
        socket.use {
            output.write("LISTFILES\n".toByteArray(Charsets.UTF_8))
            output.flush()
            val header = readLine(input).split("|")
            if (header.size != 3 || header[0] != "OK" || header[1] != "LIST") throw IllegalStateException(header.joinToString("|"))
            val count = header[2].toIntOrNull() ?: -1
            require(count in 0..1000) { "จำนวนไฟล์จากอุปกรณ์ไม่ถูกต้อง" }
            return (0 until count).map {
                val row = readLine(input).split("|")
                require(row.size >= 2) { "รายการไฟล์ไม่ถูกต้อง" }
                val size = row[1].toLongOrNull() ?: -1L
                require(size >= 0) { "ขนาดไฟล์ไม่ถูกต้อง" }
                RemotePeerFile(String(decode(row[0]), Charsets.UTF_8), size)
            }
        }
    }

    fun downloadFile(ip: String, pin: String, fileName: String, destination: OutputStream): Long {
        val (socket, input, output) = authenticated(ip, pin)
        socket.use {
            val encoded = encode(fileName.toByteArray(Charsets.UTF_8))
            output.write(("GETFILE|" + encoded + "\n").toByteArray(Charsets.UTF_8))
            output.flush()
            val header = readLine(input).split("|")
            if (header.size != 4 || header[0] != "OK" || header[1] != "FILE") throw IllegalStateException(header.joinToString("|"))
            val size = header[2].toLongOrNull() ?: -1L
            require(size in 0..(1024L * 1024L * 1024L)) { "ไฟล์มีขนาดเกินที่รองรับ" }
            val buffer = ByteArray(65536)
            var remaining = size
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw IllegalStateException("ดาวน์โหลดไฟล์ไม่ครบ")
                destination.write(buffer, 0, count)
                remaining -= count
            }
            destination.flush()
            return size
        }
    }

    fun streamScreen(
        ip: String,
        pin: String,
        running: AtomicBoolean,
        onFrame: (ByteArray) -> Unit,
        onAudio: (ByteArray) -> Unit
    ) {
        val (socket, input, output) = authenticated(ip, pin)
        socket.use {
            socket.soTimeout = 1000
            output.write("SCREEN\n".toByteArray(Charsets.UTF_8))
            output.flush()
            val response = readLine(input)
            if (response != "OK|SCREEN") throw IllegalStateException(response)
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val type = try { input.read() } catch (_: SocketTimeoutException) {
                    if (!running.get()) break else continue
                }
                if (type < 0) break
                socket.soTimeout = 15000
                val header = ByteArray(4)
                var offset = 0
                while (offset < 4) {
                    val count = input.read(header, offset, 4 - offset)
                    if (count < 0) throw IllegalStateException("การเชื่อมต่อภาพหน้าจอขาด")
                    offset += count
                }
                val length = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).int
                if (length !in 1..(8 * 1024 * 1024)) throw IllegalStateException("ข้อมูลภาพ/เสียงไม่ถูกต้อง")
                val data = ByteArray(length)
                offset = 0
                while (offset < length) {
                    val count = input.read(data, offset, length - offset)
                    if (count < 0) throw IllegalStateException("รับข้อมูลภาพ/เสียงไม่ครบ")
                    offset += count
                }
                socket.soTimeout = 1000
                when (type.toChar()) {
                    'V' -> onFrame(data)
                    'A' -> onAudio(data)
                }
            }
        }
    }

    fun sendFile(ip: String, pin: String, fileName: String, source: InputStream, size: Long): String {
        require(size in 0..(1024L * 1024L * 1024L)) { "ไฟล์ต้องมีขนาดไม่เกิน 1 GB" }
        val (socket, input, output) = authenticated(ip, pin)
        socket.use {
            val safeName = fileName.substringAfterLast('/').substringAfterLast('\\').replace('|', '_').take(120).ifBlank { "received_file" }
            output.write("FILE\n".toByteArray(Charsets.UTF_8))
            output.write((safeName + "|" + size + "\n").toByteArray(Charsets.UTF_8))
            val buffer = ByteArray(65536)
            var remaining = size
            while (remaining > 0) {
                val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw IllegalStateException("ไฟล์ต้นทางอ่านได้ไม่ครบ")
                if (count == 0) continue
                output.write(buffer, 0, count)
                remaining -= count
            }
            output.flush()
            val response = readLine(input)
            if (!response.startsWith("OK|FILE|")) throw IllegalStateException(response)
            return response
        }
    }
}
