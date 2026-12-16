package com.endurobobilas.nav.obd

import java.util.Locale

/** Engine values read over OBD2 mode 01. pid < 0 = read from the adapter itself. */
enum class ObdValue(val pid: Int, val fast: Boolean, val calc: (IntArray) -> Double?) {
    RPM(0x0C, true, { b -> if (b.size >= 2) (b[0] * 256 + b[1]) / 4.0 else null }),
    SPEED(0x0D, true, { b -> b.getOrNull(0)?.toDouble() }),
    THROTTLE(0x11, true, { b -> b.getOrNull(0)?.let { it * 100.0 / 255 } }),
    LOAD(0x04, true, { b -> b.getOrNull(0)?.let { it * 100.0 / 255 } }),
    COOLANT(0x05, false, { b -> b.getOrNull(0)?.let { it - 40.0 } }),
    INTAKE_TEMP(0x0F, false, { b -> b.getOrNull(0)?.let { it - 40.0 } }),
    OIL_TEMP(0x5C, false, { b -> b.getOrNull(0)?.let { it - 40.0 } }),
    AMBIENT(0x46, false, { b -> b.getOrNull(0)?.let { it - 40.0 } }),
    RUNTIME(0x1F, false, { b -> if (b.size >= 2) (b[0] * 256 + b[1]).toDouble() else null }),
    /** Battery voltage measured by the adapter on OBD pin 16 (works even with ECU off). */
    BATTERY_VOLT(-1, false, { null }),
}

/**
 * ELM327 command layer: init, protocol detection, PID queries, fault codes.
 * All calls block — run them on a background thread.
 */
class Elm327(private val t: ObdTransport) {

    var version = "ELM327"; private set
    var isCan = false; private set
    var protocol = ""; private set

    fun cmd(c: String, timeoutMs: Long = 3000): String {
        t.write((c + "\r").toByteArray(Charsets.US_ASCII))
        val raw = t.readUntilPrompt(timeoutMs)
        return raw.replace("\u0000", "")
            .split('\r', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != c && !it.startsWith("SEARCHING") && !it.startsWith("BUS INIT") }
            .joinToString("\n")
    }

    /** protocol: "0" auto, "6" CAN 11-bit 500k, "5" KWP fast init, "4" KWP 5-baud, "3" ISO 9141. */
    fun init(protocolCode: String) {
        runCatching { t.write("\r".toByteArray()); t.readUntilPrompt(1500) } // flush
        val z = cmd("ATZ", 5000)
        version = z.lines().lastOrNull { it.contains("ELM", true) }?.trim() ?: "ELM327"
        Thread.sleep(300)
        cmd("ATE0"); cmd("ATL0"); cmd("ATS0"); cmd("ATH0"); cmd("ATAT1")
        cmd("ATSP$protocolCode")
    }

    /** True when the bike's ECU answers. First call can take ~10 s while the adapter searches protocols. */
    fun connectEcu(): Boolean {
        val r = cmd("0100", 20000)
        if (parseAll(r, 0x01, 0x00).isEmpty()) return false
        val dpn = cmd("ATDPN").trim().removePrefix("A")
        isCan = dpn in setOf("6", "7", "8", "9", "A", "B", "C")
        protocol = cmd("ATDP").removePrefix("AUTO,").trim()
        return true
    }

    fun voltage(): Double? =
        cmd("ATRV").replace("V", "").replace(',', '.').trim().toDoubleOrNull()

    fun supportedPids(): Set<Int> {
        val sup = HashSet<Int>()
        for (base in intArrayOf(0x00, 0x20, 0x40)) {
            val frames = parseAll(cmd(String.format(Locale.US, "01%02X", base), 5000), 0x01, base)
            if (frames.isEmpty()) break
            for (d in frames) for (i in 0 until 32) {
                val byte = i / 8
                if (byte < d.size && (d[byte] shr (7 - i % 8)) and 1 == 1) sup.add(base + i + 1)
            }
            if ((base + 0x20) !in sup) break
        }
        return sup
    }

    /** Returns data bytes for mode 01 PID, or null when the ECU has no answer. */
    fun query(pid: Int): IntArray? =
        parseAll(cmd(String.format(Locale.US, "01%02X", pid)), 0x01, pid).firstOrNull()

    fun read(v: ObdValue): Double? =
        if (v.pid < 0) voltage() else query(v.pid)?.let { v.calc(it) }

    /** Mode 03: stored trouble codes, e.g. "P0118". */
    fun readDtcs(): List<String> {
        val r = cmd("03", 10000)
        if (r.contains("NO DATA")) return emptyList()
        if (isError(r)) throw java.io.IOException(r.lines().firstOrNull() ?: "error")
        val lines = r.lines().map { it.replace(" ", "").uppercase(Locale.US) }.filter { it.isNotEmpty() }
        val codes = LinkedHashSet<String>()
        val multiFrame = lines.any { FRAME.containsMatchIn(it) }
        if (isCan) {
            val messages = if (multiFrame) listOf(lines.filter { it.length > 3 }.joinToString("") { it.replace(FRAME, "") }) else lines
            for (m in messages) {
                val i = m.indexOf("43")
                if (i < 0 || i % 2 != 0) continue
                val b = hexBytes(m.substring(i + 2))
                if (b.isEmpty()) continue
                val count = b[0]
                var k = 1
                var n = 0
                while (k + 1 < b.size && n < count) { decode(b[k], b[k + 1])?.let { codes.add(it) }; k += 2; n++ }
            }
        } else {
            for (l in lines) {
                if (!l.startsWith("43")) continue
                val b = hexBytes(l.substring(2))
                var k = 0
                while (k + 1 < b.size) { decode(b[k], b[k + 1])?.let { codes.add(it) }; k += 2 }
            }
        }
        return codes.toList()
    }

    /** Mode 04: clear trouble codes and the engine light. */
    fun clearDtcs(): Boolean = cmd("04", 10000).replace(" ", "").contains("44")

    private fun decode(a: Int, b: Int): String? {
        if (a == 0 && b == 0) return null
        val type = "PCBU"[a shr 6]
        return String.format(Locale.US, "%c%d%X%02X", type, (a shr 4) and 3, a and 0xF, b)
    }

    private fun isError(r: String) =
        r.contains("ERROR") || r.contains("UNABLE") || r.contains("?") || r.contains("STOPPED")

    /** Every frame in the answer that matches mode+pid (several ECUs can answer). */
    private fun parseAll(resp: String, mode: Int, pid: Int): List<IntArray> {
        if (resp.contains("NO DATA") || isError(resp)) return emptyList()
        val key = String.format(Locale.US, "%02X%02X", mode + 0x40, pid)
        val out = ArrayList<IntArray>()
        for (line in resp.lines()) {
            val hex = line.replace(" ", "").uppercase(Locale.US).replace(FRAME, "")
            var i = hex.indexOf(key)
            while (i >= 0 && i % 2 != 0) i = hex.indexOf(key, i + 1)
            if (i >= 0) {
                val b = hexBytes(hex.substring(i + 4))
                if (b.isNotEmpty()) out.add(b)
            }
        }
        return out
    }

    private fun hexBytes(s: String): IntArray {
        val out = ArrayList<Int>()
        var i = 0
        while (i + 1 < s.length) {
            val v = s.substring(i, i + 2).toIntOrNull(16) ?: break
            out.add(v); i += 2
        }
        return out.toIntArray()
    }

    companion object {
        private val FRAME = Regex("^[0-9A-F]:")
    }
}
