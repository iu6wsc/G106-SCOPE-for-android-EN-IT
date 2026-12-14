package g106.core

import java.math.BigDecimal
import java.math.BigInteger

/**
 * Protocollo G106 PC CONTROL: pacchetti spettro v1/v2 (CRC16-CCITT) + risposte CAT testuali.
 * Porting 1:1 di core-py/g106core/protocol.py. Nessun I/O, nessuna dipendenza Android.
 */
object Protocol {
    val MAGIC = byteArrayOf(0xA5.toByte(), 0x5A, 0x47, 0x50)   // A5 'Z' 'G' 'P'
    const val HEADER_SIZE = 28
    const val PACKET_SIZE = 94
    const val POINTS = 512
    const val CHUNK = 64
    val MODES = listOf("LSB", "L-D", "USB", "U-D", "CW", "CWR", "NFM", "AM")
    const val DIAL_MIN = 550_000
    const val DIAL_MAX = 30_000_000
    const val CENTER_MIN = 500_000L
    const val CENTER_MAX = 30_100_000L
    const val SPAN_HZ = 48_000

    /** Risposte testuali accettate (le altre sono rumore). */
    val CAT_REPLY = Regex("Z[PQFVKAMH][0-9,\\-]*|ZT[0-6],[0-9A-F]*|ZX(?:1,115200,230400|[012])|\\?")

    /** binascii.crc_hqx(data, 0xFFFF): CRC-16/CCITT-FALSE. */
    fun crc16(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in from until to) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF }
        }
        return crc
    }

    /** Costruisce un pacchetto (per test/simulatore: il telefono non lo invia mai). */
    fun packet(f: SpectrumFrame, offset: Int, version: Int = 1): ByteArray {
        val count = if (version == 2) 128 else CHUNK
        val out = ByteArray(HEADER_SIZE + count + 2)
        MAGIC.copyInto(out)
        out[4] = version.toByte(); out[5] = count.toByte()
        putU16(out, 6, f.sequence); putU16(out, 8, offset); putU16(out, 10, POINTS)
        putU32(out, 12, f.dial.toLong()); putU32(out, 16, f.center.toLong()); putU32(out, 20, f.span.toLong())
        out[24] = f.mode.toByte(); out[25] = f.flags.toByte()
        putU16(out, 26, Math.rint(f.meter * 10).toInt() and 0xFFFF)
        f.levels.copyInto(out, HEADER_SIZE, offset, offset + count)
        putU16(out, HEADER_SIZE + count, crc16(out, 0, HEADER_SIZE + count))
        return out
    }

    private fun putU16(b: ByteArray, i: Int, v: Int) { b[i] = v.toByte(); b[i + 1] = (v shr 8).toByte() }
    private fun putU32(b: ByteArray, i: Int, v: Long) { putU16(b, i, (v and 0xFFFF).toInt()); putU16(b, i + 2, ((v shr 16) and 0xFFFF).toInt()) }

    /** '14.074', '14,074', '14.074.000' o '14074000' -> Hz (0.55-30 MHz). */
    fun parseFrequency(input: String): Int {
        val fail = IllegalArgumentException("Inserire la frequenza in MHz, es. 14.074000")
        val text = input.trim().replace(" ", "").replace(",", ".")
        val hz: BigInteger = try {
            when {
                Regex("\\d{1,2}\\.\\d{3}\\.\\d{3}").matches(text) -> BigInteger(text.replace(".", ""))
                Regex("\\d+").matches(text) && BigInteger(text) >= BigInteger.valueOf(550_000) -> BigInteger(text)
                else -> {
                    val v = BigDecimal(text).multiply(BigDecimal(1_000_000))
                    if (v.signum() != 0 && v.stripTrailingZeros().scale() > 0) throw fail
                    v.toBigIntegerExact()
                }
            }
        } catch (e: NumberFormatException) { throw fail } catch (e: ArithmeticException) { throw fail }
        if (hz < BigInteger.valueOf(DIAL_MIN.toLong()) || hz > BigInteger.valueOf(DIAL_MAX.toLong())) throw fail
        return hz.toInt()
    }

    fun formatFrequency(hz: Int): String =
        "%02d.%03d.%03d".format(hz / 1_000_000, (hz / 1000) % 1000, hz % 1000)
}

class SpectrumFrame(
    val sequence: Int, val dial: Int, val center: Int, val span: Int,
    val mode: Int, val flags: Int, val meter: Double, val levels: ByteArray,
) {
    /** dBFS = -128 + 0.5 * valore. */
    fun dbfs(): DoubleArray = DoubleArray(levels.size) { -128.0 + (levels[it].toInt() and 0xFF) * 0.5 }
    val transmitting get() = flags and 1 != 0
    val tuneAllowed get() = flags and 4 != 0
    override fun equals(other: Any?) = other is SpectrumFrame && sequence == other.sequence &&
        dial == other.dial && center == other.center && span == other.span && mode == other.mode &&
        flags == other.flags && meter == other.meter && levels.contentEquals(other.levels)
    override fun hashCode() = sequence * 31 + dial
}

