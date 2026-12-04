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
import android.text.format.Formatter
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var server: LocalServer? = null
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
        setContent {
            OmniLinkApp(
                pin, deviceId, savedName, localIp(),
                { startServer() }, { stopServer() }, { copyText(it) },
                { saveName(it) }, { requestScreenShare() }, { stopScreenShare() }
            )
        }
    }

    private fun localIp(): String = try {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        Formatter.formatIpAddress(wm.connectionInfo.ipAddress).takeIf { it != "0.0.0.0" } ?: "Connect to Wi-Fi"
    } catch (_: Exception) { "Unavailable" }

    private fun copyText(value: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OmniLink", value))
    }

    private fun saveName(value: String) {
        val clean = value.trim().take(40).ifBlank { "Android device" }
        prefs.edit().putString("device_name", clean).apply()
        server?.deviceName = clean
    }

    private fun startServer() {
        if (server?.running == true) return
        val name = prefs.getString("device_name", android.os.Build.MODEL ?: "Android device") ?: "Android device"
        server = LocalServer(this, pin, deviceId, name).also { it.start() }
    }

    private fun stopServer() { server?.stop(); server = null }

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

    override fun onDestroy() { stopServer(); super.onDestroy() }
}

private class LocalServer(
    private val context: Context,
    private val pin: String,
    private val deviceId: String,
    @Volatile var deviceName: String
) {
    @Volatile var running = false
    private var socketServer: ServerSocket? = null
    private var discoverySocket: DatagramSocket? = null

    fun start() {
        thread(name = "OmniLink-LAN") {
            try {
                socketServer = ServerSocket(43821)
                running = true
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
                        if (!running && socketServer == null) break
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
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())
            fun reply(message: String) {
                output.write((message + "\n").toByteArray(Charsets.UTF_8))
                output.flush()
            }
            try {
                val nonce = ByteArray(24).also { SecureRandom().nextBytes(it) }
                reply("CHALLENGE|" + encodeBytes(nonce))
                val auth = readLine(input).split("|", limit = 2)
                val expected = hmacProof(nonce)
                if (auth.size != 2 || auth[0] != "AUTH" || !MessageDigest.isEqual(auth[1].toByteArray(), expected.toByteArray())) {
                    reply("ERR|Authentication failed")
                    return
                }
                reply("OK|AUTH")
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
                        val target = File(transferDirectory(), name)
                        target.outputStream().buffered().use { fileOut ->
                            var remaining = size
                            val buffer = ByteArray(65536)
                            while (remaining > 0) {
                                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (count < 0) throw IllegalStateException("Unexpected end of file")
                                fileOut.write(buffer, 0, count)
                                remaining -= count
                            }
                        }
                        reply("OK|FILE|" + encode(name))
                    }
                    command == "SCREEN" -> {
                        if (!ScreenProjectionService.active) { reply("ERR|Screen sharing is not active on the phone"); return }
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

@Composable
private fun OmniLinkApp(
    pin: String, deviceId: String, initialName: String, ip: String,
    onStart: () -> Unit, onStop: () -> Unit, onClipboard: (String) -> Unit,
    onSaveName: (String) -> Unit, onStartScreen: () -> Unit, onStopScreen: () -> Unit
) {
    var dark by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(false) }
    var clipText by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(initialName) }
    var notice by remember { mutableStateOf("Ready. Start the local server to connect.") }
    var tab by remember { mutableStateOf(0) }
    var screenActive by remember { mutableStateOf(false) }
    MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF8B9CFF), secondary = androidx.compose.ui.graphics.Color(0xFF62D6C5)) else lightColorScheme()) {
        Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 18.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("OmniLink", style = MaterialTheme.typography.headlineLarge)
                        Text("YOUR DEVICES. ONE LOCAL NETWORK.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Switch(checked = dark, onCheckedChange = { dark = it })
                }
                Spacer(Modifier.height(18.dp))
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, shape = MaterialTheme.shapes.extraLarge) { Spacer(Modifier.size(10.dp)) }
                            Spacer(Modifier.width(9.dp))
                            Text(if (running) "Discoverable on local network" else "Local server stopped", style = MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), label = { Text("Device name") })
                        Button(onClick = { onSaveName(name); notice = "Device name saved." }, modifier = Modifier.fillMaxWidth()) { Text("Save device name") }
                        Spacer(Modifier.height(8.dp))
                        Text("LOCAL ADDRESS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(ip + " : 43821", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        Text("PAIRING PIN", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(pin, style = MaterialTheme.typography.headlineMedium)
                        Text("DEVICE ID  " + deviceId, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                        Spacer(Modifier.height(14.dp))
                        Button(onClick = {
                            if (running) { onStop(); running = false; notice = "Local server stopped." }
                            else { onStart(); running = true; notice = "LAN server started. PCs on the same Wi-Fi can discover this phone." }
                        }, modifier = Modifier.fillMaxWidth()) { Text(if (running) "Stop local connection" else "Start local connection") }
                        Text("Keep OmniLink open while connected. Stop the server when finished.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Overview", "Clipboard", "Screen", "Settings").forEachIndexed { index, label ->
                        FilterChip(selected = tab == index, onClick = { tab = index }, label = { Text(label) })
                    }
                }
                Spacer(Modifier.height(12.dp))
                when (tab) {
                    0 -> {
                        Text("Device overview", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MetricCard("Network", "Direct Wi-Fi", Modifier.weight(1f))
                            MetricCard("Port", "43821", Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        MetricCard("Transfer folder", "Android/OmniLink app downloads", Modifier.fillMaxWidth())
                    }
                    1 -> {
                        Text("Clipboard sharing", style = MaterialTheme.typography.titleLarge)
                        Text("Copy text to the phone clipboard. The connected PC can request clipboard text while OmniLink is open.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                        OutlinedTextField(value = clipText, onValueChange = { clipText = it }, modifier = Modifier.fillMaxWidth(), minLines = 4, label = { Text("Text to copy") })
                        Button(onClick = { onClipboard(clipText); notice = "Copied to this phone's clipboard." }, enabled = clipText.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Copy on this phone") }
                    }
                    2 -> {
                        Text("Screen sharing", style = MaterialTheme.typography.titleLarge)
                        Text("Android shows a system confirmation before any screen content is shared. The PC can view the stream after approval.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp))
                        Button(onClick = { onStartScreen(); notice = "Approve the Android screen-capture prompt to begin." }, modifier = Modifier.fillMaxWidth()) { Text("Start screen sharing") }
                        OutlinedButton(onClick = { onStopScreen(); screenActive = false; notice = "Screen sharing stopped." }, modifier = Modifier.fillMaxWidth()) { Text("Stop screen sharing") }
                    }
                    else -> {
                        Text("Privacy & connection", style = MaterialTheme.typography.titleLarge)
                        Text("LAN traffic is direct and does not use a cloud relay. Pairing uses a six-digit PIN. Do not expose port 43821 to the public internet.", modifier = Modifier.padding(top = 8.dp))
                        Text("Screen sharing requires explicit Android consent. System-wide Wi-Fi, Bluetooth and device settings are not controllable by an ordinary app.", modifier = Modifier.padding(top = 8.dp))
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(20.dp))
                Text("OMNILINK  •  LOCAL-FIRST DEVICE ECOSYSTEM", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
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
