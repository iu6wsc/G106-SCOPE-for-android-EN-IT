package g106.core

/**
 * Astrazione della UART verso la radio. Su desktop è pyserial, su Android un adattatore
 * USB-OTG (usb-serial-for-android). Il core non conosce nessuna delle due.
 */
interface SerialLink {
    /** Legge al massimo [max] byte attendendo al più ~10-20 ms; ritorna anche array vuoto. */
    fun read(max: Int): ByteArray
    fun write(data: ByteArray)
    fun flush() {}
    /** Scarta i byte in ingresso non ancora letti. */
    fun resetInput()
    var baudRate: Int
    fun close()
}

fun SerialLink.write(text: String) = write(text.toByteArray(Charsets.US_ASCII))

/** Secondi monotoni. */
fun monotonic(): Double = System.nanoTime() / 1e9

class RadioException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
