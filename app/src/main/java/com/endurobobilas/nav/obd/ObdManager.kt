package com.endurobobilas.nav.obd

import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

/** Saved adapter choice. type: "classic", "ble" or "wifi"; address: MAC or host:port. */
data class AdapterConfig(val type: String, val address: String, val name: String)

/**
 * Keeps the OBD adapter connected on a background thread, reconnects on its
 * own, and polls the engine values the dashboard is showing.
 */
class ObdManager(private val ctx: Context) {

    enum class State { OFF, CONNECTING, ADAPTER_ONLY, CONNECTED, ERROR }

    @Volatile var state = State.OFF; private set
    @Volatile var status = "OBD off"; private set
    @Volatile var protocol = ""; private set
    @Volatile var adapterVersion = ""; private set
    @Volatile var supported: Set<Int> = emptySet(); private set
    /** Values the dashboard currently shows; only these are polled. */
    @Volatile var wanted: Set<ObdValue> = emptySet()

    private val values = ConcurrentHashMap<ObdValue, Pair<Double, Long>>()
    private val jobs = LinkedBlockingQueue<(Elm327) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var generation = 0
    private val running: Boolean get() = myGen.get() == generation
    private val myGen = ThreadLocal.withInitial { -1 }
    private var thread: Thread? = null
    @Volatile private var transport: ObdTransport? = null

    fun get(v: ObdValue): Double? {
        val p = values[v] ?: return null
        return if (System.currentTimeMillis() - p.second < 6000) p.first else null
    }

    fun start(cfg: AdapterConfig, protocolCode: String) {
        stop()
        val gen = ++generation
        val th = Thread({ myGen.set(gen); loop(cfg, protocolCode) }, "obd")
        thread = th
        th.start()
    }

    fun stop() {
        generation++
        thread?.interrupt()
        runCatching { transport?.close() }
        thread = null
        values.clear()
        jobs.clear()
        state = State.OFF
        status = "OBD off"
    }

    /** Runs [job] on the OBD thread with the live adapter. Result posted to the main thread. */
    fun <T> withEcu(job: (Elm327) -> T, onResult: (Result<T>) -> Unit) {
        if (state != State.CONNECTED) {
            onResult(Result.failure(IOException("Bike ECU not connected")))
            return
        }
        jobs.add { e ->
            val r = runCatching { job(e) }
            main.post { onResult(r) }
        }
    }

    private fun loop(cfg: AdapterConfig, protocolCode: String) {
        while (running) {
            var t: ObdTransport? = null
            try {
                state = State.CONNECTING
                status = "Connecting to ${cfg.name}…"
                t = makeTransport(cfg)
                transport = t
                t.connect()
                val e = Elm327(t)
                e.init(protocolCode)
                adapterVersion = e.version
                status = "Adapter OK — contacting bike ECU…"
                state = State.ADAPTER_ONLY
                var ecu = tryEcu(e)
                var lastEcuTry = System.currentTimeMillis()
                var timeouts = 0
                var noData = 0
                var cycle = 0
                while (running) {
                    jobs.poll()?.invoke(e)
                    try {
                        if (!ecu) {
                            e.voltage()?.let { put(ObdValue.BATTERY_VOLT, it) }
                            if (System.currentTimeMillis() - lastEcuTry > 5000) {
                                ecu = tryEcu(e); lastEcuTry = System.currentTimeMillis()
                            }
                            if (!ecu) Thread.sleep(1000)
                            continue
                        }
                        val list = wanted.filter { it.pid < 0 || it.pid in supported }
                        var gotAny = false
                        for (v in list) {
                            if (!v.fast && cycle % 5 != 0) continue
                            val x = e.read(v)
                            if (x != null) { put(v, x); gotAny = true }
                        }
                        timeouts = 0
                        if (list.any { it.pid >= 0 } && !gotAny) noData++ else noData = 0
                        if (noData >= 10) { // engine switched off?
                            ecu = false; noData = 0
                            state = State.ADAPTER_ONLY
                            status = "Bike ECU stopped answering (ignition off?)"
                        }
                        if (list.isEmpty()) Thread.sleep(500)
                        cycle++
                    } catch (te: ObdTimeout) {
                        if (++timeouts >= 3) throw IOException("adapter stopped answering")
                    }
                }
            } catch (ie: InterruptedException) {
                break
            } catch (ex: Exception) {
                if (!running) break
                state = State.ERROR
                status = "No connection: ${ex.message ?: ex.javaClass.simpleName}"
            } finally {
                runCatching { t?.close() }
                transport = null
            }
            if (!running) break
            try { Thread.sleep(5000) } catch (_: InterruptedException) { break }
        }
    }

    private fun tryEcu(e: Elm327): Boolean {
        val ok = runCatching { e.connectEcu() }.getOrDefault(false)
        if (ok) {
            supported = runCatching { e.supportedPids() }.getOrDefault(emptySet())
            protocol = e.protocol
            state = State.CONNECTED
            status = "Connected — ${e.protocol}"
        } else {
            state = State.ADAPTER_ONLY
            status = "Adapter OK — bike ECU not answering (ignition on?)"
        }
        return ok
    }

    private fun put(v: ObdValue, x: Double) { values[v] = x to System.currentTimeMillis() }

    private fun makeTransport(cfg: AdapterConfig): ObdTransport = when (cfg.type) {
        "wifi" -> {
            val host = cfg.address.substringBefore(':')
            val port = cfg.address.substringAfter(':', "35000").toIntOrNull() ?: 35000
            WifiTransport(ctx, host, port)
        }
        else -> {
            val bt = ctx.getSystemService(BluetoothManager::class.java)?.adapter
                ?: throw IOException("this tablet has no Bluetooth")
            if (!bt.isEnabled) throw IOException("Bluetooth is off")
            if (cfg.type == "ble") BleTransport(ctx, bt, cfg.address) else ClassicBtTransport(bt, cfg.address)
        }
    }
}
