package app.omnilink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioPlaybackCaptureConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue

class ScreenProjectionService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val ACTION_STOP = "app.omnilink.STOP_SCREEN"
        @Volatile var latestFrame: ByteArray? = null
        @Volatile var active: Boolean = false
        val audioQueue = ConcurrentLinkedQueue<ByteArray>()
    }

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var worker: HandlerThread? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    @Volatile private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(43824, buildNotification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(43824, buildNotification())
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultCode == 0 || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            worker = HandlerThread("OmniLink-Screen").apply { start() }
            val handler = Handler(worker!!.looper)
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
            val width = metrics.widthPixels.coerceAtMost(1280)
            val height = (metrics.heightPixels * (width.toFloat() / metrics.widthPixels)).toInt()
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCapture(fromProjectionCallback = true)
                    stopSelf()
                }
            }, handler)
            virtualDisplay = projection?.createVirtualDisplay(
                "OmniLink Screen", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, handler
            )
            reader?.setOnImageAvailableListener({ source ->
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowPadding = plane.rowStride - pixelStride * image.width
                    val paddedWidth = image.width + rowPadding / pixelStride
                    val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
                    buffer.rewind()
                    padded.copyPixelsFromBuffer(buffer)
                    val frame = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                    val bytes = ByteArrayOutputStream()
                    frame.compress(Bitmap.CompressFormat.JPEG, 65, bytes)
                    latestFrame = bytes.toByteArray()
                    frame.recycle()
                    padded.recycle()
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)
            active = true
            startAudioCapture(projection!!)
        } catch (_: Exception) {
            stopCapture()
            stopSelf()
        }
        return START_NOT_STICKY
    }


    private fun startAudioCapture(mediaProjection: MediaProjection) {
        if (Build.VERSION.SDK_INT < 29 || checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        try {
            val sampleRate = 44100
            val channelMask = AudioFormat.CHANNEL_IN_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val audioFormat = AudioFormat.Builder()
                .setEncoding(encoding)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(8192)
            val recorder = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuffer * 2)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return
            }
            recorder.startRecording()
            audioRecord = recorder
            audioThread = Thread({
                val buffer = ByteArray(8192)
                while (active && !Thread.currentThread().isInterrupted) {
                    val count = try { recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING) } catch (_: Exception) { -1 }
                    if (count > 0) {
                        audioQueue.offer(buffer.copyOf(count))
                        while (audioQueue.size > 120) audioQueue.poll()
                    } else {
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    }
                }
            }, "OmniLink-Audio").apply { start() }
        } catch (_: Exception) {
            try { audioRecord?.release() } catch (_: Exception) { }
            audioRecord = null
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel("omnilink_screen", "OmniLink screen sharing", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "omnilink_screen") else Notification.Builder(this)
        val stopIntent = Intent(this, ScreenProjectionService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, 43824, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return builder.setContentTitle("OmniLink screen sharing")
            .setContentText("Your screen/audio is being shared on the local network.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .addAction(android.R.drawable.ic_media_pause, "Stop sharing", stopPending)
            .setOngoing(true)
            .build()
    }

    @Synchronized
    private fun stopCapture(fromProjectionCallback: Boolean = false) {
        if (stopping) return
        stopping = true
        try {
            active = false
            latestFrame = null
            audioQueue.clear()
            try { audioRecord?.stop() } catch (_: Exception) { }
            try { audioRecord?.release() } catch (_: Exception) { }
            audioRecord = null
            try { audioThread?.interrupt() } catch (_: Exception) { }
            audioThread = null
            try { virtualDisplay?.release() } catch (_: Exception) { }
            virtualDisplay = null
            try { reader?.close() } catch (_: Exception) { }
            reader = null
            val oldProjection = projection
            projection = null
            if (!fromProjectionCallback) {
                try { oldProjection?.stop() } catch (_: Exception) { }
            }
            try { worker?.quitSafely() } catch (_: Exception) { }
            worker = null
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
        } finally {
            stopping = false
        }
    }

    override fun onDestroy() { stopCapture(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