sealed interface ParserEvent
data class FrameEvent(val frame: SpectrumFrame) : ParserEvent
data class TextEvent(val text: String) : ParserEvent

/** Riassembla il flusso seriale misto (testo CAT + pacchetti binari) in eventi. */
class Parser {
    private var buf = ByteArray(8192)
    private var off = 0
    private var len = 0
    var badPackets = 0; private set
    var incompleteFrames = 0; private set
    private var frameKey: Key? = null
    private var parts = HashMap<Int, ByteArray>()
    private var lastComplete: Key? = null

    private data class Key(val seq: Int, val dial: Long, val center: Long, val span: Long,
                           val mode: Int, val flags: Int, val meter: Int, val count: Int)

    private fun u8(i: Int) = buf[off + i].toInt() and 0xFF
    private fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    private fun u32(i: Int) = (u16(i).toLong()) or (u16(i + 2).toLong() shl 16)
    private fun drop(n: Int) { off += n; len -= n }
    private fun startsWithMagic(): Boolean {
        if (len < 4) return false
        for (i in 0 until 4) if (buf[off + i] != Protocol.MAGIC[i]) return false
        return true
    }
    private fun indexOfMagic(): Int {
        for (i in 0..len - 4) {
            if (buf[off + i] == Protocol.MAGIC[0] && buf[off + i + 1] == Protocol.MAGIC[1] &&
                buf[off + i + 2] == Protocol.MAGIC[2] && buf[off + i + 3] == Protocol.MAGIC[3]) return i
        }
        return -1
    }
    private fun indexOfSemicolon(): Int {
        for (i in 0 until len) if (buf[off + i] == ';'.code.toByte()) return i
        return -1
    }

    fun feed(data: ByteArray, count: Int = data.size): List<ParserEvent> {
        if (off + len + count > buf.size) {
            val needed = len + count
            val nb = if (needed > buf.size) ByteArray(maxOf(needed * 2, buf.size)) else buf
            System.arraycopy(buf, off, nb, 0, len)
            buf = nb; off = 0
        }
        System.arraycopy(data, 0, buf, off + len, count)
        len += count
        val events = ArrayList<ParserEvent>()
        while (len > 0) {
            if (startsWithMagic()) {
                if (len < Protocol.HEADER_SIZE) return events
                val version = u8(4); val count2 = u8(5); val seq = u16(6); val offset = u16(8)
                val points = u16(10); val dial = u32(12); val center = u32(16); val span = u32(20)
                val mode = u8(24); val flags = u8(25); val meterRaw = u16(26).toShort().toInt()
                val valid = ((version == 1 && count2 == 64) || (version == 2 && count2 == 128)) &&
                    points == Protocol.POINTS && offset % count2 == 0 && offset < Protocol.POINTS &&
                    dial in Protocol.DIAL_MIN.toLong()..Protocol.DIAL_MAX.toLong() &&
                    center in Protocol.CENTER_MIN..Protocol.CENTER_MAX &&
                    span == Protocol.SPAN_HZ.toLong() && mode < Protocol.MODES.size
                if (!valid) { badPackets++; drop(1); continue }
                val length = Protocol.HEADER_SIZE + count2 + 2
                if (len < length) return events
                if (Protocol.crc16(buf, off, off + length - 2) != u16(length - 2)) { badPackets++; drop(1); continue }
                val payload = buf.copyOfRange(off + Protocol.HEADER_SIZE, off + length - 2)
                drop(length)
                val key = Key(seq, dial, center, span, mode, flags, meterRaw, count2)
                if (key != frameKey) {
                    val fk = frameKey
                    if (parts.isNotEmpty() && fk != null && parts.size != Protocol.POINTS / fk.count) incompleteFrames++
                    frameKey = key
                    parts = HashMap()
                }
                parts[offset] = payload
                if (parts.size == Protocol.POINTS / count2 && key != lastComplete) {
                    val levels = ByteArray(Protocol.POINTS)
                    for (i in 0 until Protocol.POINTS step count2) parts.getValue(i).copyInto(levels, i)
                    events.add(FrameEvent(SpectrumFrame(seq, dial.toInt(), center.toInt(), span.toInt(), mode, flags,
                        meterRaw / 10.0, levels)))
                    lastComplete = key
                }
                continue
            }
            val magic = indexOfMagic()
            val end = indexOfSemicolon()
            if (end >= 0 && (magic < 0 || end < magic)) {
                val sb = StringBuilder(end)
                for (i in 0 until end) { val c = u8(i); if (c < 128) sb.append(c.toChar()) }   // ascii, errors=ignore
                drop(end + 1)
                val text = sb.toString().trim()
                if (Protocol.CAT_REPLY.matches(text)) events.add(TextEvent(text))
                continue
            }
            if (magic >= 0) { drop(magic); continue }
            if (len > 512) drop(len - 3)       // tiene 3 byte: potrebbe essere un magic spezzato
            return events
        }
        return events
    }
}
