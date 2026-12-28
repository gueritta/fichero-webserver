package com.lj.ficherostudio

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Pont BLE natif (BluetoothGatt) exposé au JS sous `window.AndroidBle`.
 *
 * Compense l'absence de `navigator.bluetooth` dans les WebView Android :
 * même protocole que `webBleTransport.ts` (service ff00, ff01 notify, ff02 write,
 * ff03 credit/MTU).
 *
 * `pick()` lance un SCAN BLE (BluetoothLeScanner — pas `startDiscovery()` qui ne
 * voit pas les noms BLE), puis affiche une boîte de dialogue listant les appareils
 * trouvés (FICHERO_6181_BLE en tête). L'utilisateur choisit → connectGatt.
 */
class BleBridge(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notify1: BluetoothGattCharacteristic? = null
    private var notify3: BluetoothGattCharacteristic? = null

    private val queue = ConcurrentLinkedQueue<ByteArray>()
    private val descQueue = ArrayDeque<BluetoothGattDescriptor>()
    private var descIndex = 0
    private var descCount = 0
    @Volatile private var writing = false
    @Volatile private var connected = false
    @Volatile private var ready = false
    @Volatile private var lastError: String? = null
    @Volatile private var pickedName: String? = null

    /** résultats du scan : adresse -> (nom, rssi) */
    private val found = LinkedHashMap<String, Pair<String, Int>>()
    private var scanning = false

    // ---- appels JS ----------------------------------------------------

    @JavascriptInterface
    fun isAvailable(): Boolean = true

    /** Compteurs de diagnostic, lisibles depuis le JS (`AndroidBle.diag()`). */
    private var cccOk = 0
    private var notifFf01 = 0
    private var notifFf03 = 0
    private var mtuSeen = -1

    @JavascriptInterface
    fun diag(): String = JSONObject()
        .put("connected", connected)
        .put("ready", ready)
        .put("ccc", cccOk)
        .put("n01", notifFf01)
        .put("n03", notifFf03)
        .put("mtu", mtuSeen)
        .put("err", lastError ?: "")
        .put("dev", pickedName ?: "")
        .toString()

    @JavascriptInterface
    fun isConnected(): Boolean = connected

    @JavascriptInterface
    fun isReady(): Boolean = ready

    @JavascriptInterface
    fun deviceName(): String? = pickedName

    @JavascriptInterface
    fun error(): String? = lastError

    /**
     * Démarre un scan BLE et ouvre le sélecteur d'appareil.
     * Renvoie true tout de suite ; le JS attend ensuite isReady().
     */
    @JavascriptInterface
    fun pick(): Boolean {
        lastError = null
        ready = false
        connected = false
        val a = adapter
        if (a == null || !a.isEnabled) { lastError = "Bluetooth off"; return false }
        val scanner = a.bluetoothLeScanner
        if (scanner == null) { lastError = "BLE scanner unavailable"; return false }

        found.clear()
        scanning = true
        main.post {
            try {
                scanner.startScan(null, ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb)
                // après 6 s, on montre le sélecteur avec ce qu'on a
                main.postDelayed({
                    if (scanning) { stopScan(); showChooser() }
                }, 6000)
            } catch (e: Exception) {
                lastError = e.message
            }
        }
        return true
    }

    private fun stopScan() {
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Exception) {}
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device
            val nm = (result.scanRecord?.deviceName ?: dev.name ?: "").trim()
            val rssi = result.rssi
            val key = dev.address
            if (!found.containsKey(key) || (found[key]?.second ?: -999) < rssi) {
                found[key] = Pair(nm, rssi)
                // auto-connect si le nom du FICHERO est là (pas d'attente du dialogue)
                if (nm.contains("FICHERO", true) || nm.contains("6181", true)) {
                    if (scanning) {
                        stopScan()
                        main.post { connectTo(dev) }
                    }
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            lastError = "scan failed ($errorCode)"
            scanning = false
            main.post { showChooser() }
        }
    }

    private fun showChooser() {
        if (found.isEmpty()) {
            // sans résultat : proposer les appareils appairés
            val bonded = try { adapter?.bondedDevices?.toList() ?: emptyList() } catch (e: Exception) { emptyList() }
            if (bonded.isEmpty()) {
                lastError = "No BLE device found"
                return
            }
            chooseFrom(bonded.map { it to (it.name ?: it.address) })
            return
        }
        // tri : FICHERO d'abord, puis RSSI
        val list = found.entries.sortedWith(
            compareByDescending<Map.Entry<String, Pair<String, Int>>> {
                it.value.first.contains("FICHERO", true) || it.value.first.contains("6181", true)
            }.thenByDescending { it.value.second }
        )
        chooseFrom(list.map { entry ->
            val dev = adapter?.getRemoteDevice(entry.key)
            dev to "${entry.value.first.ifEmpty { "?" }}  (${entry.value.second} dBm)"
        }.filter { it.first != null }.map { it.first!! to it.second })
    }

    private fun chooseFrom(items: List<Pair<BluetoothDevice, String>>) {
        val labels = items.map { it.second }.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("Choose printer")
            .setItems(labels) { _, which ->
                val dev = items[which].first
                connectTo(dev)
            }
            .setOnCancelListener { lastError = "No FICHERO device was chosen." }
            .show()
    }

    /** Déclenché quand l'utilisateur a choisi un appareil (ou auto-connect). */
    fun connectTo(device: BluetoothDevice) {
        pickedName = try { device.name ?: device.address } catch (e: Exception) { device.address }
        Log.i(TAG, "connectTo ${pickedName} ${device.address}")
        gatt?.disconnect(); gatt?.close(); gatt = null
        ready = false; connected = false
        attempt = 0
        lastError = null
        // The printer does NOT need pairing, and a stale/partial bond is a common
        // cause of status 133. Drop the bond before connecting (async -> wait).
        var wait = 0L
        try {
            if (device.bondState == BluetoothDevice.BOND_BONDED) {
                Log.i(TAG, "removing stale bond before connect")
                device.javaClass.getMethod("removeBond").invoke(device)
                wait = 1500L
            }
        } catch (e: Exception) { Log.w(TAG, "removeBond failed: ${e.message}") }
        if (wait > 0) main.postDelayed({ connectAttempt(device) }, wait)
        else connectAttempt(device)
    }

    private var attempt = 0
    private var currentDevice: BluetoothDevice? = null

    private fun connectAttempt(device: BluetoothDevice) {
        currentDevice = device
        gatt?.close()
        // 1st attempts: direct (like nRF Connect). Last attempt: autoConnect=true —
        // NOTES.md shows the host plugin connects with auto_connect:true on this printer.
        val auto = attempt >= 2
        Log.i(TAG, "connectGatt transport=LE autoConnect=$auto attempt=$attempt")
        gatt = device.connectGatt(ctx, auto, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun retryConnect() {
        val dev = currentDevice ?: return
        attempt++
        if (attempt > 3) { lastError = "connect failed after retries (133)"; return }
        Log.i(TAG, "retry connect, attempt $attempt")
        main.postDelayed({ connectAttempt(dev) }, 600L + attempt * 400L)
    }

    @JavascriptInterface
    fun pairedNames(): String {
        val a = adapter ?: return "[]"
        return try {
            JSONArray(a.bondedDevices.map { it.name ?: it.address }).toString()
        } catch (e: Exception) { "[]" }
    }

    @JavascriptInterface
    fun connectByName(name: String): Boolean {
        val a = adapter ?: return false
        val dev = a.bondedDevices.firstOrNull {
            (it.name ?: "").contains(name, true) || it.address.equals(name, true)
        } ?: run { lastError = "device not paired"; return false }
        connectTo(dev)
        return true
    }

    @JavascriptInterface
    fun write(hex: String): Boolean {
        val bytes = hexToBytes(hex) ?: return false
        queue.add(bytes)
        pump()
        return true
    }

    @JavascriptInterface
    fun disconnect() {
        connected = false; ready = false
        stopScan()
        gatt?.disconnect(); gatt?.close(); gatt = null
    }

    // ---- GATT ---------------------------------------------------------

    private fun pump() {
        if (writing) return
        val g = gatt ?: return
        val c = writeChar ?: return
        val next = queue.poll() ?: return
        writing = true
        try {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            c.value = next
            val ok = g.writeCharacteristic(c)
            if (!ok) { writing = false; return }
            // For WRITE_TYPE_NO_RESPONSE Android often does NOT call onCharacteristicWrite.
            // Never wait forever: schedule the next pump anyway (the callback cancels it
            // by simply calling pump() again, which returns early if still writing).
            main.postDelayed({
                if (writing) {
                    writing = false
                    pump()
                }
            }, 20L)
        } catch (e: Exception) {
            writing = false
        }
    }

    private fun writeNextDescriptor(g: BluetoothGatt) {
        val d = descQueue.removeFirstOrNull()
        if (d == null) { connected = true; ready = true; return }
        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val ok = g.writeDescriptor(d)
        if (!ok) {
            // fallback: don't hang waiting for a callback that never comes
            descIndex++
            if (descIndex >= descCount) { connected = true; ready = true }
            else writeNextDescriptor(g)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                g.discoverServices()
            } else {
                connected = false; ready = false
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    lastError = "connect status $status"
                    Log.i(TAG, "connect failed status $status (state $newState)")
                    try { g.close() } catch (_: Exception) {}
                    // 133 = GATT_ERROR: usually transient / stale GATT cache. Retry with backoff.
                    retryConnect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(UUID.fromString(SERVICE)) ?: run {
                lastError = "service ff00 not found"; return
            }
            writeChar = svc.getCharacteristic(UUID.fromString(FF02))
            notify1 = svc.getCharacteristic(UUID.fromString(FF01))
            notify3 = svc.getCharacteristic(UUID.fromString(FF03))
            g.setCharacteristicNotification(notify1, true)
            g.setCharacteristicNotification(notify3, true)
            // IMPORTANT: do NOT call requestMtu here — it races with the CCC writes below
            // and on many stacks makes writeDescriptor silently fail (no CCC reaches the
            // printer → no notify → no credit/MTU). requestMtu is deferred until after
            // the descriptors are written.
            val ccc = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
            val d1 = notify1!!.descriptors.firstOrNull { it.uuid == ccc }
            val d3 = notify3!!.descriptors.firstOrNull { it.uuid == ccc }
            descQueue.clear()
            if (d1 != null) descQueue.add(d1)
            if (d3 != null) descQueue.add(d3)
            descCount = descQueue.size
            if (descCount == 0) { connected = true; ready = true; return }
            writeNextDescriptor(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) cccOk++
            descIndex++
            Log.i(TAG, "descriptor written idx=$descIndex/$descCount status=$status")
            if (descIndex >= descCount) {
                connected = true
                ready = true
                // now that notifications are on, ask for a bigger MTU (harmless if ignored)
                try { g.requestMtu(185) } catch (_: Exception) {}
            } else {
                writeNextDescriptor(g)
            }
        }

        @SuppressLint("NewApi")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val u = c.uuid.toString().lowercase()
            // The full UUID ends in `34fb`; match the embedded short form (ff01/ff03).
            if (u.contains("ff01")) notifFf01++
            else if (u.contains("ff03")) {
                notifFf03++
                if (value.isNotEmpty() && value[0] == 0x02.toByte() && value.size >= 3) {
                    mtuSeen = (value[1].toInt() and 0xff) or ((value[2].toInt() and 0xff) shl 8)
                }
            }
            emitNotification(c.uuid, value)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writing = false
            pump()
        }
    }

    private fun emitNotification(uuid: UUID, value: ByteArray) {
        val hex = bytesToHex(value)
        val js = "window.__ficheroBleNotify && window.__ficheroBleNotify('$uuid','$hex')"
        main.post { MainActivity.emitJs(js) }
    }

    companion object {
        private const val TAG = "FicheroBle"
        private const val SERVICE = "0000ff00-0000-1000-8000-00805f9b34fb"
        private const val FF01 = "0000ff01-0000-1000-8000-00805f9b34fb"
        private const val FF02 = "0000ff02-0000-1000-8000-00805f9b34fb"
        private const val FF03 = "0000ff03-0000-1000-8000-00805f9b34fb"

        fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
        fun hexToBytes(h: String): ByteArray? = try {
            ByteArray(h.length / 2) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (e: Exception) { null }
    }
}
