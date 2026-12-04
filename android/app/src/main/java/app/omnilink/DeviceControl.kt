package app.omnilink

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.util.Base64
import java.io.File

/** Remote control commands executed on this Android device (INFO and CTRL|...). */
internal object DeviceControl {
    @Volatile private var torchOn = false
    private var torchRegistered = false
    private var ringtone: Ringtone? = null
    private var player: MediaPlayer? = null
    private val main = Handler(Looper.getMainLooper())

    private fun b64(text: String) =
        Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun unb64(text: String) = String(Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)

    fun avatarFile(context: Context) = File(context.filesDir, "avatar.png")

    fun avatarBytes(context: Context): ByteArray =
        avatarFile(context).takeIf { it.isFile && it.length() <= 262144 }?.readBytes() ?: ByteArray(0)

    fun execute(context: Context, command: String, transferDir: File): String = try {
        when {
            command == "INFO" -> info(context, transferDir)
            command.startsWith("A11Y|") -> remote(context, command)
            else -> control(context, command.split("|"), transferDir)
        }
    } catch (e: SecurityException) {
        "ERR|ไม่ได้รับอนุญาตบนอุปกรณ์นี้: " + (e.message ?: "permission")
    } catch (e: Exception) {
        "ERR|" + (e.message ?: e.javaClass.simpleName)
    }

