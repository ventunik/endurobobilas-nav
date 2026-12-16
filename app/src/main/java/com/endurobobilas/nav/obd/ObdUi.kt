package com.endurobobilas.nav.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** All OBD2 screens: status, adapter picker, fault codes, protocol. */
@SuppressLint("MissingPermission")
class ObdUi(
    private val act: AppCompatActivity,
    private val prefs: SharedPreferences,
    val obd: ObdManager,
    /** Asks for Bluetooth permissions (Android 12+) and runs the callback when granted. */
    private val requestBt: (() -> Unit) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())

    private val protocols = listOf(
        "Automatic (recommended)" to "0",
        "CAN 11-bit 500 kbaud (most bikes 2016+)" to "6",
        "CAN 29-bit 500 kbaud" to "7",
        "KWP2000 fast init (older KTM, K-line)" to "5",
        "KWP2000 5-baud init" to "4",
        "ISO 9141-2" to "3",
    )

    fun config(): AdapterConfig? {
        val type = prefs.getString("obdType", null) ?: return null
        val addr = prefs.getString("obdAddr", null) ?: return null
        return AdapterConfig(type, addr, prefs.getString("obdName", addr) ?: addr)
    }

    private fun enabled() = prefs.getBoolean("obdEnabled", true)
    private fun protocolCode() = prefs.getString("obdProto", "0") ?: "0"

    private fun hasBtPermission() = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(act, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun startIfConfigured() {
        val c = config() ?: return
        if (!enabled()) return
        if (c.type != "wifi" && !hasBtPermission()) return
        obd.start(c, protocolCode())
    }

    private fun restart() {
        obd.stop()
        startIfConfigured()
    }

    /** Text and colour for the small OBD label on the map. */
    fun label(): Pair<String, Int> = when (obd.state) {
        ObdManager.State.CONNECTED -> "OBD ●" to 0xFF60FF60.toInt()
        ObdManager.State.ADAPTER_ONLY -> "OBD ◐" to 0xFFFFA000.toInt()
        ObdManager.State.CONNECTING -> "OBD …" to 0xFFFFE060.toInt()
        ObdManager.State.ERROR -> "OBD ✕" to 0xFFFF6060.toInt()
        ObdManager.State.OFF -> "OBD" to 0xFF909090.toInt()
    }

    // ------------------------------------------------------------ main screen

    fun showMain() {
        val cfg = config()
        val protoName = protocols.firstOrNull { it.second == protocolCode() }?.first ?: "Automatic"
        val volt = obd.get(ObdValue.BATTERY_VOLT)?.let { String.format("  ·  %.1f V", it) } ?: ""
        val items = arrayOf(
            "Status: ${if (enabled()) obd.status else "switched off"}$volt\n   (tap to reconnect)",
            "Adapter: ${cfg?.let { "${it.name} (${typeName(it.type)})" } ?: "none — tap to choose"}",
            "Read fault codes (engine light)",
            "Clear fault codes",
            "Values this bike supports",
            "Protocol: $protoName",
            "OBD: ${if (enabled()) "ON" else "OFF"}",
        )
        AlertDialog.Builder(act)
            .setTitle("OBD2 engine data")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> { if (cfg == null) chooseAdapter() else { requestBt { restart() }; toast("Reconnecting…") } }
                    1 -> chooseAdapter()
                    2 -> readDtcs()
                    3 -> clearDtcs()
                    4 -> showSupported()
                    5 -> chooseProtocol()
                    6 -> {
                        prefs.edit().putBoolean("obdEnabled", !enabled()).apply()
                        if (enabled()) requestBt { startIfConfigured() } else obd.stop()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun typeName(t: String) = when (t) { "ble" -> "Bluetooth LE"; "wifi" -> "Wi-Fi"; else -> "Bluetooth" }

    // ------------------------------------------------------------ adapter picker

    fun chooseAdapter() {
        requestBt {
            val bt = act.getSystemService(BluetoothManager::class.java)?.adapter
            if (bt == null) { askWifi(); return@requestBt }
            if (!bt.isEnabled) {
                runCatching { act.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                toast("Turn Bluetooth on, then choose the adapter again")
                return@requestBt
            }
            val bonded = runCatching { bt.bondedDevices.toList() }.getOrDefault(emptyList())
                .sortedByDescending { looksLikeObd(it.name) }
            val items = bonded.map { d ->
                val tag = if (d.type == BluetoothDevice.DEVICE_TYPE_LE) " · BLE" else ""
                "${d.name ?: "Unknown"}$tag\n   ${d.address}"
            } + listOf(
                "🔍  Scan for Bluetooth LE adapter…",
                "📶  Wi-Fi adapter…",
                "➕  Pair a new Bluetooth adapter (PIN 1234 or 0000)",
            )
            AlertDialog.Builder(act)
                .setTitle("Choose your ELM327 adapter")
                .setItems(items.toTypedArray()) { _, which ->
                    when {
                        which < bonded.size -> {
                            val d = bonded[which]
                            val type = if (d.type == BluetoothDevice.DEVICE_TYPE_LE) "ble" else "classic"
                            save(AdapterConfig(type, d.address, d.name ?: d.address))
                        }
                        which == bonded.size -> scanBle(bt)
                        which == bonded.size + 1 -> askWifi()
                        else -> {
                            toast("Pair the adapter here, then come back and choose it")
                            act.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun looksLikeObd(name: String?): Boolean {
        val n = name?.uppercase() ?: return false
        return listOf("OBD", "ELM", "VLINK", "V-LINK", "VGATE", "ICAR", "KONNWEI", "VEEPEAK", "CAN").any { it in n }
    }

    private fun save(c: AdapterConfig) {
        prefs.edit()
            .putString("obdType", c.type).putString("obdAddr", c.address).putString("obdName", c.name)
            .putBoolean("obdEnabled", true)
            .apply()
        toast("Connecting to ${c.name}…")
        restart()
    }

    private fun scanBle(bt: BluetoothAdapter) {
        val scanner = bt.bluetoothLeScanner ?: run { toast("Bluetooth LE not available"); return }
        val found = LinkedHashMap<String, Pair<String, Int>>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val n = r.device.name ?: r.scanRecord?.deviceName ?: return
                synchronized(found) { found[r.device.address] = n to r.rssi }
            }
        }
        val dlg = AlertDialog.Builder(act)
            .setTitle("Scanning…")
            .setMessage("Looking for Bluetooth LE adapters for 8 seconds.\nThe adapter must be plugged in and the ignition on.")
            .setCancelable(false)
            .show()
        try { scanner.startScan(cb) } catch (e: Exception) { dlg.dismiss(); toast("Scan failed: ${e.message}"); return }
        main.postDelayed({
            runCatching { scanner.stopScan(cb) }
            dlg.dismiss()
            val list = synchronized(found) { found.entries.sortedWith(compareByDescending<Map.Entry<String, Pair<String, Int>>> { looksLikeObd(it.value.first) }.thenByDescending { it.value.second }) }
            if (list.isEmpty()) {
                AlertDialog.Builder(act).setTitle("No BLE adapter found")
                    .setMessage("Most ELM327 adapters are classic Bluetooth: pair them in Android Bluetooth settings (PIN 1234 or 0000), then pick them from the list.")
                    .setPositiveButton("OK", null).show()
                return@postDelayed
            }
            AlertDialog.Builder(act)
                .setTitle("Bluetooth LE devices")
                .setItems(list.map { "${it.value.first}\n   ${it.key}  (${it.value.second} dBm)" }.toTypedArray()) { _, w ->
                    val e = list[w]
                    save(AdapterConfig("ble", e.key, e.value.first))
                }
                .setNegativeButton("Cancel", null)
                .show()
        }, 8000)
    }

    private fun askWifi() {
        val input = EditText(act).apply {
            setText(config()?.takeIf { it.type == "wifi" }?.address ?: "192.168.0.10:35000")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(act)
            .setTitle("Wi-Fi adapter address")
            .setMessage("First connect the tablet to the adapter's Wi-Fi network.")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val a = input.text.toString().trim()
                if (a.isNotEmpty()) save(AdapterConfig("wifi", if (':' in a) a else "$a:35000", "Wi-Fi OBD"))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseProtocol() {
        val cur = protocols.indexOfFirst { it.second == protocolCode() }.coerceAtLeast(0)
        AlertDialog.Builder(act)
            .setTitle("OBD protocol")
            .setSingleChoiceItems(protocols.map { it.first }.toTypedArray(), cur) { d, w ->
                prefs.edit().putString("obdProto", protocols[w].second).apply()
                d.dismiss()
                restart()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ diagnostics

    private fun showSupported() {
        if (obd.state != ObdManager.State.CONNECTED) { toast("Connect to the bike first (ignition on)"); return }
        val sup = obd.supported
        val lines = ObdValue.values().map { v ->
            val ok = v.pid < 0 || v.pid in sup
            (if (ok) "✔  " else "✘  ") + v.name.lowercase().replace('_', ' ')
        }
        AlertDialog.Builder(act)
            .setTitle("Supported by this bike")
            .setMessage(lines.joinToString("\n") + "\n\nProtocol: ${obd.protocol}\nAdapter: ${obd.adapterVersion}\n\nAdd values to the dashboard by long-pressing a box.")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun readDtcs() {
        val dlg = AlertDialog.Builder(act).setTitle("Reading fault codes…").setMessage("Tap outside to cancel").setCancelable(true).show()
        obd.withEcu({ it.readDtcs() }) { r ->
            dlg.dismiss()
            r.onSuccess { codes ->
                AlertDialog.Builder(act)
                    .setTitle(if (codes.isEmpty()) "No fault codes" else "${codes.size} fault code(s)")
                    .setMessage(if (codes.isEmpty()) "The ECU reports no stored faults. 👍"
                                else codes.joinToString("\n") + "\n\nLook the codes up in your bike's workshop manual or online.")
                    .setPositiveButton("OK", null)
                    .show()
            }.onFailure { toast("Could not read codes: ${it.message}") }
        }
    }

    private fun clearDtcs() {
        AlertDialog.Builder(act)
            .setTitle("Clear fault codes?")
            .setMessage("This turns off the engine light and erases the stored fault data in the ECU. Do it with the ignition ON and engine OFF. If the fault is still there, the light will come back.")
            .setPositiveButton("Clear") { _, _ ->
                val dlg = AlertDialog.Builder(act).setTitle("Clearing…").setCancelable(true).show()
                obd.withEcu({ it.clearDtcs() }) { r ->
                    dlg.dismiss()
                    toast(if (r.getOrDefault(false)) "Fault codes cleared" else "ECU did not confirm: ${r.exceptionOrNull()?.message ?: "try again with engine off"}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_LONG).show()
}
