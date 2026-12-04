package app.omnilink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

class LanServerService : Service() {
    companion object {
        const val ACTION_START = "app.omnilink.START_LAN"
        const val ACTION_STOP = "app.omnilink.STOP_LAN"
        private const val CHANNEL_ID = "omnilink_lan"
        private const val NOTIFICATION_ID = 43821

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile private var current: LanServerService? = null
        val isBridgeRunning: Boolean get() = current?.termuxBridge?.running == true

        fun updateDeviceName(name: String) {
            current?.server?.deviceName = name
        }
    }

    internal var server: LocalServer? = null
    private var termuxBridge: TermuxBridgeServer? = null

    override fun onCreate() {
        super.onCreate()
        current = this
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopLan()
            stopSelf()
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        val prefs = getSharedPreferences("omnilink", MODE_PRIVATE)
        val pin = prefs.getString("pin", null) ?: (100000..999999).random().toString().also {
            prefs.edit().putString("pin", it).apply()
        }
        if (server?.running != true) {
            val deviceId = prefs.getString("device_id", null) ?: java.util.UUID.randomUUID().toString().also {
                prefs.edit().putString("device_id", it).apply()
            }
            val name = prefs.getString("device_name", Build.MODEL ?: "Android device") ?: "Android device"
            server = LocalServer(this, pin, deviceId, name)
            try {
                server?.start()
                isRunning = true
            } catch (error: Exception) {
                server?.stop()
                server = null
                isRunning = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        if (termuxBridge?.running != true) {
            val token = prefs.getString("termux_bridge_token", null) ?: TermuxBridgeServer.generateToken().also {
                prefs.edit().putString("termux_bridge_token", it).apply()
            }
            val bridge = TermuxBridgeServer(this, pin, token)
            try {
                bridge.start()
                termuxBridge = bridge
            } catch (_: Exception) {
                bridge.stop()
                termuxBridge = null
            }
        }
        return START_STICKY
    }

    private fun stopLan() {
        try { server?.stop() } catch (_: Exception) { }
        server = null
        try { termuxBridge?.stop() } catch (_: Exception) { }
        termuxBridge = null
        isRunning = false
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "OmniLink local connection", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Keeps your phone available to connected OmniLink devices on your local network."
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        val stopIntent = Intent(this, LanServerService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(this, 43821, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return builder.setContentTitle("OmniLink is available")
            .setContentText("Local device connection is active on your Wi-Fi network.")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopLan()
        current = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
