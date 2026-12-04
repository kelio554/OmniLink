package app.omnilink

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

data class Device(val name: String, val platform: String, val status: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { OmniLinkApp() }
    }
}

@Composable
fun OmniLinkApp() {
    var dark by remember { mutableStateOf(true) }
    var selectedTab by remember { mutableStateOf("Devices") }
    var scanning by remember { mutableStateOf(false) }
    val devices = remember { mutableStateListOf<Device>() }
    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
        Scaffold { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text("OmniLink", style = MaterialTheme.typography.headlineMedium)
                        Text("Local device ecosystem", style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Dark")
                        Switch(checked = dark, onCheckedChange = { dark = it })
                    }
                }
                Spacer(Modifier.height(24.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Devices", "Tools", "Settings").forEach { tab ->
                        FilterChip(selected = selectedTab == tab, onClick = { selectedTab = tab }, label = { Text(tab) })
                    }
                }
                Spacer(Modifier.height(16.dp))
                when (selectedTab) {
                    "Devices" -> {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text("Nearby devices", style = MaterialTheme.typography.titleLarge)
                                Text("Pair once with Bluetooth, then connect over local Wi-Fi.")
                                Spacer(Modifier.height(12.dp))
                                Button(onClick = { scanning = !scanning }) { Text(if (scanning) "Stop discovery" else "Find devices") }
                                if (scanning) Text("Discovery engine is not enabled in this preview build.")
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        if (devices.isEmpty()) Text("No paired devices yet.", modifier = Modifier.padding(8.dp))
                        LazyColumn { items(devices) { d ->
                            ListItem(headlineContent = { Text(d.name) }, supportingContent = { Text("${d.platform} • ${d.status}") })
                        } }
                    }
                    "Tools" -> {
                        listOf("File transfer", "Screen sharing", "Clipboard", "Remote audio", "Group actions").forEach {
                            ListItem(headlineContent = { Text(it) }, supportingContent = { Text("Available after a secure device connection is established.") })
                        }
                    }
                    else -> {
                        Text("Connection", style = MaterialTheme.typography.titleLarge)
                        Text("Local network only. No cloud relay.")
                        Spacer(Modifier.height(12.dp))
                        Text("Privacy and permissions")
                        Text("Android will request Bluetooth, nearby-device, and screen-capture permissions only when those features are implemented and used.")
                    }
                }
            }
        }
    }
}
