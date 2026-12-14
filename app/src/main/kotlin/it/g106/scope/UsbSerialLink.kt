package it.g106.scope

import android.hardware.usb.UsbDeviceConnection
import com.hoho.android.usbserial.driver.UsbSerialPort
import g106.core.SerialLink

/**
 * Adattatore [SerialLink] -> usb-serial-for-android (CH340/CP210x/FTDI/PL2303/CDC-ACM).
 * Equivale a `serial.Serial(port, baud, timeout=0.01, 8N1, nessun controllo di flusso)` di G106.exe.
 * Come pyserial su Windows, all'apertura asserisce DTR e RTS.
 */
class UsbSerialLink(
    private val port: UsbSerialPort,
    connection: UsbDeviceConnection,
    initialBaud: Int,
) : SerialLink {
    private val chunk = ByteArray(4096)        // >= max packet size dell'endpoint
    private var left = ByteArray(0)             // eccedenza non ancora consegnata
    private var baud = initialBaud

    init {
        port.open(connection)
        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        try { port.setDTR(true) } catch (_: Exception) {}
        try { port.setRTS(true) } catch (_: Exception) {}
    }

    override var baudRate: Int
        get() = baud
        set(value) {
            port.setParameters(value, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            baud = value
        }

    override fun read(max: Int): ByteArray {
        if (left.isEmpty()) {
            val n = port.read(chunk, READ_TIMEOUT_MS)
            if (n <= 0) return EMPTY
            left = chunk.copyOf(n)
        }
        val take = minOf(max, left.size)
        val out = left.copyOfRange(0, take)
        left = left.copyOfRange(take, left.size)
        return out
    }

    override fun write(data: ByteArray) {
        port.write(data, WRITE_TIMEOUT_MS)
    }

    override fun resetInput() {
        left = EMPTY
        try { port.purgeHwBuffers(false, true) } catch (_: Exception) {}
        val tmp = ByteArray(1024)
        try { while (port.read(tmp, 5) > 0) { /* svuota */ } } catch (_: Exception) {}
    }

    override fun close() {
        try { port.close() } catch (_: Exception) {}
    }

    private companion object {
        const val READ_TIMEOUT_MS = 10      // come timeout=0.01 di pyserial
        const val WRITE_TIMEOUT_MS = 500    // come write_timeout=0.5
        val EMPTY = ByteArray(0)
    }
}
