package app.omnilink

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object SecureRecordKeys {
    fun derive(pin: String, nonce: ByteArray, direction: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(("OmniLink/1/" + direction + "|").toByteArray(Charsets.UTF_8) + nonce)
    }
}

internal class SecureRecordInputStream(
    private val source: InputStream,
    private val key: ByteArray
) : InputStream() {
    private var counter = 0L
    private var current = ByteArray(0)
    private var offset = 0

    override fun read(): Int {
        val one = ByteArray(1)
        val count = read(one, 0, 1)
        return if (count < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        require(off >= 0 && len >= 0 && off + len <= buffer.size)
        if (offset >= current.size && !readFrame()) return -1
        val count = minOf(len, current.size - offset)
        current.copyInto(buffer, off, offset, offset + count)
        offset += count
        return count
    }

    private fun readFrame(): Boolean {
        val header = ByteArray(4)
        val first = source.read()
        if (first < 0) return false
        header[0] = first.toByte()
        readExact(header, 1, 3)
        val length = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).int
        require(length in 16..(16 * 1024 + 16)) { "Encrypted record length is invalid" }
        val encrypted = ByteArray(length)
        readExact(encrypted, 0, length)
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putInt(0).putLong(counter).array()
        val aad = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(counter).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        current = cipher.doFinal(encrypted)
        offset = 0
        counter++
        return true
    }

    private fun readExact(buffer: ByteArray, start: Int, length: Int) {
        var position = start
        val end = start + length
        while (position < end) {
            val count = source.read(buffer, position, end - position)
            if (count < 0) throw EOFException("Encrypted connection ended mid-record")
            position += count
        }
    }

    override fun close() = source.close()
}

internal class SecureRecordOutputStream(
    private val destination: OutputStream,
    private val key: ByteArray
) : OutputStream() {
    private var counter = 0L

    override fun write(value: Int) {
        write(byteArrayOf(value.toByte()), 0, 1)
    }

    override fun write(buffer: ByteArray, off: Int, len: Int) {
        require(off >= 0 && len >= 0 && off + len <= buffer.size)
        var position = off
        val end = off + len
        while (position < end) {
            val count = minOf(16 * 1024, end - position)
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putInt(0).putLong(counter).array()
            val aad = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(counter).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val encrypted = cipher.doFinal(buffer, position, count)
            val header = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(encrypted.size).array()
            destination.write(header)
            destination.write(encrypted)
            counter++
            position += count
        }
    }

    override fun flush() = destination.flush()
    override fun close() = destination.close()
}
