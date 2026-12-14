package it.g106.scope

import android.hardware.usb.UsbDeviceConnection
import com.hoho.android.usbserial.driver.UsbSerialPort
import g106.core.RadioException
import g106.core.SerialLink
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Adattatore [SerialLink] -> usb-serial-for-android (CH340/CP210x/FTDI/PL2303/CDC-ACM).
 *
 * Lettura: un thread dedicato fa letture BLOCCANTI (timeout 0 = richiesta USB che aspetta i dati).
 * Le letture con timeout breve (come timeout=0.01 di pyserial) su Android possono perdere pacchetti
 * quando la richiesta scade a meta' trasferimento: a 230400 baud con il panorama attivo questo corrompe
 * le risposte e il flusso. I dati ricevuti finiscono in una coda; read() li consegna al thread del
 * collegamento con attesa massima di 10 ms (nessuna eccezione se non arriva nulla).
 *
 * Errori: un errore di lettura viene ritentato poche volte; se persiste, read() lancia una
 * RadioException con la causa esatta (classe + messaggio), cosi' l'app puo' mostrarla.
 * Come pyserial su Windows, all'apertura asserisce DTR e RTS.
 */
class UsbSerialLink(
    private val port: UsbSerialPort,
    connection: UsbDeviceConnection,
    initialBaud: Int,
) : SerialLink {
    private val rx = LinkedBlockingQueue<ByteArray>(MAX_QUEUE)
    @Volatile private var fault: Exception? = null
    @Volatile private var closing = false
    @Volatile var droppedChunks = 0L
        private set
    private var left = EMPTY            // eccedenza non ancora consegnata (solo thread del collegamento)
    private var baud = initialBaud
    private val reader: Thread

    init {
        port.open(connection)
        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        try { port.setDTR(true) } catch (_: Exception) {}
        try { port.setRTS(true) } catch (_: Exception) {}
        reader = Thread({ readLoop() }, "G106 USB rx").apply { isDaemon = true; start() }
    }

    override var baudRate: Int
        get() = baud
        set(value) {
            port.setParameters(value, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            baud = value
        }

    private fun readLoop() {
        val buf = ByteArray(READ_BUFFER)
        var failures = 0
        while (!closing) {
            try {
                val n = port.read(buf, 0)            // bloccante: nessun dato perso per timeout
                failures = 0
                if (n > 0) enqueue(buf.copyOf(n))
                else Thread.sleep(1)                 // risposta vuota (es. solo stato FTDI): niente giri a vuoto
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                if (closing) return
                if (++failures > MAX_READ_FAILURES) { fault = e; return }
                try { Thread.sleep(40) } catch (_: InterruptedException) { return }
            }
        }
    }

    private fun enqueue(chunk: ByteArray) {
        if (!rx.offer(chunk)) {                      // consumatore bloccato: scarta il piu' vecchio
            rx.poll(); rx.offer(chunk); droppedChunks++
        }
    }

    override fun read(max: Int): ByteArray {
        if (left.isEmpty()) {
            val chunk = try { rx.poll(READ_WAIT_MS, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null }
            if (chunk == null) {
                fault?.let { throw RadioException("Lettura USB interrotta: ${it.javaClass.simpleName}: ${it.message}", it) }
                return EMPTY
            }
            left = chunk
        }
        val take = minOf(max, left.size)
        val out = left.copyOfRange(0, take)
        left = if (take == left.size) EMPTY else left.copyOfRange(take, left.size)
        return out
    }

    override fun write(data: ByteArray) {
        if (closing) throw RadioException("Porta USB chiusa")
        try {
            port.write(data, WRITE_TIMEOUT_MS)
        } catch (e: Exception) {
            throw RadioException("Scrittura USB fallita: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    override fun resetInput() {
        try { port.purgeHwBuffers(false, true) } catch (_: Exception) {}
        left = EMPTY
        rx.clear()
    }

    override fun close() {
        closing = true
        try { port.close() } catch (_: Exception) {}     // sblocca anche la lettura in corso
        try { reader.join(300) } catch (_: InterruptedException) {}
        rx.clear()
    }

    private companion object {
        const val READ_BUFFER = 4096
        const val READ_WAIT_MS = 10L        // attesa massima di read() quando non ci sono dati
        const val WRITE_TIMEOUT_MS = 500    // come write_timeout=0.5
        const val MAX_QUEUE = 2048          // blocchi in coda prima di scartare i piu' vecchi
        const val MAX_READ_FAILURES = 3     // errori di lettura consecutivi tollerati
        val EMPTY = ByteArray(0)
    }
}
