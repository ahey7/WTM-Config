package com.ahey7.wtmconfig

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val EOL = "\r\n"                       // change to "\n" if your firmware needs it
        const val CMD_STATUS = "status"
        const val CMD_SET_TIME = "set time %s"       // %s = yyMMddHHmmss
        // !!! Interval command was not visible in your screenshots - adjust to match firmware !!!
        const val CMD_SET_INTERVAL = "set interval %d"
    }

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var adapter: BluetoothAdapter? = null
    private var socket: BluetoothSocket? = null
    private var devices: List<BluetoothDevice> = emptyList()
    private var autoSyncPending = false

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

        adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        setConnectedUi(false)

        btnRefresh.setOnClickListener { ensurePermissionThen { loadPaired() } }
        btnConnect.setOnClickListener {
            if (socket != null) disconnect() else ensurePermissionThen { connect() }
        }
        btnStatus.setOnClickListener { send(CMD_STATUS) }
        btnSync.setOnClickListener { sendTime() }
        btnInterval.setOnClickListener { updateInterval() }

        ensurePermissionThen { loadPaired() }
    }

    override fun onDestroy() { super.onDestroy(); disconnect() }

    // ---------- permissions / device list ----------
    private var pendingAction: (() -> Unit)? = null

    private fun ensurePermissionThen(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            pendingAction = action
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        } else action()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) pendingAction?.invoke()
        else toast("Bluetooth permission is required")
        pendingAction = null
    }

    private fun loadPaired() {
        val a = adapter
        if (a == null) { toast("No Bluetooth on this device"); return }
        if (!a.isEnabled) { toast("Please turn Bluetooth on"); return }
        devices = a.bondedDevices.sortedBy { it.name ?: "" }
        val names = devices.map { "${it.name ?: "Unknown"}  (${it.address})" }
        spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        if (devices.isEmpty()) toast("No paired devices found")
    }

    // ---------- connection ----------
    private fun connect() {
        val idx = spDevices.selectedItemPosition
        if (idx < 0 || idx >= devices.size) { toast("Select a paired device"); return }
        val dev = devices[idx]
        tvState.text = "Connecting to ${dev.name}…"
        btnConnect.isEnabled = false
        io.execute {
            try {
                adapter?.cancelDiscovery()
                val s = dev.createRfcommSocketToServiceRecord(SPP_UUID)
                s.connect()
                socket = s
                ui.post {
                    tvState.text = "Connected to ${dev.name}"
                    setConnectedUi(true)
                    startReader(s)
                    // Step 1: status  ->  Step 2: set time (triggered when status reply arrives)
                    autoSyncPending = true
                    ui.postDelayed({ send(CMD_STATUS) }, 500)
                    ui.postDelayed({            // fallback if status reply never completes
                        if (autoSyncPending) { autoSyncPending = false; sendTime() }
                    }, 4000)
                }
            } catch (e: IOException) {
                ui.post {
                    tvState.text = "Connection failed: ${e.message}"
                    setConnectedUi(false)
                }
            }
        }
    }

    private fun disconnect() {
        try { socket?.close() } catch (_: IOException) {}
        socket = null
        autoSyncPending = false
        setConnectedUi(false)
        tvState.text = "Not connected"
    }

    private fun setConnectedUi(connected: Boolean) {
        btnConnect.isEnabled = true
        btnConnect.text = if (connected) "Disconnect" else "Connect"
        spDevices.isEnabled = !connected
        btnRefresh.isEnabled = !connected
        listOf(btnStatus, btnSync, btnInterval, etInterval).forEach { it.isEnabled = connected }
    }

    private fun startReader(s: BluetoothSocket) {
        Thread {
            val buf = ByteArray(512)
            val sb = StringBuilder()
            try {
                val ins = s.inputStream
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    sb.append(String(buf, 0, n))
                    var i = sb.indexOf("\n")
                    while (i >= 0) {
                        val line = sb.substring(0, i).trim()
                        sb.delete(0, i + 1)
                        if (line.isNotEmpty()) ui.post { handleLine(line) }
                        i = sb.indexOf("\n")
                    }
                }
            } catch (_: IOException) {}
            ui.post { if (socket === s) { disconnect(); tvState.text = "Connection lost" } }
        }.start()
    }

    private fun send(cmd: String) {
        val s = socket ?: return
        log("> $cmd")
        io.execute {
            try {
                s.outputStream.write((cmd + EOL).toByteArray())
                s.outputStream.flush()
            } catch (e: IOException) {
                ui.post { toast("Send failed: ${e.message}") }
            }
        }
    }

    // ---------- actions ----------
    private fun sendTime() {
        val stamp = SimpleDateFormat("yyMMddHHmmss", Locale.US).format(Date())
        tvTime.text = "Time sync: sending $stamp…"
        send(String.format(CMD_SET_TIME, stamp))
    }

    private fun updateInterval() {
        val v = etInterval.text.toString().toIntOrNull()
        if (v == null || v <= 0) { etInterval.error = "Enter minutes (> 0)"; return }
        send(String.format(Locale.US, CMD_SET_INTERVAL, v))
        ui.postDelayed({ send(CMD_STATUS) }, 800)   // re-read to confirm
    }

    // ---------- parsing ----------
    private fun handleLine(line: String) {
        log(line)
        when {
            line.startsWith("ID:", true) -> tvId.text = "ID: ${line.substringAfter(":").trim()}"
            line.startsWith("Interval:", true) -> {
                val value = line.substringAfter(":").trim()
                tvInterval.text = "Interval: $value"
                etInterval.hint = value.filter { it.isDigit() }.ifEmpty { "minutes" }
                if (autoSyncPending) { autoSyncPending = false; sendTime() }
            }
            line.startsWith("OK: Time Set", true) -> {
                val t = SimpleDateFormat("dd MMM yyyy HH:mm:ss", Locale.getDefault()).format(Date())
                tvTime.text = "Time sync: OK ($t)"
            }
            line.startsWith("Err", true) -> toast(line)
        }
    }

    private fun log(msg: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        tvLog.append("$t $msg\n")
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
