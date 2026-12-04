package app.omnilink

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Base64
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Information a device in pairing mode hands out over Bluetooth LE so the peer can finish pairing over Wi-Fi. */
data class BlePairInfo(val deviceId: String, val name: String, val ip: String, val port: Int, val pin: String)

/**
 * Bluetooth LE bootstrap pairing.
 *
 * A device that the user put into pairing mode advertises [SERVICE_UUID] for [WINDOW_MS] and exposes one readable
 * GATT characteristic holding its Wi-Fi endpoint and pairing PIN. Other devices scan for the service, read it and
 * then pair and talk over Wi-Fi/TCP (the normal encrypted Pegasus transport) with no manual typing.
 * Outside the pairing window nothing is advertised and the characteristic answers CLOSED.
 */
@SuppressLint("MissingPermission")
object BlePairing {
    val SERVICE_UUID: UUID = UUID.fromString("6f6d6e69-6c69-6e6b-7065-676173757301")
    val CHAR_UUID: UUID = UUID.fromString("6f6d6e69-6c69-6e6b-7065-676173757302")
    const val WINDOW_MS = 120_000L
    private const val PORT = 43821

    private val main = Handler(Looper.getMainLooper())
    private var gattServer: BluetoothGattServer? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var closeTask: Runnable? = null
    @Volatile var windowOpenUntil: Long = 0L
        private set
    val isWindowOpen: Boolean get() = System.currentTimeMillis() < windowOpenUntil

    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasPermissions(context: Context): Boolean = requiredPermissions().all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun adapter(context: Context) =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun isBluetoothOn(context: Context): Boolean = try { adapter(context)?.isEnabled == true } catch (_: Exception) { false }

    private fun b64(text: String) =
        Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun unb64(text: String) = String(Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)

    fun localIpv4(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedByDescending { it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress ?: ""
    } catch (_: Exception) { "" }

    private fun payload(context: Context): ByteArray {
        if (!isWindowOpen) return "CLOSED".toByteArray()
        val prefs = context.getSharedPreferences("omnilink", Context.MODE_PRIVATE)
        val pin = prefs.getString("pin", null) ?: return "CLOSED".toByteArray()
        val id = prefs.getString("device_id", "") ?: ""
        val name = prefs.getString("device_name", Build.MODEL ?: "Android") ?: "Android"
        return ("PEGASUS|1|" + id + "|" + b64(name) + "|" + localIpv4() + "|" + PORT + "|" + pin).toByteArray(Charsets.UTF_8)
    }

    /** Opens the pairing window: advertise and serve the pairing characteristic for [WINDOW_MS]. */
    @Synchronized
    fun openWindow(context: Context): Boolean {
        val app = context.applicationContext
        if (!hasPermissions(app)) return false
        val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        val adapter = manager.adapter ?: return false
        if (!adapter.isEnabled) return false
        closeWindowInternal()
        val server = manager.openGattServer(app, object : BluetoothGattServerCallback() {
            override fun onCharacteristicReadRequest(
                device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
            ) {
                val data = payload(app)
                val slice = if (offset >= data.size) ByteArray(0) else data.copyOfRange(offset, data.size)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                if (offset == 0 && data.size > 6) main.postDelayed({ closeWindow() }, 4000)
            }
        }) ?: return false
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            // Require an encrypted Bluetooth link. The six-digit Wi-Fi PIN must never be readable
            // by an unauthenticated nearby BLE scanner.
            BluetoothGattCharacteristic(
                CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
            )
        )
        server.addService(service)
        gattServer = server
        val advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) { closeWindowInternal(); return false }
        val callback = object : AdvertiseCallback() {}
        advertiser.startAdvertising(
            AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(true).setTimeout(0).build(),
            AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(SERVICE_UUID)).build(),
            callback
        )
        advertiseCallback = callback
        windowOpenUntil = System.currentTimeMillis() + WINDOW_MS
        val task = Runnable { closeWindow() }
        closeTask = task
        main.postDelayed(task, WINDOW_MS)
        return true
    }

    @Synchronized
    fun closeWindow() { closeWindowInternal() }

    private fun closeWindowInternal() {
        windowOpenUntil = 0L
        closeTask?.let { main.removeCallbacks(it) }
        closeTask = null
        try {
            val cb = advertiseCallback
            val ctxAdapter = gattServerAdapter
            if (cb != null) ctxAdapter?.bluetoothLeAdvertiser?.stopAdvertising(cb)
        } catch (_: Exception) { }
        advertiseCallback = null
        try { gattServer?.close() } catch (_: Exception) { }
        gattServer = null
    }

    private val gattServerAdapter get() = android.bluetooth.BluetoothAdapter.getDefaultAdapter()

    /** Scans for devices in pairing mode and reads their pairing info. Blocking; call from a worker thread. */
    fun discover(context: Context, scanMs: Long = 4000L, skipIds: Set<String> = emptySet()): List<BlePairInfo> {
        val app = context.applicationContext
        if (!hasPermissions(app)) return emptyList()
        val adapter = adapter(app) ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        val scanner = adapter.bluetoothLeScanner ?: return emptyList()
        val devices = ConcurrentHashMap<String, BluetoothDevice>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { devices[result.device.address] = result.device }
            override fun onBatchScanResults(results: MutableList<ScanResult>) { results.forEach { devices[it.device.address] = it.device } }
        }
        try {
            scanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                callback
            )
            Thread.sleep(scanMs)
        } catch (_: Exception) {
        } finally {
            try { scanner.stopScan(callback) } catch (_: Exception) { }
        }
        val found = linkedMapOf<String, BlePairInfo>()
        for (device in devices.values) {
            val info = parse(readInfo(app, device)) ?: continue
            if (info.deviceId in skipIds) continue
            found[info.deviceId] = info
        }
        return found.values.toList()
    }

    fun parse(text: String?): BlePairInfo? {
        if (text == null) return null
        val p = text.split("|")
        if (p.size != 7 || p[0] != "PEGASUS" || p[1] != "1") return null
        val port = p[5].toIntOrNull() ?: return null
        if (p[4].isBlank() || p[6].length != 6 || !p[6].all(Char::isDigit)) return null
        val name = try { unb64(p[3]) } catch (_: Exception) { "Pegasus device" }
        return BlePairInfo(p[2], name, p[4], port, p[6])
    }

    private fun readInfo(context: Context, device: BluetoothDevice): String? {
        val latch = CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    // The payload includes the endpoint and PIN. Negotiate a large MTU before reading it.
                    // Accessing the encrypted characteristic also causes Android to establish a bonded,
                    // encrypted BLE link when these devices have not been bonded yet.
                    val requested = try { gatt.requestMtu(512) } catch (_: Exception) { false }
                    if (!requested) gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    latch.countDown()
                }
            }
            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                gatt.discoverServices()
            }
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val ch = gatt.getService(SERVICE_UUID)?.getCharacteristic(CHAR_UUID)
                if (status == BluetoothGatt.GATT_SUCCESS && ch != null) gatt.readCharacteristic(ch) else latch.countDown()
            }
            @Deprecated("Used on API < 33")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && result.get() == null) result.set(characteristic.value?.toString(Charsets.UTF_8))
                latch.countDown()
            }
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) result.set(value.toString(Charsets.UTF_8))
                latch.countDown()
            }
        }
        val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try { latch.await(8, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
        try { gatt.disconnect(); gatt.close() } catch (_: Exception) { }
        return result.get()
    }
}
