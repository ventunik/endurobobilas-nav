package com.endurobobilas.nav.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Simulated ELM327: answers each command with a canned reply + '>' prompt. */
private class FakeElm(private val replies: Map<String, String>) : ObdTransport {
    private var pending = ""
    override fun connect() {}
    override fun close() {}
    override fun write(bytes: ByteArray) {
        val c = String(bytes).trim()
        pending = if (c.isEmpty()) "" else replies[c] ?: (if (c.startsWith("AT")) "OK" else "NO DATA")
    }
    override fun readUntilPrompt(timeoutMs: Long) = pending.replace("\n", "\r") + "\r"
}

class Elm327Test {

    private val canBike = mapOf(
        "ATZ" to "\nELM327 v1.5",
        "0100" to "SEARCHING...\n4100BE3EB811",
        "ATDPN" to "A6",
        "ATDP" to "AUTO, ISO 15765-4 (CAN 11/500)",
        "0120" to "4120A005B011",
        "010C" to "410C1AF8",
        "0105" to "41057B",
        "ATRV" to "13.8V",
        // multi-frame: 4 codes
        "03" to "00A\n0:430401180300\n1:0562C1550000AA",
    )

    @Test fun canEngineValues() {
        val e = Elm327(FakeElm(canBike))
        e.init("0")
        assertTrue(e.connectEcu())
        assertTrue(e.isCan)
        assertEquals("ISO 15765-4 (CAN 11/500)", e.protocol)
        assertEquals(1726.0, e.read(ObdValue.RPM)!!, 0.01)   // 0x1AF8/4
        assertEquals(83.0, e.read(ObdValue.COOLANT)!!, 0.01)  // 0x7B-40
        assertEquals(13.8, e.read(ObdValue.BATTERY_VOLT)!!, 0.01)
        val sup = e.supportedPids()
        assertTrue(0x0C in sup); assertTrue(0x05 in sup); assertTrue(0x0D in sup)
    }

    @Test fun canMultiFrameDtcs() {
        val e = Elm327(FakeElm(canBike))
        e.init("0"); e.connectEcu()
        assertEquals(listOf("P0118", "P0300", "P0562", "U0155"), e.readDtcs())
    }

    @Test fun kLineDtcsAndNoData() {
        val kline = mapOf(
            "0100" to "BUS INIT: ...OK\n4100BE1FA813",
            "ATDPN" to "A5",
            "ATDP" to "AUTO, ISO 14230-4 (KWP FAST)",
            "03" to "43011801130000",
            "010C" to "NO DATA",
        )
        val e = Elm327(FakeElm(kline))
        e.init("0")
        assertTrue(e.connectEcu())
        assertTrue(!e.isCan)
        assertEquals(listOf("P0118", "P0113"), e.readDtcs())
        assertEquals(null, e.read(ObdValue.RPM))
    }

    @Test fun ecuOff() {
        val e = Elm327(FakeElm(mapOf("0100" to "SEARCHING...\nUNABLE TO CONNECT")))
        e.init("0")
        assertTrue(!e.connectEcu())
    }
}
