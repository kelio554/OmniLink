package app.omnilink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.OpenableColumns
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioAttributes
import android.text.format.Formatter
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("omnilink", MODE_PRIVATE) }
    private val pin: String by lazy {
        prefs.getString("pin", null) ?: (100000..999999).random().toString().also {
            prefs.edit().putString("pin", it).apply()
        }
    }
    private val deviceId: String by lazy {
        prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }
    private val audioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        launchCaptureConsent()
    }
    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenProjectionService::class.java)
            serviceIntent.putExtra(ScreenProjectionService.EXTRA_RESULT_CODE, result.resultCode)
            serviceIntent.putExtra(ScreenProjectionService.EXTRA_RESULT_DATA, result.data)
            startForegroundService(serviceIntent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val savedName = prefs.getString("device_name", android.os.Build.MODEL ?: "Android device") ?: "Android device"
        startServer()
        setContent {
            OmniLinkApp(
                pin, deviceId, savedName, localIp(), LanServerService.isRunning,
                { startServer() }, { stopServer() }, { copyText(it) },
                { saveName(it) }, { requestScreenShare() }, { stopScreenShare() }
            )
        }
    }

    private fun localIp(): String = try {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        Formatter.formatIpAddress(wm.connectionInfo.ipAddress).takeIf { it != "0.0.0.0" } ?: "เชื่อมต่อ Wi-Fi"
    } catch (_: Exception) { "ไม่พร้อมใช้งาน" }

    private fun copyText(value: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Pegasus", value))
    }

    private fun saveName(value: String) {
        val clean = value.trim().take(40).ifBlank { "Android device" }
        prefs.edit().putString("device_name", clean).apply()
        LanServerService.updateDeviceName(clean)
    }

    private fun startServer() {
        if (LanServerService.isRunning) return
        startForegroundService(Intent(this, LanServerService::class.java).setAction(LanServerService.ACTION_START))
    }

    private fun stopServer() {
        stopService(Intent(this, LanServerService::class.java))
    }

    private fun requestScreenShare() {
        launchCaptureConsent()
    }

    private fun launchCaptureConsent() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
        captureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun stopScreenShare() {
        startService(Intent(this, ScreenProjectionService::class.java).setAction(ScreenProjectionService.ACTION_STOP))
    }

    override fun onDestroy() { super.onDestroy() }
}

