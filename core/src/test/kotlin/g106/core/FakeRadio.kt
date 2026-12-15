package g106.core

import java.util.zip.CRC32

/**
 * Simulatore della G106 (PC CONTROL + giornale FT8) per test senza hardware.
 * ATTENZIONE: costruito dal protocollo RICOSTRUITO da G106.exe, non dal firmware reale;
 * le risposte ZK/ZA/ZH e il formato di ZP sono dedotti da come il PC le interpreta.
 */
class FakeRadio(private val legacy: Boolean = false, private val supportsFast: Boolean = true,
                private val fps: Int = 30, private val noise: Boolean = false) : SerialLink {
    private val lock = Any()
    private var out = ByteArray(0)
    private var inbuf = ""
    @Volatile override var baudRate = 115200
    @Volatile var radioBaud = 115200
    @Volatile private var pendingBaud: Int? = null
    @Volatile var streamVersion = 0
    @Volatile var freq = 14_074_000
    @Volatile var mode = 2
    @Volatile var flags = 4
    val values = IntArray(57).also { it[3] = 20 }
    val texts = mutableMapOf(0 to "IZ0ABC", 1 to "JN61", 2 to "BEACON", 3 to "CQ", 4 to "CALL", 5 to "REPLY", 6 to "END")
    val log = java.util.Collections.synchronizedList(ArrayList<String>())
    @Volatile var closed = false
    @Volatile var ft8Busy = false
    /** true = la radio non invia nulla (simula un blocco del flusso); i dati restano in coda. */
    @Volatile var stall = false
    @Volatile var radioUtc = 0L
    @Volatile var corruptRecord = false
    var records = ArrayList<String>()
    private var seq = 0
    private var nextFrame = 0.0
    private val session = 7L
    private val uptime0 = monotonic()

    init { for (i in 0 until 3) records.add(qso(i + 1L, if (i == 0) 0 else 1_700_000_000L + 60 * i, 14_074_000, "IZ0ABC", "K${i}ABC", "JN61", "FN31", "-10", "+05", session, 1000L + 15000 * i, 14000)) }

    fun qso(seq: Long, utc: Long, f: Long, own: String, call: String, mg: String, g: String, s: String, r: String, ses: Long, st: Long, d: Long): String {
        val payload = "FT8QSO,$seq,$utc,$f,$own,$call,$mg,$g,$s,$r,$ses,$st,$d"
        val crc = CRC32().apply { update(payload.toByteArray()) }.value
        return "$payload,%08x".format(crc)
    }

    // --- SerialLink
    override fun read(max: Int): ByteArray {
        Thread.sleep(2)
        if (stall) return ByteArray(0)
        pump()
        synchronized(lock) {
            val n = minOf(max, out.size)
            var data = out.copyOfRange(0, n); out = out.copyOfRange(n, out.size)
            val pb = pendingBaud
            val before = radioBaud
            if (pb != null && out.isEmpty()) { radioBaud = pb; pendingBaud = null }
            if (baudRate != before) data = ByteArray(data.size) { (data[it].toInt() xor 0x55).toByte() }
            return data
        }
    }
    override fun write(data: ByteArray) {
        if (baudRate != radioBaud) return
        inbuf += String(data, Charsets.ISO_8859_1)
        while (true) {
            val a = inbuf.indexOf(';'); val b = inbuf.indexOf('\n')
            val pos = listOf(a, b).filter { it >= 0 }.minOrNull() ?: break
            val token = inbuf.substring(0, pos).trim(); inbuf = inbuf.substring(pos + 1)
            if (token.startsWith("ft8log")) ft8(token) else if (token.isNotEmpty()) cmd(token)
        }
    }
    override fun resetInput() { synchronized(lock) { out = ByteArray(0) } }
    override fun close() { closed = true }

    private fun send(t: String) { synchronized(lock) { out += t.toByteArray() } }

    private fun ft8(line: String) {
        log.add(line)
        if (ft8Busy) { send("FT8LOG,BUSY\r\n"); return }
        when {
            line.startsWith("ft8log time ") -> { radioUtc = line.split(" ")[2].toLong(); send("FT8LOG,TIME,OK,$radioUtc\r\n") }
            line == "ft8log dump" -> {
                val up = ((monotonic() - uptime0) * 1000).toLong()
                send("FT8LOG,BEGIN,${records.size},1,$session,$up,$radioUtc\r\n")
                for (r in records) send((if (corruptRecord) r.dropLast(1) + (if (r.last() != '0') '0' else '1') else r) + "\r\n")
                send("FT8LOG,END,${records.size}\r\n")
            }
            line == "ft8log clear confirm" -> { records = ArrayList(); send("FT8LOG,CLEAR,OK\r\n") }
        }
    }

    private fun cmd(c: String) {
        log.add(c)
        when {
            c == "ZX" -> send(if (supportsFast) "ZX1,115200,230400;" else "?;")
            c == "ZXG106" -> { send("ZX1;"); pendingBaud = 230400 }
            c == "ZX2" -> send("ZX2;")
            c == "ZP" -> send("ZP${if (streamVersion != 0) streamVersion else 2},512,48000,$fps;")
            c == "ZP2" -> if (legacy) send("?;") else { streamVersion = 2; send("ZP2;") }
            c == "ZP1" -> streamVersion = 1
            c == "ZP0" -> { streamVersion = 0; send("ZP0;"); if (radioBaud != 115200) pendingBaud = 115200 }
            c == "ZQ" -> send("ZQ$freq,$mode,$flags;")
            c == "ZV" -> send("ZV1," + values.joinToString(",") + ";")
            c.startsWith("ZT") && "," !in c -> { val i = c.substring(2).toInt(); send("ZT$i,${texts.getValue(i).toByteArray().joinToString("") { "%02X".format(it) }};") }
            c.startsWith("ZT") -> { val (i, h) = c.substring(2).split(","); texts[i.toInt()] = String(ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }); send("ZH$i,1;") }
            c.startsWith("ZF") -> if (Regex("ZF\\d{11}").matches(c) && flags and 4 != 0 && flags and 1 == 0) freq = c.substring(2).toInt() else send("ZF0;")   // come la radio vera: solo 11 cifre
            c.startsWith("ZV") -> { val (i, v) = c.substring(2).split(",").map { it.toInt() }; values[i] = v; if (i == 0) mode = v; send("ZK$i,1;") }
            c.startsWith("ZA") -> { val n = c.substring(2).toInt(); if (n == 3) flags = flags or 1 else if (n == 4) flags = flags and 1.inv(); send("ZA$n,1;") }
        }
    }

    private fun pump() {
        if (streamVersion == 0) return
        val now = monotonic()
        if (now < nextFrame) return
        nextFrame = now + 1.0 / fps
        seq = (seq + 1) and 0xFFFF
        val f = SpectrumFrame(seq, freq, freq, 48000, mode, flags, -73.5, ByteArray(512) { ((it * 3 + seq) % 256).toByte() })
        val step = if (streamVersion == 2) 128 else 64
        val blob = (0 until 512 step step).map { Protocol.packet(f, it, streamVersion) }.reduce { a, b -> a + b }
        synchronized(lock) {
            if (noise) {   // risposte corrotte + pacchetto troncato prima di ogni quadro valido
                out += "ZQ,,;ZV1,1,,2;ZP1,2;ZT1,ABC;ZK,;ZH-;".toByteArray()
                out += blob.copyOf(40)
            }
            out += blob
        }
    }
}
