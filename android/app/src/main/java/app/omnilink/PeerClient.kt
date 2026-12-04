package app.omnilink

import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.Socket
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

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

    fun request(ip: String, pin: String, command: String, payload: ByteArray? = null): String {
        require(pin.length == 6 && pin.all { it.isDigit() }) { "กรุณาใส่ PIN 6 หลัก" }
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(ip, 43821), 5000)
            socket.soTimeout = 10000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val challenge = readLine(input).split("|")
            if (challenge.size != 2 || challenge[0] != "CHALLENGE") throw IllegalStateException(challenge.joinToString("|"))
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val proof = encode(mac.doFinal(decode(challenge[1])))
            output.write(("AUTH|$proof\n").toByteArray(Charsets.UTF_8))
            output.flush()
            val auth = readLine(input)
            if (auth != "OK|AUTH") throw SecurityException("PIN ไม่ถูกต้อง: $auth")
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
}