internal class LocalServer(
    private val context: Context,
    private val pin: String,
    private val deviceId: String,
    @Volatile var deviceName: String
) {
    @Volatile var running = false
    private var socketServer: ServerSocket? = null
    private var discoverySocket: DatagramSocket? = null
    private val authFailures = ConcurrentHashMap<String, Pair<Int, Long>>()

    fun start() {
        socketServer = ServerSocket(43821)
        running = true
        thread(name = "Pegasus-LAN") {
            try {
                while (running) {
                    val client = socketServer?.accept() ?: break
                    thread(name = "Pegasus-client") { handle(client) }
                }
            } catch (_: Exception) { running = false }
        }
        thread(name = "Pegasus-discovery") {
            try {
                discoverySocket = DatagramSocket(43822)
                val buffer = ByteArray(256)
                while (true) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    discoverySocket?.soTimeout = 1000
                    try {
                        discoverySocket?.receive(packet)
                        if (String(packet.data, 0, packet.length, Charsets.UTF_8).trim() == "OMNILINK_DISCOVER") {
                            val response = ("OMNILINK|1|43821|" + deviceId + "|" + encode(deviceName)).toByteArray(Charsets.UTF_8)
                            discoverySocket?.send(DatagramPacket(response, response.size, packet.address, packet.port))
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        if (!running) break
                    }
                }
            } catch (_: Exception) { }
        }
    }

    fun stop() {
        running = false
        try { socketServer?.close() } catch (_: Exception) { }
        try { discoverySocket?.close() } catch (_: Exception) { }
        socketServer = null
    }

    private fun encode(value: String): String =
        Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun encodeBytes(value: ByteArray): String =
        Base64.encodeToString(value, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun hmacProof(nonce: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return encodeBytes(mac.doFinal(nonce))
    }

    private fun decode(value: String): String =
        String(Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)

    private fun readLine(input: InputStream): String {
        val out = StringBuilder()
        while (out.length < 8192) {
            val b = input.read()
            if (b < 0 || b == 10) break
            if (b != 13) out.append(b.toChar())
        }
        return out.toString()
    }

    private fun readExact(input: InputStream, length: Int): ByteArray {
        require(length in 0..1000000) { "Invalid text size" }
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(data, offset, length - offset)
            if (count < 0) throw IllegalStateException("Unexpected end of data")
            offset += count
        }
        return data
    }

    private fun transferDirectory(): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "Pegasus").apply { mkdirs() }

    private fun listTransferFiles(): List<File> =
        transferDirectory().listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15000
            var input: InputStream = BufferedInputStream(s.getInputStream())
            var output: java.io.OutputStream = BufferedOutputStream(s.getOutputStream())
            fun reply(message: String) {
                output.write((message + "\n").toByteArray(Charsets.UTF_8))
                output.flush()
            }
            try {
                val peerIp = s.inetAddress.hostAddress ?: "unknown"
                val now = System.currentTimeMillis()
                val previous = authFailures[peerIp]
                if (previous != null && now - previous.second < 60000L && previous.first >= 5) {
                    reply("ERR|Too many authentication attempts; wait one minute")
                    return
                }
                val nonce = ByteArray(24).also { SecureRandom().nextBytes(it) }
                reply("CHALLENGE|" + encodeBytes(nonce))
                val auth = readLine(input).split("|", limit = 2)
                val expected = hmacProof(nonce)
                if (auth.size != 2 || auth[0] != "AUTH" || !MessageDigest.isEqual(auth[1].toByteArray(), expected.toByteArray())) {
                    val count = if (previous == null || now - previous.second >= 60000L) 1 else previous.first + 1
                    authFailures[peerIp] = Pair(count, if (previous == null || now - previous.second >= 60000L) now else previous.second)
                    reply("ERR|Authentication failed")
                    return
                }
                authFailures.remove(peerIp)
                reply("OK|AUTH")
                val receiveKey = SecureRecordKeys.derive(pin, nonce, "client-to-server")
                val sendKey = SecureRecordKeys.derive(pin, nonce, "server-to-client")
                input = BufferedInputStream(SecureRecordInputStream(input, receiveKey))
                output = BufferedOutputStream(SecureRecordOutputStream(output, sendKey))
                val command = readLine(input)
                if (command != "SCREEN" && command != "PING" && command != "STATUS") {
                    reply("ERR|Pegasus is configured for screen viewing only")
                    return
                }
                when {
                    command == "PING" -> reply("OK|PONG")
                    command == "STATUS" -> {
                        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                        val battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                        val batteryIntent = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                        val state = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                        val charging = state == BatteryManager.BATTERY_STATUS_CHARGING || state == BatteryManager.BATTERY_STATUS_FULL
                        val stat = StatFs(Environment.getDataDirectory().path)
                        val ip = try {
                            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                            Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
                        } catch (_: Exception) { "unknown" }
                        val fields = listOf(encode(deviceName), battery.toString(), (stat.availableBytes / 1048576L).toString(),
                            (stat.totalBytes / 1048576L).toString(), charging.toString(), android.os.Build.VERSION.SDK_INT.toString(), ip)
                        reply("OK|STATUS|" + fields.joinToString("|"))
                    }
                    command == "GETAVATAR" -> {
                        val avatar = DeviceControl.avatarBytes(context)
                        reply("OK|AVATAR|" + avatar.size)
                        output.write(avatar)
                        output.flush()
                    }
                    command == "INFO" || command.startsWith("CTRL|") || command.startsWith("A11Y|") -> {
                        reply(DeviceControl.execute(context, command, transferDirectory()))
                    }
                    command == "CLIP" || command == "SETCLIP" -> {
                        val length = readLine(input).toIntOrNull() ?: -1
                        if (length !in 0..1000000) { reply("ERR|Invalid text size"); return }
                        val text = readExact(input, length).toString(Charsets.UTF_8)
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("Pegasus", text))
                        reply("OK|CLIP")
                    }
                    command == "GETCLIP" -> {
                        try {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = if (clipboard.hasPrimaryClip() && clipboard.primaryClip!!.itemCount > 0)
                                clipboard.primaryClip!!.getItemAt(0).coerceToText(context).toString() else ""
                            val bytes = text.toByteArray(Charsets.UTF_8)
                            reply("OK|CLIP|" + bytes.size)
                            output.write(bytes)
                            output.flush()
                        } catch (e: Exception) { reply("ERR|Clipboard access denied: " + (e.message ?: "restricted")) }
                    }
                    command == "LISTFILES" -> {
                        val files = listTransferFiles()
                        reply("OK|LIST|" + files.size)
                        files.forEach { reply(encode(it.name) + "|" + it.length() + "|" + it.lastModified()) }
                    }
                    command.startsWith("GETFILE|") -> {
                        val requested = try { decode(command.substringAfter("|")) } catch (_: Exception) { "" }
                        val file = listTransferFiles().firstOrNull { it.name == requested }
                        if (file == null) { reply("ERR|File not found"); return }
                        reply("OK|FILE|" + file.length() + "|" + encode(file.name))
                        file.inputStream().buffered().use { it.copyTo(output, 65536) }
                        output.flush()
                    }
                    command == "FILE" -> {
                        val meta = readLine(input).split("|", limit = 2)
                        if (meta.size != 2) { reply("ERR|Invalid file metadata"); return }
                        val name = File(meta[0]).name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifBlank { "received_file" }
                        val size = meta[1].toLongOrNull() ?: -1L
                        if (size !in 0..(1024L * 1024L * 1024L)) { reply("ERR|Invalid file size"); return }
                        val directory = transferDirectory()
                        var target = File(directory, name)
                        val stem = File(name).nameWithoutExtension
                        val extension = File(name).extension.let { if (it.isBlank()) "" else ".$it" }
                        var suffix = 1
                        while (target.exists()) { target = File(directory, "$stem ($suffix)$extension"); suffix++ }
                        val temporary = File(directory, ".${target.name}.${UUID.randomUUID()}.partial")
                        try {
                            temporary.outputStream().buffered().use { fileOut ->
                                var remaining = size
                                val buffer = ByteArray(65536)
                                while (remaining > 0) {
                                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                    if (count < 0) throw IllegalStateException("Unexpected end of file")
                                    if (count == 0) continue
                                    fileOut.write(buffer, 0, count)
                                    remaining -= count
                                }
                                fileOut.flush()
                            }
                            java.nio.file.Files.move(temporary.toPath(), target.toPath())
                        } finally { try { temporary.delete() } catch (_: Exception) { } }
                        reply("OK|FILE|" + encode(target.name))
                    }
                    command.startsWith("AUDIO_IN|") -> {
                        val parts = command.split("|")
                        if (parts.size != 4) { reply("ERR|Invalid audio format"); return }
                        val sampleRate = parts[1].toIntOrNull() ?: 0
                        val channels = parts[2].toIntOrNull() ?: 0
                        val encodingBits = parts[3].toIntOrNull() ?: 0
                        if (sampleRate !in 8000..96000 || channels !in 1..2 || encodingBits !in listOf(16, 32)) {
                            reply("ERR|Unsupported audio format"); return
                        }
                        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                        val encoding = if (encodingBits == 32) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
                        val format = AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(channelMask).setEncoding(encoding).build()
                        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(8192)
                        val track = AudioTrack.Builder()
                            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                            .setAudioFormat(format)
                            .setBufferSizeInBytes(minBuffer * 2)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build()
                        if (track.state != AudioTrack.STATE_INITIALIZED) { track.release(); reply("ERR|Audio output unavailable"); return }
                        reply("OK|AUDIO_IN")
                        s.soTimeout = 0
                        try {
                            track.play()
                            while (running && !s.isClosed) {
                                val header = ByteArray(4)
                                val first = input.read()
                                if (first < 0) break
                                header[0] = first.toByte()
                                val remaining = readExact(input, 3)
                                remaining.copyInto(header, 1)
                                val length = ByteBuffer.wrap(header).int
                                if (length == 0) break
                                if (length !in 1..262144 || length % (channels * (encodingBits / 8)) != 0) throw IllegalStateException("Invalid audio packet size")
                                val payload = readExact(input, length)
                                var offset = 0
                                while (offset < payload.size) {
                                    val written = if (encodingBits == 32) {
                                        val floatBuffer = ByteBuffer.wrap(payload, offset, payload.size - offset).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
                                        val floats = FloatArray(floatBuffer.remaining())
                                        floatBuffer.get(floats)
                                        track.write(floats, 0, floats.size, AudioTrack.WRITE_BLOCKING) * 4
                                    } else {
                                        track.write(payload, offset, payload.size - offset, AudioTrack.WRITE_BLOCKING)
                                    }
                                    if (written <= 0) break
                                    offset += written
                                }
                            }
                        } finally {
                            try { track.pause(); track.flush(); track.stop() } catch (_: Exception) { }
                            track.release()
                        }
                    }
                    command == "SCREEN" -> {
                        if (!ScreenProjectionService.active) { reply("ERR|ยังไม่ได้เปิดแชร์หน้าจอบนโทรศัพท์"); return }
                        ScreenProjectionService.audioQueue.clear()
                        reply("OK|SCREEN")
                        var lastFrame: ByteArray? = null
                        while (!s.isClosed && running) {
                            val frame = ScreenProjectionService.latestFrame
                            if (frame != null && frame !== lastFrame) {
                                output.write(byteArrayOf('V'.code.toByte()))
                                output.write(ByteBuffer.allocate(4).putInt(frame.size).array())
                                output.write(frame)
                                output.flush()
                                lastFrame = frame
                            }
                            val audio = ScreenProjectionService.audioQueue.poll()
                            if (audio != null) {
                                output.write(byteArrayOf('A'.code.toByte()))
                                output.write(ByteBuffer.allocate(4).putInt(audio.size).array())
                                output.write(audio)
                                output.flush()
                            }
                            Thread.sleep(15)
                        }
                    }
                    else -> reply("ERR|Unknown command")
                }
            } catch (e: Exception) {
                try { reply("ERR|" + (e.message ?: "Connection error").take(150)) } catch (_: Exception) { }
            }
        }
    }
}

