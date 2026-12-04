package app.omnilink

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.net.wifi.WifiManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var server: LocalServer? = null
    private val pin = (100000..999999).random().toString()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { OmniLinkApp(pin, localIp(), { startServer() }, { stopServer() }, { copyText(it) }) }
    }

    private fun localIp(): String = try {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        Formatter.formatIpAddress(wm.connectionInfo.ipAddress).takeIf { it != "0.0.0.0" } ?: "Connect to Wi-Fi"
    } catch (_: Exception) { "Unavailable" }

    private fun copyText(value: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OmniLink", value))
    }

    private fun startServer() {
        if (server?.running == true) return
        server = LocalServer(this, pin).also { it.start() }
    }

    private fun stopServer() { server?.stop(); server = null }

    override fun onDestroy() { stopServer(); super.onDestroy() }
}

private class LocalServer(private val context: Context, private val pin: String) {
    @Volatile var running = false
    private var socketServer: ServerSocket? = null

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
    }

    fun stop() { running = false; try { socketServer?.close() } catch (_: Exception) { } }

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
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(data, offset, length - offset)
            if (count < 0) throw IllegalStateException("Unexpected end of data")
            offset += count
        }
        return data
    }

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
                val auth = readLine(input).split("|", limit = 2)
                if (auth.size != 2 || auth[0] != "AUTH" || auth[1] != pin) {
                    reply("ERR|Authentication failed")
                    return
                }
                reply("OK|AUTH")
                when (readLine(input)) {
                    "STATUS" -> {
                        val battery = (context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                        val stat = StatFs(Environment.getDataDirectory().path)
                        reply("OK|STATUS|$battery|${stat.availableBytes / (1024L * 1024L)}")
                    }
                    "CLIP" -> {
                        val length = readLine(input).toIntOrNull() ?: 0
                        if (length !in 0..100000) { reply("ERR|Invalid text size"); return }
                        val text = readExact(input, length).toString(Charsets.UTF_8)
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("OmniLink", text))
                        reply("OK|CLIP")
                    }
                    "FILE" -> {
                        val meta = readLine(input).split("|", limit = 2)
                        if (meta.size != 2) { reply("ERR|Invalid file metadata"); return }
                        val name = File(meta[0]).name.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120)
                        val size = meta[1].toLongOrNull() ?: -1L
                        if (size !in 0..(1024L * 1024L * 1024L)) { reply("ERR|Invalid file size"); return }
                        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "OmniLink").apply { mkdirs() }
                        val target = File(dir, name)
                        target.outputStream().use { fileOut ->
                            var remaining = size
                            val buffer = ByteArray(65536)
                            while (remaining > 0) {
                                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (count < 0) throw IllegalStateException("Unexpected end of file")
                                fileOut.write(buffer, 0, count)
                                remaining -= count
                            }
                        }
                        reply("OK|FILE|$name")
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
private fun OmniLinkApp(pin: String, ip: String, onStart: () -> Unit, onStop: () -> Unit, onClipboard: (String) -> Unit) {
    var dark by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(false) }
    var clipText by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("Ready to connect on your local network.") }
    var tab by remember { mutableStateOf(0) }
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
                Spacer(Modifier.height(22.dp))
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(color = if (running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, shape = MaterialTheme.shapes.extraLarge) { Spacer(Modifier.size(10.dp)) }
                            Spacer(Modifier.width(9.dp))
                            Text(if (running) "Device is discoverable" else "Device is offline", style = MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.height(14.dp))
                        Text("LOCAL ADDRESS", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$ip : 43821", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(12.dp))
                        Text("PAIRING PIN", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(pin, style = MaterialTheme.typography.headlineMedium)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = {
                            if (running) { onStop(); running = false; notice = "Local server stopped." }
                            else { onStart(); running = true; notice = "Local server started on port 43821." }
                        }, modifier = Modifier.fillMaxWidth()) { Text(if (running) "Stop local connection" else "Start local connection") }
                        Text("Keep this screen open while connected. Pairing is protected by this app PIN.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Overview", "Clipboard", "Settings").forEachIndexed { index, label ->
                        FilterChip(selected = tab == index, onClick = { tab = index }, label = { Text(label) })
                    }
                }
                Spacer(Modifier.height(14.dp))
                when (tab) {
                    0 -> {
                        Text("Device overview", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MetricCard("Network", "Local Wi-Fi", Modifier.weight(1f))
                            MetricCard("Port", "43821", Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        MetricCard("Connection mode", "Direct · No cloud relay", Modifier.fillMaxWidth())
                    }
                    1 -> {
                        Text("Send clipboard to this phone", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(value = clipText, onValueChange = { clipText = it }, modifier = Modifier.fillMaxWidth(), minLines = 4, label = { Text("Text to copy") })
                        Button(onClick = { onClipboard(clipText); notice = "Copied to this phone's clipboard." }, enabled = clipText.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Copy on this phone") }
                    }
                    else -> {
                        Text("Privacy & connection", style = MaterialTheme.typography.titleLarge)
                        Text("OmniLink communicates directly over your private Wi-Fi network. It does not use a cloud relay.", modifier = Modifier.padding(top = 8.dp))
                        Text("Only start the local server when you intend to connect. Stop it when finished.", modifier = Modifier.padding(top = 8.dp))
                    }
                }
                Spacer(Modifier.height(18.dp))
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(24.dp))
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
