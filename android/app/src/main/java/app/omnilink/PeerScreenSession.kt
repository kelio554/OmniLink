package app.omnilink

import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class PeerScreenSession(
    private val peer: SavedPeer,
    private val onFrame: (android.graphics.Bitmap) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(true)
    private val worker = thread(name = "OmniLink-PeerScreen") {
        var audio: AudioTrack? = null
        try {
            val channelMask = AudioFormat.CHANNEL_OUT_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minimum = AudioTrack.getMinBufferSize(44100, channelMask, encoding).coerceAtLeast(8192)
            audio = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(44100).setChannelMask(channelMask).setEncoding(encoding).build())
                .setBufferSizeInBytes(minimum * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (audio?.state == AudioTrack.STATE_INITIALIZED) audio?.play()
            PeerClient.streamScreen(peer.ip, peer.pin, running, { bytes ->
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@streamScreen
                onFrame(bitmap)
            }, { bytes ->
                try { audio?.write(bytes, 0, bytes.size, AudioTrack.WRITE_BLOCKING) } catch (_: Exception) { }
            })
            if (running.get()) onStatus("อุปกรณ์หยุดแชร์หน้าจอ")
        } catch (e: Exception) {
            if (running.get()) onStatus("รับหน้าจอไม่สำเร็จ: " + (e.message ?: "การเชื่อมต่อขาด"))
        } finally {
            try { audio?.pause(); audio?.flush(); audio?.release() } catch (_: Exception) { }
        }
    }

    fun stop() {
        running.set(false)
        worker.interrupt()
    }
}