private fun loadSavedPeers(context: Context): List<SavedPeer> {
    return try {
        val prefs = context.getSharedPreferences("omnilink", Context.MODE_PRIVATE)
        val encrypted = prefs.getString("saved_peers_secure", null)
        val raw = if (encrypted != null) PeerSecretStore.decrypt(encrypted) else prefs.getString("saved_peers", "[]") ?: "[]"
        val array = JSONArray(raw)
        val peers = (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val name = item.optString("name")
            val ip = item.optString("ip")
            val pin = item.optString("pin")
            val id = item.optString("deviceId")
            if (ip.isBlank() || pin.length != 6 || !pin.all(Char::isDigit)) null else SavedPeer(name.ifBlank { ip }, ip, pin, id)
        }
        if (encrypted == null && peers.isNotEmpty()) saveSavedPeers(context, peers)
        peers
    } catch (_: Exception) { emptyList() }
}

private fun saveSavedPeers(context: Context, peers: List<SavedPeer>) {
    val array = JSONArray()
    peers.forEach { peer -> array.put(JSONObject().put("name", peer.name).put("ip", peer.ip).put("pin", peer.pin).put("deviceId", peer.deviceId)) }
    val prefs = context.getSharedPreferences("omnilink", Context.MODE_PRIVATE)
    prefs.edit().putString("saved_peers_secure", PeerSecretStore.encrypt(array.toString())).remove("saved_peers").apply()
}

