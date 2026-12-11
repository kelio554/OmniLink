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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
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
        clipboard.setPrimaryClip(ClipData.newPlainText("OmniLink", value))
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
        if (android.os.Build.VERSION.SDK_INT >= 29 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            audioPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        } else {
            launchCaptureConsent()
        }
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
        thread(name = "OmniLink-LAN") {
            try {
                while (running) {
                    val client = socketServer?.accept() ?: break
                    thread(name = "OmniLink-client") { handle(client) }
                }
            } catch (_: Exception) { running = false }
        }
        thread(name = "OmniLink-discovery") {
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
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "OmniLink").apply { mkdirs() }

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
                    command == "INFO" || command.startsWith("CTRL|") -> {
                        reply(DeviceControl.execute(context, command, transferDirectory()))
                    }
                    command == "CLIP" || command == "SETCLIP" -> {
                        val length = readLine(input).toIntOrNull() ?: -1
                        if (length !in 0..1000000) { reply("ERR|Invalid text size"); return }
                        val text = readExact(input, length).toString(Charsets.UTF_8)
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("OmniLink", text))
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
    var dark by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(initialRunning) }
    var clipText by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(initialName) }
    var notice by remember { mutableStateOf("พร้อมใช้งาน กดเริ่มให้เครื่องอื่นค้นพบอุปกรณ์นี้") }
    var tab by remember { mutableStateOf(0) }
    var screenActive by remember { mutableStateOf(false) }
    var accessibilityReady by remember { mutableStateOf(OmniAccessibility.isConnected) }
    var bridgeReady by remember { mutableStateOf(LanServerService.isBridgeRunning) }
    var peerIp by remember { mutableStateOf("") }
    var peerPin by remember { mutableStateOf("") }
    var peerNotice by remember { mutableStateOf("ยังไม่ได้เชื่อมต่ออุปกรณ์อื่น") }
    var peerBusy by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var discoveredPeers by remember { mutableStateOf(emptyList<DiscoveredPeer>()) }
    var savedPeers by remember { mutableStateOf(loadSavedPeers(context)) }
    var pendingFileTargets by remember { mutableStateOf(emptyList<SavedPeer>()) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val targets = pendingFileTargets
        if (uri != null && targets.isNotEmpty()) {
            peerBusy = true
            thread {
                val result = try {
                    var displayName = "shared_file"
                    var fileSize = -1L
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIndex >= 0) displayName = cursor.getString(nameIndex) ?: displayName
                            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) fileSize = cursor.getLong(sizeIndex)
                        }
                    }
                    if (fileSize < 0) {
                        val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
                        fileSize = descriptor?.use { it.length } ?: -1L
                    }
                    if (fileSize < 0) throw IllegalStateException("อ่านขนาดไฟล์ไม่ได้ ลองเลือกไฟล์จากตัวจัดการไฟล์อื่น")
                    if (fileSize > 1024L * 1024L * 1024L) throw IllegalStateException("ไฟล์ใหญ่เกิน 1 GB")
                    var sent = 0
                    val errors = mutableListOf<String>()
                    targets.forEach { target ->
                        try {
                            val stream = context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("เปิดไฟล์ไม่ได้")
                            stream.use { PeerClient.sendFile(target.ip, target.pin, displayName, it, fileSize) }
                            sent++
                        } catch (e: Exception) { errors.add(target.name + ": " + (e.message ?: "ผิดพลาด")) }
                    }
                    "ส่งไฟล์ " + displayName + " สำเร็จ " + sent + "/" + targets.size + " เครื่อง" +
                        if (errors.isEmpty()) "" else " • " + errors.joinToString("; ")
                } catch (e: Exception) { "ส่งไฟล์ไม่สำเร็จ: " + (e.message ?: "ผิดพลาด") }
                android.os.Handler(android.os.Looper.getMainLooper()).post { peerNotice = result; peerBusy = false }
            }
        }
    }
    var remoteBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var remoteScreenSession by remember { mutableStateOf<PeerScreenSession?>(null) }
    var remoteScreenStatus by remember { mutableStateOf("ยังไม่ได้รับหน้าจอจากอุปกรณ์อื่น") }
    var remoteFileTarget by remember { mutableStateOf<SavedPeer?>(null) }
    var remoteFiles by remember { mutableStateOf(emptyList<RemotePeerFile>()) }
    var remoteFileStatus by remember { mutableStateOf("ยังไม่ได้เรียกดูไฟล์จากอุปกรณ์อื่น") }

    val scanAndConnect: () -> Unit = {
        if (!peerBusy) {
            peerBusy = true
            peerNotice = "กำลังค้นหาและเชื่อมต่ออุปกรณ์ที่จับคู่ไว้โดยอัตโนมัติ…"
            val knownPeers = savedPeers.toList()
            thread(name = "OmniLink-AutoDiscovery") {
                val found = try { PeerDiscovery.scan(context).filterNot { it.deviceId == deviceId } } catch (_: Exception) { emptyList() }
                val refreshed = knownPeers.map { known ->
                    val discovered = found.firstOrNull { (known.deviceId.isNotBlank() && it.deviceId == known.deviceId) || it.ip == known.ip }
                    if (discovered == null) known else known.copy(name = discovered.name, ip = discovered.ip, deviceId = discovered.deviceId)
                }
                var online = 0
                val states = mutableListOf<String>()
                refreshed.forEach { target ->
                    try {
                        val response = PeerClient.request(target.ip, target.pin, "STATUS")
                        val fields = response.split("|")
                        if (fields.size >= 9 && fields[0] == "OK" && fields[1] == "STATUS") {
                            val remoteName = String(Base64.decode(fields[2], Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
                            online++
                            states.add("$remoteName ออนไลน์")
                        } else states.add(target.name + " ตอบกลับไม่ถูกต้อง")
                    } catch (_: Exception) { states.add(target.name + " ออฟไลน์") }
                }
                val unknownCount = found.count { peer -> refreshed.none { it.deviceId == peer.deviceId || it.ip == peer.ip } }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    discoveredPeers = found
                    savedPeers = refreshed
                    saveSavedPeers(context, refreshed)
                    peerNotice = "พบ ${found.size} เครื่อง • อัตโนมัติออนไลน์ $online/${refreshed.size} เครื่อง • เครื่องใหม่รอ PIN $unknownCount เครื่อง"
                    if (states.isNotEmpty()) peerNotice += "\n" + states.joinToString(" • ")
                    peerBusy = false
                }
            }
        }
    }

    val latestScan = rememberUpdatedState(scanAndConnect)
    LaunchedEffect(Unit) {
        running = true
        notice = "เปิดบริการรับการเชื่อมต่อแล้ว กำลังค้นหาอุปกรณ์ที่จับคู่ไว้"
        latestScan.value()
        while (true) {
            delay(30_000)
            latestScan.value()
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            accessibilityReady = OmniAccessibility.isConnected
            bridgeReady = LanServerService.isBridgeRunning
            delay(1_000)
        }
    }

    DisposableEffect(Unit) {
        onDispose { remoteScreenSession?.stop() }
    }

    val colors = if (dark) {
        darkColorScheme(
            primary = androidx.compose.ui.graphics.Color(0xFFAAB8FF),
            onPrimary = androidx.compose.ui.graphics.Color(0xFF171D38),
            primaryContainer = androidx.compose.ui.graphics.Color(0xFF29345D),
            onPrimaryContainer = androidx.compose.ui.graphics.Color(0xFFE1E6FF),
            secondary = androidx.compose.ui.graphics.Color(0xFF76DCCB),
            background = androidx.compose.ui.graphics.Color(0xFF0D1118),
            surface = androidx.compose.ui.graphics.Color(0xFF151B25),
            surfaceVariant = androidx.compose.ui.graphics.Color(0xFF1D2633),
            onSurface = androidx.compose.ui.graphics.Color(0xFFEDF1FA),
            onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFFADB8CA),
            outline = androidx.compose.ui.graphics.Color(0xFF68758A)
        )
    } else {
        lightColorScheme(
            primary = androidx.compose.ui.graphics.Color(0xFF4659B8),
            onPrimary = androidx.compose.ui.graphics.Color.White,
            primaryContainer = androidx.compose.ui.graphics.Color(0xFFE2E7FF),
            onPrimaryContainer = androidx.compose.ui.graphics.Color(0xFF18265F),
            secondary = androidx.compose.ui.graphics.Color(0xFF087F73),
            background = androidx.compose.ui.graphics.Color(0xFFF4F6FA),
            surface = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
            surfaceVariant = androidx.compose.ui.graphics.Color(0xFFE9EDF4),
            onSurface = androidx.compose.ui.graphics.Color(0xFF1A202B),
            onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFF586477),
            outline = androidx.compose.ui.graphics.Color(0xFF7C8798)
        )
    }
    MaterialTheme(
        colorScheme = colors,
        shapes = androidx.compose.material3.Shapes(
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(26.dp)
        )
    ) {
        Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 22.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            modifier = Modifier.size(48.dp),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("OL", color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
                            }
                        }
                        Spacer(Modifier.width(13.dp))
                        Column {
                            Text("OmniLink", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                            Text("อุปกรณ์ทั้งหมดของคุณ ในเครือข่ายเดียวกัน", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                        }
                    }
                    Switch(checked = dark, onCheckedChange = { dark = it })
                }
                Spacer(Modifier.height(18.dp))
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth(),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                ) {
                    Column(Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                color = if (running) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline,
                                shape = MaterialTheme.shapes.extraLarge
                            ) { Spacer(Modifier.size(10.dp)) }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                if (running) "เปิดให้ค้นพบในเครือข่ายแล้ว" else "หยุดการเชื่อมต่อแล้ว",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("ชื่ออุปกรณ์") })
                        Button(onClick = { onSaveName(name); notice = "บันทึกชื่ออุปกรณ์แล้ว" }, modifier = Modifier.fillMaxWidth()) { Text("บันทึกชื่ออุปกรณ์") }
                        Spacer(Modifier.height(8.dp))
                        Text("ที่อยู่เครือข่าย", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(ip + " : 43821", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        Text("รหัสจับคู่", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(pin, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text("รหัสอุปกรณ์  " + deviceId, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                        Spacer(Modifier.height(14.dp))
                        Button(onClick = {
                            if (running) { onStop(); running = false; notice = "หยุดบริการเครือข่ายแล้ว" }
                            else { onStart(); running = true; notice = "เริ่มบริการเครือข่ายเบื้องหลังแล้ว" }
                        }, modifier = Modifier.fillMaxWidth()) { Text(if (running) "หยุดการเชื่อมต่อ" else "เริ่มการเชื่อมต่อ") }
                        Text("บริการเครือข่ายทำงานเบื้องหลังได้ และหยุดได้จากปุ่มด้านบน", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text("เชื่อมต่ออุปกรณ์อื่น", style = MaterialTheme.typography.titleLarge)
                        Text("ค้นหาอุปกรณ์ใน Wi-Fi เดียวกัน หรือกรอก IP และ PIN ด้วยตนเอง", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(enabled = !peerBusy, onClick = scanAndConnect) { Text(if (peerBusy) "กำลังค้นหา/เชื่อมต่อ…" else "ค้นหาและเชื่อมต่ออัตโนมัติ") }
                        discoveredPeers.forEach { found ->
                            TextButton(onClick = { peerIp = found.ip; peerNotice = "เลือก ${found.name} แล้ว กรุณาใส่ PIN" }) {
                                Text("${found.name}  •  ${found.ip}")
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(value = peerIp, onValueChange = { peerIp = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("IP อุปกรณ์ปลายทาง") }, placeholder = { Text("เช่น 192.168.1.20") })
                        OutlinedTextField(value = peerPin, onValueChange = { peerPin = it.filter { ch -> ch.isDigit() }.take(6) }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("PIN 6 หลักของปลายทาง") })
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = peerIp.isNotBlank() && peerPin.length == 6, onClick = {
                                val discovered = discoveredPeers.firstOrNull { it.ip == peerIp.trim() }
                                val target = SavedPeer(discovered?.name ?: peerIp.trim(), peerIp.trim(), peerPin, discovered?.deviceId ?: "")
                                savedPeers = (savedPeers.filterNot { it.ip == target.ip } + target)
                                saveSavedPeers(context, savedPeers)
                                peerNotice = "บันทึก ${target.name} แล้ว (${savedPeers.size} เครื่อง)"
                            }) { Text("เพิ่มในรายการอุปกรณ์") }
                            Button(enabled = !peerBusy && peerIp.isNotBlank() && peerPin.length == 6, onClick = {
                                peerBusy = true
                                peerNotice = "กำลังตรวจสอบการเชื่อมต่อ…"
                                thread {
                                    val result = try {
                                        val response = PeerClient.request(peerIp.trim(), peerPin, "STATUS")
                                        val fields = response.split("|")
                                        if (fields.size >= 9 && fields[0] == "OK" && fields[1] == "STATUS") {
                                            val remoteName = String(Base64.decode(fields[2], Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
                                            "เชื่อมต่อกับ " + remoteName + " สำเร็จ • Android/ระบบ " + fields[7]
                                        } else response
                                    } catch (e: Exception) { "ผิดพลาด: " + (e.message ?: "เชื่อมต่อไม่สำเร็จ") }
                                    android.os.Handler(android.os.Looper.getMainLooper()).post { peerNotice = result; peerBusy = false }
                                }
                            }) { Text("ทดสอบการเชื่อมต่อ") }
                            OutlinedButton(enabled = !peerBusy && peerIp.isNotBlank() && peerPin.length == 6 && clipText.isNotEmpty(), onClick = {
                                peerBusy = true
                                thread {
                                    val result = try { PeerClient.request(peerIp.trim(), peerPin, "SETCLIP", clipText.toByteArray(Charsets.UTF_8)); "ส่งข้อความไปยังอุปกรณ์แล้ว" } catch (e: Exception) { "ผิดพลาด: " + (e.message ?: "ส่งไม่สำเร็จ") }
                                    android.os.Handler(android.os.Looper.getMainLooper()).post { peerNotice = result; peerBusy = false }
                                }
                            }) { Text("ส่งข้อความไปปลายทาง") }
                            OutlinedButton(enabled = !peerBusy && peerIp.isNotBlank() && peerPin.length == 6, onClick = {
                                val targetName = discoveredPeers.firstOrNull { it.ip == peerIp.trim() }?.name ?: peerIp.trim()
                                pendingFileTargets = listOf(SavedPeer(targetName, peerIp.trim(), peerPin))
                                filePicker.launch(arrayOf("*/*"))
                            }) { Text("เลือกไฟล์ส่ง") }
                            OutlinedButton(enabled = !peerBusy && savedPeers.isNotEmpty(), onClick = {
                                pendingFileTargets = savedPeers
                                filePicker.launch(arrayOf("*/*"))
                            }) { Text("ส่งไฟล์ไปทุกเครื่อง") }
                        }
                        if (savedPeers.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text("อุปกรณ์ที่บันทึก (${savedPeers.size})", style = MaterialTheme.typography.titleMedium)
                            savedPeers.forEach { target ->
                                Column(Modifier.fillMaxWidth()) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${target.name} • ${target.ip}", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                        TextButton(onClick = {
                                            savedPeers = savedPeers.filterNot { it.ip == target.ip }
                                            saveSavedPeers(context, savedPeers)
                                        }) { Text("ลบ") }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        TextButton(enabled = !peerBusy, onClick = {
                                            peerBusy = true
                                            thread {
                                                val result = try { PeerClient.getClipboard(target.ip, target.pin) } catch (e: Exception) { null }
                                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                                    if (result != null) { clipText = result; onClipboard(result); peerNotice = "รับคลิปบอร์ดจาก ${target.name} แล้ว" }
                                                    else peerNotice = "รับคลิปบอร์ดจาก ${target.name} ไม่สำเร็จ"
                                                    peerBusy = false
                                                }
                                            }
                                        }) { Text("รับคลิปบอร์ด") }
                                        TextButton(enabled = !peerBusy, onClick = {
                                            peerBusy = true
                                            thread {
                                                val result = try { PeerClient.listFiles(target.ip, target.pin) to null } catch (e: Exception) { null to e.message }
                                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                                    remoteFileTarget = target
                                                    remoteFiles = result.first ?: emptyList()
                                                    remoteFileStatus = result.second?.let { "เรียกดูไฟล์ไม่สำเร็จ: $it" } ?: "พบ ${remoteFiles.size} ไฟล์ใน ${target.name}"
                                                    peerBusy = false
                                                }
                                            }
                                        }) { Text("ดูไฟล์") }
                                    }
                                }
                            }
                            if (remoteFileTarget != null) {
                                Spacer(Modifier.height(8.dp))
                                Text("ไฟล์จาก ${remoteFileTarget!!.name}", style = MaterialTheme.typography.titleMedium)
                                Text(remoteFileStatus, style = MaterialTheme.typography.bodySmall)
                                remoteFiles.forEach { remoteFile ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(remoteFile.name + " • " + android.text.format.Formatter.formatFileSize(context, remoteFile.size), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                        TextButton(enabled = !peerBusy, onClick = {
                                            val target = remoteFileTarget ?: return@TextButton
                                            peerBusy = true
                                            thread {
                                                val result = try {
                                                    val directory = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "OmniLink").apply { mkdirs() }
                                                    val safeName = File(remoteFile.name).name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifBlank { "downloaded_file" }
                                                    val destination = File(directory, safeName)
                                                    destination.outputStream().buffered().use { PeerClient.downloadFile(target.ip, target.pin, remoteFile.name, it) }
                                                    "ดาวน์โหลด ${destination.name} แล้ว: ${destination.absolutePath}"
                                                } catch (e: Exception) { "ดาวน์โหลดไม่สำเร็จ: " + (e.message ?: "ผิดพลาด") }
                                                android.os.Handler(android.os.Looper.getMainLooper()).post { remoteFileStatus = result; peerNotice = result; peerBusy = false }
                                            }
                                        }) { Text("ดาวน์โหลด") }
                                    }
                                }
                            }
                            OutlinedButton(enabled = !peerBusy && clipText.isNotEmpty(), onClick = {
                                val targets = savedPeers
                                peerBusy = true
                                thread {
                                    var sent = 0
                                    val errors = mutableListOf<String>()
                                    targets.forEach { target ->
                                        try {
                                            PeerClient.request(target.ip, target.pin, "SETCLIP", clipText.toByteArray(Charsets.UTF_8))
                                            sent++
                                        } catch (e: Exception) { errors.add(target.name + ": " + (e.message ?: "ผิดพลาด")) }
                                    }
                                    val summary = "ส่งสำเร็จ $sent/${targets.size} เครื่อง" + if (errors.isEmpty()) "" else " • " + errors.joinToString("; ")
                                    android.os.Handler(android.os.Looper.getMainLooper()).post { peerNotice = summary; peerBusy = false }
                                }
                            }) { Text("ส่งข้อความไปทุกเครื่อง") }
                        }
                        Text(peerNotice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("ภาพรวม", "คลิปบอร์ด", "หน้าจอ", "ตั้งค่า").forEachIndexed { index, label ->
                        FilterChip(selected = tab == index, onClick = { tab = index }, label = { Text(label) })
                    }
                }
                Spacer(Modifier.height(12.dp))
                when (tab) {
                    0 -> {
                        Text("ภาพรวมอุปกรณ์", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MetricCard("เครือข่าย", "Wi-Fi โดยตรง", Modifier.weight(1f))
                            MetricCard("พอร์ต", "43821", Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        MetricCard("โฟลเดอร์รับไฟล์", "พื้นที่จัดเก็บของ OmniLink", Modifier.fillMaxWidth())
                    }
                    1 -> {
                        Text("แชร์คลิปบอร์ด", style = MaterialTheme.typography.titleLarge)
                        Text("ส่งข้อความไปยังคลิปบอร์ดของอุปกรณ์นี้ หรือส่งไปยังอุปกรณ์ที่เชื่อมต่อ", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                        OutlinedTextField(value = clipText, onValueChange = { clipText = it }, modifier = Modifier.fillMaxWidth(), minLines = 4, label = { Text("ข้อความที่ต้องการส่ง") })
                        Button(onClick = { onClipboard(clipText); notice = "คัดลอกลงคลิปบอร์ดเครื่องนี้แล้ว" }, enabled = clipText.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("คัดลอกลงเครื่องนี้") }
                    }
                    2 -> {
                        Text("แชร์และรับชมหน้าจอ", style = MaterialTheme.typography.titleLarge)
                        Text("แชร์หน้าจอเครื่องนี้ หรือรับชมหน้าจอ Windows/Android ที่จับคู่ไว้", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                        Button(onClick = { onStartScreen(); screenActive = true; notice = "กรุณาอนุญาตการจับภาพหน้าจอและเสียง" }, enabled = !screenActive, modifier = Modifier.fillMaxWidth()) { Text("แชร์หน้าจอเครื่องนี้") }
                        OutlinedButton(onClick = { onStopScreen(); screenActive = false; notice = "หยุดแชร์หน้าจอแล้ว" }, enabled = screenActive, modifier = Modifier.fillMaxWidth()) { Text("หยุดแชร์หน้าจอเครื่องนี้") }
                        Spacer(Modifier.height(12.dp))
                        Text("รับชมจากอุปกรณ์ที่จับคู่", style = MaterialTheme.typography.titleMedium)
                        savedPeers.forEach { target ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(target.name, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    remoteScreenSession?.stop()
                                    remoteBitmap = null
                                    remoteScreenStatus = "กำลังเชื่อมต่อหน้าจอ ${target.name}…"
                                    val handler = android.os.Handler(android.os.Looper.getMainLooper())
                                    remoteScreenSession = PeerScreenSession(target, { frame ->
                                        handler.post { remoteBitmap = frame; remoteScreenStatus = "กำลังรับภาพจาก ${target.name}" }
                                    }, { message -> handler.post { remoteScreenStatus = message } })
                                }) { Text("ดูหน้าจอ") }
                            }
                        }
                        OutlinedButton(onClick = {
                            remoteScreenSession?.stop()
                            remoteScreenSession = null
                            remoteBitmap = null
                            remoteScreenStatus = "หยุดรับชมแล้ว"
                        }, enabled = remoteScreenSession != null, modifier = Modifier.fillMaxWidth()) { Text("หยุดรับชมระยะไกล") }
                        Text(remoteScreenStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                        remoteBitmap?.let { frame ->
                            Image(bitmap = frame.asImageBitmap(), contentDescription = "หน้าจออุปกรณ์ระยะไกล", modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp), contentScale = ContentScale.Fit)
                        }
                    }
                    else -> {
                        Text("ความเป็นส่วนตัวและการเชื่อมต่อ", style = MaterialTheme.typography.titleLarge)
                        Text("เมื่อเปิดแอป ระบบจะเปิดบริการรับการเชื่อมต่อ ค้นหาอุปกรณ์ และเชื่อมต่อกับอุปกรณ์ที่จับคู่ไว้โดยอัตโนมัติ", modifier = Modifier.padding(top = 8.dp))
                        Text("รายการอุปกรณ์และ PIN ถูกเข้ารหัสด้วย Android Keystore ข้อมูล TCP หลังจับคู่ใช้ AES-256-GCM อุปกรณ์ใหม่ต้องยืนยัน PIN 6 หลักหนึ่งครั้ง", modifier = Modifier.padding(top = 8.dp))
                        Text("PIN 6 หลักยังเสี่ยงต่อการเดาแบบออฟไลน์ ควรใช้เฉพาะ Wi-Fi ส่วนตัวที่เชื่อถือได้ การค้นหาจะเผยชื่อและรหัสอุปกรณ์ในเครือข่าย", modifier = Modifier.padding(top = 8.dp))
                        Text("การแชร์หน้าจอต้องได้รับอนุญาตจาก Android แอปทั่วไปไม่สามารถควบคุม Wi-Fi และ Bluetooth ได้อย่างอิสระ", modifier = Modifier.padding(top = 8.dp))
                        Spacer(Modifier.height(16.dp))
                        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.padding(16.dp)) {
                                Text("Termux / MCP Remote Control", style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    if (bridgeReady) "Bridge: ทำงานอยู่ที่ 127.0.0.1:43823"
                                    else "Bridge: ยังไม่พร้อม — ปิดแล้วเปิดบริการเครือข่ายใหม่",
                                    color = if (bridgeReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                )
                                Text(
                                    if (accessibilityReady) "Accessibility: เปิดใช้งานแล้ว"
                                    else "Accessibility: ยังไม่ได้เปิด",
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    onClick = {
                                        context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("เปิดการตั้งค่า Accessibility") }
                                OutlinedButton(
                                    onClick = { tab = 2 },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("ไปที่หน้าการแชร์หน้าจอ") }
                                Text(
                                    "เปิดบริการ OmniLink ในหน้าการช่วยเหลือพิเศษ และอนุญาตการแชร์หน้าจอ จากนั้นกลับไป Termux แล้วใช้คำสั่ง: omnilink pair",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                                Text(
                                    "Bridge รับเฉพาะการเชื่อมต่อจาก 127.0.0.1 ไม่เปิดพอร์ตควบคุมให้เครื่องอื่นใน Wi-Fi เข้าถึง",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(20.dp))
                Text("OMNILINK • ระบบเชื่อมต่ออุปกรณ์ภายในเครือข่าย", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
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
