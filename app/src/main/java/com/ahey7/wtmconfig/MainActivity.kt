package com.ahey7.wtmconfig

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

// ============ Transport layer: classic SPP and BLE GATT both look the same to the app ============

interface Link {
    fun write(data: ByteArray)
    fun close()
}

/** Classic Bluetooth serial (SPP / RFCOMM) - e.g. ESP32 "BluetoothSerial", HC-05. */
@SuppressLint("MissingPermission")
class SppLink(
    private val sock: BluetoothSocket,
    private val onData: (ByteArray) -> Unit,
    private val onClosed: () -> Unit
) : Link {
    @Volatile private var closing = false

    fun start() {
        Thread {
            val buf = ByteArray(512)
            try {
                val ins = sock.inputStream
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    onData(buf.copyOf(n))
                }
            } catch (_: Throwable) {}
            if (!closing) onClosed()
        }.start()
    }

    override fun write(data: ByteArray) {
        sock.outputStream.write(data)
        sock.outputStream.flush()
    }

    override fun close() {
        closing = true
        try { sock.close() } catch (_: Exception) {}
    }
}

/**
 * Bluetooth Low Energy (GATT). Uses Nordic UART / HM-10 style UARTs when found,
 * otherwise the first writable + first notifying characteristic of the device.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class GattLink(
    private val ctx: Context,
    private val dev: BluetoothDevice,
    private val onData: (ByteArray) -> Unit,
    private val onClosed: () -> Unit
) : Link {

    companion object {
        private fun u(s: String): UUID = UUID.fromString(s)
        val CCCD: UUID = u("00002902-0000-1000-8000-00805f9b34fb")
        // service, write characteristic, notify characteristic
        val KNOWN = listOf(
            Triple(u("6E400001-B5A3-F393-E0A9-E50E24DCCA9E"),
                   u("6E400002-B5A3-F393-E0A9-E50E24DCCA9E"),
                   u("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")),
            Triple(u("0000FFE0-0000-1000-8000-00805F9B34FB"),
                   u("0000FFE1-0000-1000-8000-00805F9B34FB"),
                   u("0000FFE1-0000-1000-8000-00805F9B34FB"))
        )
    }

    private var gatt: BluetoothGatt? = null
    @Volatile private var tx: BluetoothGattCharacteristic? = null
    private val ready = CountDownLatch(1)
    @Volatile private var failed: String? = null
    @Volatile private var closing = false
    private val writeDone = Semaphore(0)

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (ready.count > 0L) {
                    failed = "disconnected"
                    ready.countDown()
                } else if (!closing) {
                    onClosed()
                }
                try { g.close() } catch (_: Exception) {}
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            var w: BluetoothGattCharacteristic? = null
            var n: BluetoothGattCharacteristic? = null
            for ((s, wu, nu) in KNOWN) {
                val svc = g.getService(s) ?: continue
                w = svc.getCharacteristic(wu)
                n = svc.getCharacteristic(nu)
                if (w != null) break
            }
            if (w == null) {
                for (svc in g.services) {
                    val id = svc.uuid.toString()
                    if (id.startsWith("00001800") || id.startsWith("00001801")) continue
                    for (c in svc.characteristics) {
                        val p = c.properties
                        if (n == null && (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                                    BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) n = c
                        if (w == null && (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) w = c
                    }
                }
            }
            tx = w
            if (w == null) {
                failed = "no writable characteristic"
                ready.countDown()
                return
            }
            val notify = n
            if (notify != null) {
                g.setCharacteristicNotification(notify, true)
                val d = notify.getDescriptor(CCCD)
                if (d != null) {
                    d.value = if ((notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    if (g.writeDescriptor(d)) return   // wait for onDescriptorWrite
                }
            }
            ready.countDown()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ready.countDown()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value
            if (v != null) onData(v.copyOf())
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeDone.release()
        }
    }

    fun connect() {
        gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        if (!ready.await(10, TimeUnit.SECONDS)) {
            close()
            throw IOException("timeout")
        }
        val f = failed
        if (f != null) {
            close()
            throw IOException(f)
        }
    }

    override fun write(data: ByteArray) {
        val g = gatt ?: throw IOException("closed")
        val c = tx ?: throw IOException("no tx")
        val props = c.properties
        val noResp = (props and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 &&
                (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        c.writeType = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        var i = 0
        while (i < data.size) {                       // default BLE payload is 20 bytes
            c.value = data.copyOfRange(i, minOf(i + 20, data.size))
            if (!g.writeCharacteristic(c)) throw IOException("write failed")
            writeDone.tryAcquire(1500, TimeUnit.MILLISECONDS)
            i += 20
        }
    }

    override fun close() {
        closing = true
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
    }
}

// ================================== Activity ==================================

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val EOL = "\r\n"                       // change to "\n" if your firmware needs it
        const val CMD_STATUS = "status"
        const val CMD_SET_TIME = "set time %s"       // %s = yyMMddHHmmss
        const val CMD_SET_INTERVAL = "interval %d"   // %d = minutes
        const val SCAN_MS = 10_000L
    }

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var adapter: BluetoothAdapter? = null

    @Volatile private var link: Link? = null
    private var linkSeq = 0
    private var connecting = false
    private var scanning = false
    private var autoSyncPending = false
    private val rxBuf = StringBuilder()
    private var lastSyncShown = ""
    private var quietUntil = 0L          // hide log of set-time / interval replies until this time
    // if a reply arrives without a line ending, still show it after a short pause
    private val flushRx = Runnable {
        val rest = rxBuf.toString().trim()
        rxBuf.setLength(0)
        if (rest.isNotEmpty()) handleLine(rest)
    }

    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var shown: List<BluetoothDevice> = emptyList()

    private lateinit var spDevices: Spinner
    private lateinit var btnConnect: Button
    private lateinit var btnRefresh: Button
    private lateinit var btnStatus: Button
    private lateinit var btnSync: Button
    private lateinit var btnInterval: Button
    private lateinit var etInterval: EditText
    private lateinit var tvState: TextView
    private lateinit var tvId: TextView
    private lateinit var tvInterval: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvLog: TextView

    // ---- scanning callbacks ----
    private val classicReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != BluetoothDevice.ACTION_FOUND) return
            val d = if (Build.VERSION.SDK_INT >= 33)
                i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            else i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            val name = i.getStringExtra(BluetoothDevice.EXTRA_NAME) ?: d?.name
            if (d != null && name != null) addDevice(d)
        }
    }

    private val leCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name
            if (name != null) addDevice(result.device)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        spDevices = findViewById(R.id.spDevices)
        btnConnect = findViewById(R.id.btnConnect)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnStatus = findViewById(R.id.btnStatus)
        btnSync = findViewById(R.id.btnSync)
        btnInterval = findViewById(R.id.btnInterval)
        etInterval = findViewById(R.id.etInterval)
        tvState = findViewById(R.id.tvState)
        tvId = findViewById(R.id.tvId)
        tvInterval = findViewById(R.id.tvInterval)
        tvTime = findViewById(R.id.tvTime)
        tvLog = findViewById(R.id.tvLog)
        tvLog.movementMethod = ScrollingMovementMethod()

        adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        ContextCompat.registerReceiver(
            this, classicReceiver, IntentFilter(BluetoothDevice.ACTION_FOUND),
            ContextCompat.RECEIVER_EXPORTED
        )
        setConnectedUi(false)

        btnRefresh.setOnClickListener {
            clearMessage()
            ensurePermissionThen(scanPerms()) { found.clear(); loadPaired(); startScan() }
        }
        btnConnect.setOnClickListener {
            if (link != null) disconnect() else ensurePermissionThen(connectPerms()) { connect() }
        }
        spDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                clearMessage()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        btnStatus.setOnClickListener { send(CMD_STATUS) }
        btnSync.setOnClickListener { sendTime() }
        btnInterval.setOnClickListener { updateInterval() }

        ensurePermissionThen(connectPerms()) { loadPaired() }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopScan()
        try { unregisterReceiver(classicReceiver) } catch (_: Exception) {}
        disconnect()
    }

    // ---------- permissions ----------
    private var pendingAction: (() -> Unit)? = null

    private fun connectPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    private fun scanPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun ensurePermissionThen(perms: Array<String>, action: () -> Unit) {
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) action()
        else {
            pendingAction = action
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (res.isNotEmpty() && res.all { it == PackageManager.PERMISSION_GRANTED }) pendingAction?.invoke()
        else toast("Permission required")
        pendingAction = null
    }

    // ---------- device list ----------
    private fun loadPaired() {
        val a = adapter
        if (a == null) { toast("No Bluetooth"); return }
        if (!a.isEnabled) { toast("Turn Bluetooth on"); return }
        a.bondedDevices.forEach { found[it.address] = it }
        refreshSpinner()
    }

    private fun addDevice(d: BluetoothDevice) {
        if (found.put(d.address, d) == null && link == null && !connecting) refreshSpinner()
    }

    private fun refreshSpinner() {
        val cur = shown.getOrNull(spDevices.selectedItemPosition)?.address
        shown = found.values.sortedWith(
            compareBy({ it.bondState != BluetoothDevice.BOND_BONDED }, { it.name ?: "~" })
        )
        val labels = shown.map { d ->
            val tag = when {
                d.bondState == BluetoothDevice.BOND_BONDED -> " · paired"
                d.type == BluetoothDevice.DEVICE_TYPE_LE -> " · BLE"
                else -> ""
            }
            "${d.name ?: "Unnamed"}  (${d.address})$tag"
        }
        spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        val i = shown.indexOfFirst { it.address == cur }
        if (i >= 0) spDevices.setSelection(i)
    }

    private fun startScan() {
        val a = adapter ?: return
        if (!a.isEnabled || scanning) return
        scanning = true
        btnRefresh.text = "Scanning…"
        btnRefresh.isEnabled = false
        try { a.startDiscovery() } catch (_: Throwable) {}
        try { a.bluetoothLeScanner?.startScan(leCallback) } catch (_: Throwable) {}
        ui.postDelayed({ stopScan() }, SCAN_MS)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.cancelDiscovery() } catch (_: Throwable) {}
        try { adapter?.bluetoothLeScanner?.stopScan(leCallback) } catch (_: Throwable) {}
        btnRefresh.text = "Scan devices"
        btnRefresh.isEnabled = link == null && !connecting
    }

    // ---------- connection ----------
    private fun connect() {
        val idx = spDevices.selectedItemPosition
        if (idx < 0 || idx >= shown.size) { toast("Select a device"); return }
        val dev = shown[idx]
        val devName = try { dev.name ?: dev.address } catch (_: Exception) { dev.address }
        stopScan()
        resetInfo()
        connecting = true
        rxBuf.setLength(0)
        tvState.text = "Connecting to $devName…"
        btnConnect.isEnabled = false
        btnRefresh.isEnabled = false
        val id = ++linkSeq
        io.execute {
            try {
                adapter?.cancelDiscovery()
                val l = openLink(dev, id)
                link = l
                ui.post {
                    connecting = false
                    tvState.text = "Connected to $devName"
                    setConnectedUi(true)
                    // Step 1: status  ->  Step 2: set time (triggered when status reply arrives)
                    autoSyncPending = true
                    ui.postDelayed({ send(CMD_STATUS) }, 500)
                    ui.postDelayed({            // fallback if status reply never completes
                        if (autoSyncPending) { autoSyncPending = false; sendTime() }
                    }, 4000)
                }
            } catch (e: Throwable) {
                ui.post {
                    connecting = false
                    tvState.text = "Connection failed"
                    setConnectedUi(false)
                }
            }
        }
    }

    /** Works with classic-serial devices AND BLE devices. */
    private fun openLink(dev: BluetoothDevice, id: Int): Link {
        val onData: (ByteArray) -> Unit = { b -> ui.post { feed(String(b)) } }
        val onClosed: () -> Unit = {
            ui.post {
                if (linkSeq == id && link != null) { disconnect(); tvState.text = "Connection lost" }
            }
        }
        val type = dev.type
        val tryGatt = type != BluetoothDevice.DEVICE_TYPE_CLASSIC
        val trySpp = type != BluetoothDevice.DEVICE_TYPE_LE
        if (trySpp) {
            try {
                return connectSpp(dev, onData, onClosed)
            } catch (t: Throwable) {
                if (!tryGatt) throw t
            }
        }
        val g = GattLink(applicationContext, dev, onData, onClosed)
        g.connect()
        return g
    }

    private fun connectSpp(dev: BluetoothDevice, onData: (ByteArray) -> Unit, onClosed: () -> Unit): Link {
        var last: Throwable? = null
        val attempts = listOf<() -> BluetoothSocket>(
            { dev.createRfcommSocketToServiceRecord(SPP_UUID) },
            { dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            {   // reflection fallback: RFCOMM channel 1
                dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    .invoke(dev, 1) as BluetoothSocket
            }
        )
        for (make in attempts) {
            var sock: BluetoothSocket? = null
            try {
                sock = make()
                sock.connect()
                val l = SppLink(sock, onData, onClosed)
                l.start()
                return l
            } catch (t: Throwable) {
                last = t
                try { sock?.close() } catch (_: Exception) {}
                try { Thread.sleep(300) } catch (_: InterruptedException) {}
            }
        }
        throw IOException(last?.message ?: "could not connect")
    }

    private fun disconnect() {
        val l = link
        link = null
        autoSyncPending = false
        rxBuf.setLength(0)
        try { l?.close() } catch (_: Exception) {}
        setConnectedUi(false)
        tvState.text = "Not connected"
    }

    private fun setConnectedUi(connected: Boolean) {
        btnConnect.isEnabled = true
        btnConnect.text = if (connected) "Disconnect" else "Connect"
        spDevices.isEnabled = !connected
        btnRefresh.isEnabled = !connected && !scanning
        listOf(btnStatus, btnSync, btnInterval, etInterval).forEach { it.isEnabled = connected }
    }

    private fun resetInfo() {
        tvId.text = "ID: —"
        tvInterval.text = "Interval: —"
        tvTime.text = "Time sync: —"
    }

    /** Clears an old error / status text (only when idle). */
    private fun clearMessage() {
        if (link == null && !connecting) {
            tvState.text = "Not connected"
            resetInfo()
        }
    }

    private fun send(cmd: String, silent: Boolean = false) {
        val l = link ?: return
        if (silent) quietUntil = System.currentTimeMillis() + 1500 else log("> $cmd")
        io.execute {
            try {
                l.write((cmd + EOL).toByteArray())
            } catch (e: Throwable) {
                ui.post { toast("Send failed") }
            }
        }
    }

    // ---------- actions ----------
    private fun sendTime() {
        val now = Date()
        lastSyncShown = SimpleDateFormat("dd MMM yyyy HH:mm:ss", Locale.getDefault()).format(now)
        tvTime.text = "Time sync: sending…"
        send(String.format(CMD_SET_TIME, SimpleDateFormat("yyMMddHHmmss", Locale.US).format(now)), silent = true)
    }

    private fun updateInterval() {
        val v = etInterval.text.toString().toIntOrNull()
        if (v == null || v <= 0) { etInterval.error = "Enter minutes (> 0)"; return }
        send(String.format(Locale.US, CMD_SET_INTERVAL, v), silent = true)   // only when Update is tapped
        etInterval.text.clear()                                // clear the input box
        ui.postDelayed({ send(CMD_STATUS) }, 800)              // then re-read the status
    }

    // ---------- parsing ----------
    private fun feed(text: String) {
        rxBuf.append(text)
        var i = rxBuf.indexOf("\n")
        while (i >= 0) {
            val line = rxBuf.substring(0, i).trim()
            rxBuf.delete(0, i + 1)
            if (line.isNotEmpty()) handleLine(line)
            i = rxBuf.indexOf("\n")
        }
        ui.removeCallbacks(flushRx)
        if (rxBuf.isNotEmpty()) ui.postDelayed(flushRx, 400)
    }

    private fun handleLine(line: String) {
        val isStatus = line.startsWith("URL:", true) || line.startsWith("ID:", true) ||
                line.startsWith("Interval:", true)
        val hide = line.startsWith("OK", true) ||
                (System.currentTimeMillis() < quietUntil && !isStatus)
        if (!hide) log(line)
        when {
            line.startsWith("ID:", true) -> tvId.text = "ID: ${line.substringAfter(":").trim()}"
            line.startsWith("Interval:", true) -> {
                val value = line.substringAfter(":").trim()
                tvInterval.text = "Interval: $value"
                if (autoSyncPending) { autoSyncPending = false; sendTime() }
            }
            line.startsWith("OK: Time Set", true) -> {
                tvTime.text = "Time sync: $lastSyncShown"
            }
            line.startsWith("Err", true) -> toast(line)
        }
    }

    private fun log(msg: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        tvLog.append("$t $msg\n")
        tvLog.post {
            val l = tvLog.layout
            if (l != null) tvLog.scrollTo(0, maxOf(l.getLineTop(tvLog.lineCount) - tvLog.height, 0))
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