@Composable
private fun OmniLinkApp(
    pin: String, deviceId: String, initialName: String, ip: String, initialRunning: Boolean,
    onStart: () -> Unit, onStop: () -> Unit, onClipboard: (String) -> Unit,
    onSaveName: (String) -> Unit, onStartScreen: () -> Unit, onStopScreen: () -> Unit
) {
    var running by remember { mutableStateOf(initialRunning) }
    var sharing by remember { mutableStateOf(ScreenProjectionService.active) }
    var notice by remember { mutableStateOf("เชื่อมต่อโทรศัพท์กับ Wi-Fi แล้วเปิด Pegasus บน Windows") }
    var name by remember { mutableStateOf(initialName) }
    LaunchedEffect(Unit) {
        while (true) {
            running = LanServerService.isRunning
            sharing = ScreenProjectionService.active
            delay(700)
        }
    }
    MaterialTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Pegasus", style = MaterialTheme.typography.headlineLarge)
                Text("แชร์หน้าจอโทรศัพท์ไปยัง Windows แบบเรียลไทม์",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(28.dp))
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp)) {
                        Text("รหัสจับคู่", style = MaterialTheme.typography.titleMedium)
                        Text(pin, style = MaterialTheme.typography.headlineLarge)
                        Text("IP: $ip", style = MaterialTheme.typography.bodyMedium)
                        Text("ชื่ออุปกรณ์: $name", style = MaterialTheme.typography.bodySmall)
                        Text("Device ID: $deviceId", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Spacer(Modifier.height(18.dp))
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp)) {
                        Text(if (running) "พร้อมรับการเชื่อมต่อ" else "หยุดบริการอยู่",
                            style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = {
                                if (running) { onStop(); running = false }
                                else { onStart(); running = true }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (running) "หยุดบริการ" else "เริ่มบริการ") }
                    }
                }
                Spacer(Modifier.height(18.dp))
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp)) {
                        Text("การแชร์หน้าจอ", style = MaterialTheme.typography.titleMedium)
                        Text(if (sharing) "กำลังแชร์หน้าจอ" else "ยังไม่ได้แชร์หน้าจอ",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = {
                                if (sharing) onStopScreen()
                                else onStartScreen()
                                notice = if (sharing) "หยุดแชร์หน้าจอแล้ว" else "Android จะแสดงหน้าต่างขออนุญาตก่อนแชร์"
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(if (sharing) "หยุดแชร์หน้าจอ" else "เริ่มแชร์หน้าจอ") }
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(notice, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(12.dp))
                Text("ใช้เครือข่าย Wi-Fi เดียวกันกับ Windows • แชร์เฉพาะภาพ ไม่มีเสียง",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun MetricCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(5.dp))
            Text(value, style = MaterialTheme.typography.titleMedium)
        }
    }
}
