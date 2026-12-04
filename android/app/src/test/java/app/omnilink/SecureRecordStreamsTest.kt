package app.omnilink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class SecureRecordStreamsTest {
    @Test fun directionalKeysAreSeparated() {
        val nonce = ByteArray(24) { it.toByte() }
        val c2s = SecureRecordKeys.derive("123456", nonce, "client-to-server")
        val s2c = SecureRecordKeys.derive("123456", nonce, "server-to-client")
        assertNotEquals(c2s.toList(), s2c.toList())
        assertEquals("554fb4fef83edbf8d9881f0bcaec7f655e2ac2a9f8b688165dbc324ead3850ae", c2s.toHex())
    }

    @Test fun matchesCrossPlatformRecordVector() {
        val key = SecureRecordKeys.derive("123456", ByteArray(24) { it.toByte() }, "client-to-server")
        val wire = ByteArrayOutputStream()
        SecureRecordOutputStream(wire, key).use { it.write("test".toByteArray()) }
        assertEquals("0000001458de7b3f58749449e5563d9d6f4b90d2de6b4fb4", wire.toByteArray().toHex())
    }

    @Test fun multipleRecordsRoundTrip() {
        val nonce = ByteArray(24) { it.toByte() }
        val key = SecureRecordKeys.derive("123456", nonce, "client-to-server")
        val payload = ("OmniLink secure transport ✓\n".repeat(5000)).toByteArray(Charsets.UTF_8)
        val wire = ByteArrayOutputStream()
        SecureRecordOutputStream(wire, key).use { it.write(payload); it.flush() }
        val decoded = ByteArrayOutputStream()
        SecureRecordInputStream(ByteArrayInputStream(wire.toByteArray()), key).use { input ->
            val chunk = ByteArray(7777)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                decoded.write(chunk, 0, count)
            }
        }
        assertArrayEquals(payload, decoded.toByteArray())
    }

    @Test fun modifiedCiphertextIsRejected() {
        val key = SecureRecordKeys.derive("123456", ByteArray(24) { it.toByte() }, "client-to-server")
        val wire = ByteArrayOutputStream()
        SecureRecordOutputStream(wire, key).use { it.write("tamper detection".toByteArray()) }
        val bytes = wire.toByteArray()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0x40).toByte()
        val input = SecureRecordInputStream(ByteArrayInputStream(bytes), key)
        try {
            input.read(ByteArray(64))
            throw AssertionError("Modified ciphertext was accepted")
        } catch (_: javax.crypto.AEADBadTagException) {
        }
    }
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
