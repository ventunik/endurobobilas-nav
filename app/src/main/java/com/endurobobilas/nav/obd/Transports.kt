package com.endurobobilas.nav.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ObdTimeout : IOException("adapter did not answer")

/** A byte pipe to an ELM327 adapter. */
interface ObdTransport : Closeable {
    fun connect()
    fun write(bytes: ByteArray)
    /** Reads until the ELM327 '>' prompt. */
    fun readUntilPrompt(timeoutMs: Long): String
}

/** Shared code for adapters that give us an InputStream/OutputStream. */
abstract class StreamTransport : ObdTransport {
    protected var input: InputStream? = null
    protected var output: OutputStream? = null

    override fun write(bytes: ByteArray) {
        val o = output ?: throw IOException("not connected")
        o.write(bytes); o.flush()
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val inp = input ?: throw IOException("not connected")
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(256)
        while (System.currentTimeMillis() < deadline) {
            val n = inp.available()
            if (n > 0) {
                val r = inp.read(buf, 0, minOf(n, buf.size))
                if (r < 0) throw IOException("connection closed")
                for (i in 0 until r) {
                    val c = (buf[i].toInt() and 0xFF).toChar()
                    if (c == '>') return sb.toString()
                    sb.append(c)
                }
            } else {
                Thread.sleep(5)
            }
        }
        throw ObdTimeout()
    }
}

/** Classic Bluetooth ELM327 (the most common: serial port profile). */
@SuppressLint("MissingPermission")
class ClassicBtTransport(private val adapter: BluetoothAdapter, private val address: String) : StreamTransport() {
    private var socket: BluetoothSocket? = null

    override fun connect() {
        val dev = adapter.getRemoteDevice(address)
        runCatching { adapter.cancelDiscovery() }
        val makers: List<(BluetoothDevice) -> BluetoothSocket> = listOf(
            { d -> d.createRfcommSocketToServiceRecord(SPP) },
            { d -> d.createInsecureRfcommSocketToServiceRecord(SPP) },
            // Many cheap clones only answer on channel 1.
            { d -> d.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(d, 1) as BluetoothSocket },
        )
        var last: Exception? = null
        for (make in makers) {
            var s: BluetoothSocket? = null
            try {
                s = make(dev)
                s.connect()
                socket = s
                input = s.inputStream
                output = s.outputStream
                return
            } catch (e: Exception) {
                last = e
                runCatching { s?.close() }
            }
        }
        throw IOException("Bluetooth connection failed (${last?.message ?: "unknown"})")
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null; input = null; output = null
    }

    companion object {
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

/** Wi-Fi ELM327 (default 192.168.0.10:35000). Socket is bound to Wi-Fi, not mobile data. */
class WifiTransport(private val ctx: Context, private val host: String, private val port: Int) : StreamTransport() {
    private var socket: Socket? = null

    @Suppress("DEPRECATION")
    override fun connect() {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val wifi = cm?.allNetworks?.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        val s = wifi?.socketFactory?.createSocket() ?: Socket()
        try {
            s.connect(InetSocketAddress(host, port), 6000)
        } catch (e: Exception) {
            runCatching { s.close() }
            throw IOException("Wi-Fi adapter not reachable at $host:$port")
        }
        socket = s
        input = s.getInputStream()
        output = s.getOutputStream()
    }

    override fun close() {
        runCatching { socket?.close() }
        socket = null; input = null; output = null
    }
}

/** Bluetooth Low Energy ELM327 ("Bluetooth 4.0" adapters, Vgate iCar BLE, etc.). */
@SuppressLint("MissingPermission")
class BleTransport(
    private val ctx: Context,
    private val adapter: BluetoothAdapter,
    private val address: String,
) : ObdTransport {

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val rx = StringBuilder()
    private val lock = Object()
    private val servicesReady = CountDownLatch(1)
    private val descriptorDone = CountDownLatch(1)
    @Volatile private var dead = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                dead = true
                servicesReady.countDown(); descriptorDone.countDown()
                synchronized(lock) { lock.notifyAll() }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { servicesReady.countDown() }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { descriptorDone.countDown() }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            append(value)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) ch.value?.let { append(it) }
        }
    }

    private fun append(b: ByteArray) {
        synchronized(lock) {
            for (x in b) rx.append((x.toInt() and 0xFF).toChar())
            lock.notifyAll()
        }
    }

    @Suppress("DEPRECATION")
    override fun connect() {
        val dev = adapter.getRemoteDevice(address)
        gatt = dev.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (!servicesReady.await(15, TimeUnit.SECONDS) || dead) throw IOException("BLE adapter not responding")
        val g = gatt ?: throw IOException("BLE failed")

        var notify: BluetoothGattCharacteristic? = null
        var write: BluetoothGattCharacteristic? = null
        val skip = setOf("1800", "1801", "180a", "180f")
        for (svc in g.services) {
            val id = svc.uuid.toString().lowercase()
            if (id.endsWith("-0000-1000-8000-00805f9b34fb") && id.substring(4, 8) in skip) continue
            val n = svc.characteristics.firstOrNull {
                it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            }
            val w = svc.characteristics.firstOrNull {
                it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            }
            if (n != null && w != null) { notify = n; write = w; break }
        }
        if (notify == null || write == null) throw IOException("this BLE device is not an OBD adapter")
        writeChar = write

        g.setCharacteristicNotification(notify, true)
        val cccd = notify.getDescriptor(CCCD)
        if (cccd != null) {
            val v = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(cccd, v)
            else { cccd.value = v; g.writeDescriptor(cccd) }
            descriptorDone.await(5, TimeUnit.SECONDS)
        }
        if (dead) throw IOException("BLE adapter disconnected")
    }

    @Suppress("DEPRECATION")
    override fun write(bytes: ByteArray) {
        val g = gatt ?: throw IOException("not connected")
        val ch = writeChar ?: throw IOException("not connected")
        if (dead) throw IOException("BLE adapter disconnected")
        val type = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        var i = 0
        while (i < bytes.size) {
            val chunk = bytes.copyOfRange(i, minOf(bytes.size, i + 20))
            if (Build.VERSION.SDK_INT >= 33) g.writeCharacteristic(ch, chunk, type)
            else { ch.writeType = type; ch.value = chunk; g.writeCharacteristic(ch) }
            i += 20
            if (i < bytes.size) Thread.sleep(20)
        }
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (true) {
                val idx = rx.indexOf(">")
                if (idx >= 0) {
                    val s = rx.substring(0, idx)
                    rx.delete(0, idx + 1)
                    return s
                }
                if (dead) throw IOException("BLE adapter disconnected")
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) throw ObdTimeout()
                lock.wait(left)
            }
        }
    }

    override fun close() {
        dead = true
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
    }

    companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