    private fun torchId(context: Context): String? {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return cm.cameraIdList.firstOrNull {
            val c = cm.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    }

    private fun trackTorch(context: Context) {
        if (torchRegistered) return
        torchRegistered = true
        (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager)
            .registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { torchOn = enabled }
            }, main)
    }

    private fun streamOf(name: String) = when (name) {
        "music", "media" -> AudioManager.STREAM_MUSIC
        "ring" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification" -> AudioManager.STREAM_NOTIFICATION
        else -> throw IllegalArgumentException("ไม่รู้จักช่องเสียง: $name")
    }

    private fun volumePercent(am: AudioManager, stream: Int): Int {
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        return am.getStreamVolume(stream) * 100 / max
    }

    private fun wifiEnabled(context: Context): Boolean = try {
        (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled
    } catch (_: Exception) { false }

    private fun internetOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun info(context: Context, transferDir: File): String {
        trackTorch(context)
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batteryIntent = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val data = StatFs(Environment.getDataDirectory().path)
        val brightness = try { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) * 100 / 255 } catch (_: Exception) { -1 }
        val rows = linkedMapOf(
            "platform" to "android",
            "model" to (Build.MANUFACTURER + " " + Build.MODEL),
            "os" to ("Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")"),
            "battery" to bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).toString(),
            "battery_temp_c" to temp.toString(),
            "wifi" to wifiEnabled(context).toString(),
            "internet" to internetOnline(context).toString(),
            "flashlight" to torchOn.toString(),
            "volume_music" to volumePercent(am, AudioManager.STREAM_MUSIC).toString(),
            "volume_ring" to volumePercent(am, AudioManager.STREAM_RING).toString(),
            "volume_alarm" to volumePercent(am, AudioManager.STREAM_ALARM).toString(),
            "brightness" to brightness.toString(),
            "storage_free_mb" to (data.availableBytes / 1048576L).toString(),
            "storage_total_mb" to (data.totalBytes / 1048576L).toString(),
            "transfer_dir_files" to (transferDir.listFiles()?.count { it.isFile } ?: 0).toString(),
            "accessibility" to OmniAccessibility.isConnected.toString(),
            "uptime_min" to (android.os.SystemClock.elapsedRealtime() / 60000L).toString()
        )
        return "OK|INFO|" + b64(rows.entries.joinToString("\n") { it.key + "=" + it.value })
    }

    private fun control(context: Context, p: List<String>, transferDir: File): String {
        require(p.size >= 2 && p[0] == "CTRL") { "คำสั่งไม่ถูกต้อง" }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (p[1]) {
            "FLASH" -> {
                trackTorch(context)
                val id = torchId(context) ?: return "ERR|เครื่องนี้ไม่มีไฟฉาย"
                val want = when (p.getOrElse(2) { "toggle" }) { "on" -> true; "off" -> false; else -> !torchOn }
                (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager).setTorchMode(id, want)
                torchOn = want
                return "OK|CTRL|FLASH|$want"
            }
            "VOLUME" -> {
                val stream = streamOf(p.getOrElse(2) { "music" })
                val level = p.getOrElse(3) { "" }.toIntOrNull()?.coerceIn(0, 100) ?: return "ERR|ระดับเสียงต้องเป็น 0-100"
                val max = am.getStreamMaxVolume(stream)
                am.setStreamVolume(stream, (level * max + 50) / 100, 0)
                return "OK|CTRL|VOLUME|" + volumePercent(am, stream)
            }
            "BRIGHTNESS" -> {
                if (!Settings.System.canWrite(context)) return "ERR|ต้องอนุญาต 'แก้ไขการตั้งค่าระบบ' ให้ OmniLink ก่อน"
                val level = p.getOrElse(2) { "" }.toIntOrNull()?.coerceIn(1, 100) ?: return "ERR|ความสว่างต้องเป็น 1-100"
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, level * 255 / 100)
                return "OK|CTRL|BRIGHTNESS|$level"
            }
            "WIFI", "NET" -> {
                val on = p.getOrElse(2) { "toggle" }
                if (Build.VERSION.SDK_INT < 29 && p[1] == "WIFI") {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    @Suppress("DEPRECATION")
                    wm.isWifiEnabled = if (on == "toggle") !wm.isWifiEnabled else on == "on"
                    return "OK|CTRL|WIFI|" + wm.isWifiEnabled
                }
                // Android 10+ blocks direct toggling; use the accessibility service on the settings panel.
                if (!OmniAccessibility.isConnected) return "ERR|Android 10+ ต้องเปิดบริการการเข้าถึงของ OmniLink เพื่อเปิด/ปิด Wi-Fi และเน็ต"
                openSettings(context, if (p[1] == "WIFI") "wifi" else "internet")
                return "OK|CTRL|" + p[1] + "|panel"
            }
            "OPEN" -> return openSettings(context, p.getOrElse(2) { "settings" })
            "PLAY" -> {
                val kind = p.getOrElse(2) { "alarm" }
                val seconds = p.getOrElse(3) { "10" }.toIntOrNull()?.coerceIn(1, 120) ?: 10
                val type = when (kind) {
                    "alarm" -> RingtoneManager.TYPE_ALARM
                    "ringtone" -> RingtoneManager.TYPE_RINGTONE
                    "notification" -> RingtoneManager.TYPE_NOTIFICATION
                    else -> return "ERR|ชนิดเสียงต้องเป็น alarm, ringtone หรือ notification"
                }
                stopSound()
                val tone = RingtoneManager.getRingtone(context, RingtoneManager.getDefaultUri(type)) ?: return "ERR|ไม่พบเสียงของระบบ"
                tone.audioAttributes = AudioAttributes.Builder()
                    .setUsage(if (type == RingtoneManager.TYPE_ALARM) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                if (Build.VERSION.SDK_INT >= 28) tone.isLooping = true
                tone.play()
                ringtone = tone
                main.postDelayed({ stopSound() }, seconds * 1000L)
                return "OK|CTRL|PLAY|$kind|$seconds"
            }
            "PLAYFILE" -> {
                val name = File(unb64(p.getOrElse(2) { "" })).name
                val file = File(transferDir, name)
                if (!file.isFile) return "ERR|ไม่พบไฟล์เสียงในโฟลเดอร์รับไฟล์"
                stopSound()
                val mp = MediaPlayer()
                mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { stopSound() }
                mp.prepare()
                mp.start()
                player = mp
                return "OK|CTRL|PLAYFILE|" + b64(name)
            }
            "STOP" -> { stopSound(); return "OK|CTRL|STOP" }
        }
        return "ERR|ไม่รู้จักคำสั่งควบคุม: " + p[1]
    }

    /** Remote screen control over LAN through the Accessibility service (PIN-authenticated peers only). */
    private fun remote(context: Context, command: String): String {
        val p = command.split("|")
        val op = p.getOrElse(1) { "" }
        if (op == "SIZE") {
            val m = context.resources.displayMetrics
            return "OK|A11Y|SIZE|" + m.widthPixels + "|" + m.heightPixels
        }
        if (!OmniAccessibility.isConnected) return "ERR|ต้องเปิดบริการการเข้าถึงของ OmniLink บนเครื่องนี้ก่อน"
        val ok = when (op) {
            "TAP" -> OmniAccessibility.tap(p[2].toFloat(), p[3].toFloat())
            "SWIPE" -> OmniAccessibility.swipe(p[2].toFloat(), p[3].toFloat(), p[4].toFloat(), p[5].toFloat(),
                p.getOrElse(6) { "300" }.toLong().coerceIn(50L, 5000L))
            "TEXT" -> OmniAccessibility.typeText(unb64(p[2]))
            "KEY" -> OmniAccessibility.key(p[2])
            "OPEN" -> OmniAccessibility.openTarget(unb64(p[2]))
            else -> return "ERR|ไม่รู้จักคำสั่งควบคุมหน้าจอ: $op"
        }
        return if (ok) "OK|A11Y|$op" else "ERR|คำสั่งควบคุมหน้าจอไม่สำเร็จ"
    }

    private fun stopSound() {
        try { ringtone?.stop() } catch (_: Exception) { }
        ringtone = null
        try { player?.stop(); player?.release() } catch (_: Exception) { }
        player = null
    }

    private fun openSettings(context: Context, page: String): String {
        val action = when (page) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "internet" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIRELESS_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "settings" -> Settings.ACTION_SETTINGS
            else -> return "ERR|ไม่รู้จักหน้าตั้งค่า: $page"
        }
        context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "OK|CTRL|OPEN|$page"
    }
}
