package g106.core

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.CRC32

/**
 * Giornale FT8 in flash della G106: scarico, cancellazione, sync UTC, export ADIF/JSON.
 * Porting di core-py/g106core/ft8log.py. Non usa il protocollo `Z*`: è una CLI testuale
 * sulla UART (righe terminate da \n):
 *   ft8log time <epoch>   -> FT8LOG,TIME,OK,<epoch>
 *   ft8log dump           -> FT8LOG,BEGIN,<n>,1,<sessione>,<uptime_ms>,<utc> / FT8QSO,... / FT8LOG,END,<n>
 *   ft8log clear confirm  -> FT8LOG,CLEAR,OK
 *   (qualsiasi)           -> FT8LOG,BUSY se la radio è in FT8/TX
 */
data class Ft8Record(
    val sequence: Long, val utcEpoch: Long, val frequencyHz: Long,
    val stationCall: String, val callsign: String, val sentGrid: String, val receivedGrid: String,
    val rstSent: String, val rstReceived: String,
    val session: Long, val startedMs: Long, val durationMs: Long,
)

data class Ft8Snapshot(val count: Int, val session: Long, val uptimeMs: Long, val radioUtc: Long,
                       val hostEpoch: Double, val protocol: Int = 1)

data class Ft8Journal(val snapshot: Ft8Snapshot, val records: List<Ft8Record>)

data class AdifResult(val text: String, val missing: Int, val estimated: Int)

object Ft8Log {
    private val CALL_RE = Regex("[A-Z0-9/]{3,11}")
    private val GRID_RE = Regex("[A-R]{2}[0-9]{2}")
    private val REPORT_RE = Regex("[+-][0-9]{2}")
    private val HEX8 = Regex("[0-9a-fA-F]{8}")
    const val MAX_RECORDS = 1638
    const val U32 = 0xFFFFFFFFL
    private const val PROGRAM = "G106OPEN"

    fun sendCommand(c: SerialLink, command: String) {
        c.resetInput()
        c.write("\n$command\n")
        c.flush()
    }

    /** Sequenza delle righe FT8LOG,/FT8QSO, ricevute; solleva se scade [deadline] (funzione). */
    fun responseLines(c: SerialLink, deadline: () -> Double, cancelled: () -> Boolean = { false }): Sequence<String> = sequence {
        var pending = ByteArray(0)
        while (monotonic() < deadline()) {
            if (cancelled()) throw InterruptedException("Trasferimento log FT8 annullato")
            pending += c.read(512)
            if (pending.size > 2048) throw RadioException("Risposta UART non valida. Controllare la velocita' seriale.")
            while (true) {
                val nl = pending.indexOf('\n'.code.toByte())
                if (nl < 0) break
                val raw = pending.copyOfRange(0, nl)
                pending = pending.copyOfRange(nl + 1, pending.size)
                for (prefix in listOf("FT8LOG,", "FT8QSO,")) {
                    val start = indexOf(raw, prefix.toByteArray())
                    if (start >= 0) {
                        var end = raw.size
                        while (end > start && raw[end - 1] == '\r'.code.toByte()) end--
                        val part = raw.copyOfRange(start, end)
                        if (part.any { it < 0 }) throw RadioException("Risposta UART corrotta")
                        yield(String(part, Charsets.US_ASCII))
                        break
                    }
                }
            }
        }
        throw RadioException("Timeout risposta radio. Controllare porta/CAT SPEED e uscire da FT8.")
    }

    private fun indexOf(h: ByteArray, n: ByteArray): Int {
        outer@ for (i in 0..h.size - n.size) { for (j in n.indices) if (h[i + j] != n[j]) continue@outer; return i }
        return -1
    }

    fun checkBusy(line: String) {
        if (line == "FT8LOG,BUSY") throw RadioException("Uscire da FT8 / FT8 MESSAGE e fermare la trasmissione, poi riprovare.")
    }

    /** Imposta l'UTC della radio dall'orologio del dispositivo. Ritorna l'epoch inviato. */
    fun syncTime(c: SerialLink, cancelled: () -> Boolean = { false }, epoch: Long = System.currentTimeMillis() / 1000): Long {
        sendCommand(c, "ft8log time $epoch")
        val end = monotonic() + 8
        for (line in responseLines(c, { end }, cancelled)) {
            checkBusy(line)
            if (line == "FT8LOG,TIME,OK,$epoch") return epoch
            if (line.startsWith("FT8LOG,TIME,")) throw RadioException(line)
        }
        throw RadioException("Nessuna conferma dell'ora")
    }

    /** `FT8QSO,...,<crc32>` -> record; RadioException (nessuna cancellazione) se non valido. */
    fun parseRecord(line: String): Ft8Record {
        try {
            val comma = line.lastIndexOf(',')
            if (comma < 0) throw IllegalArgumentException("not enough values")
            val payload = line.substring(0, comma); val crc = line.substring(comma + 1)
            if (!HEX8.matches(crc) || payload.any { it.code > 127 }) throw IllegalArgumentException("CRC mismatch")
            val c = CRC32().apply { update(payload.toByteArray(Charsets.US_ASCII)) }
            if (c.value != crc.toLong(16)) throw IllegalArgumentException("CRC mismatch")
            val p = payload.split(",")
            if (p.size != 13 || p[0] != "FT8QSO") throw IllegalArgumentException("record format")
            val numeric = listOf(p[1], p[2], p[3], p[10], p[11], p[12]).map {
                it.trim().toLongOrNull() ?: throw IllegalArgumentException("invalid literal")
            }
            if (numeric.any { it < 0 || it > U32 }) throw IllegalArgumentException("numeric range")
            if (numeric[0] == 0L || numeric[3] == 0L || numeric[2] !in 100_000..1_000_000_000) throw IllegalArgumentException("record identity/frequency")
            if (!CALL_RE.matches(p[4]) || !CALL_RE.matches(p[5])) throw IllegalArgumentException("callsign")
            if (listOf(p[6], p[7]).any { it.isNotEmpty() && !GRID_RE.matches(it) }) throw IllegalArgumentException("locator")
            if (listOf(p[8], p[9]).any { it.isNotEmpty() && !REPORT_RE.matches(it) }) throw IllegalArgumentException("report")
            return Ft8Record(numeric[0], numeric[1], numeric[2], p[4], p[5], p[6], p[7], p[8], p[9],
                numeric[3], numeric[4], numeric[5])
        } catch (e: IllegalArgumentException) {
            throw RadioException("Record FT8 non valido (${e.message}); scaricare di nuovo. Nessun log e' stato cancellato.", e)
        }
    }

    /**
     * Scarica il giornale. Il primo errore è differito fino a FT8LOG,END (il flusso viene sempre
     * svuotato) e poi sollevato: se solleva, NON cancellare la radio.
     */
    fun download(c: SerialLink, baud: Int, cancelled: () -> Boolean = { false }): Ft8Journal {
        sendCommand(c, "ft8log dump")
        var end = monotonic() + 10
        var header: Ft8Snapshot? = null
        val records = ArrayList<Ft8Record>()
        val seen = HashSet<Long>()
        var invalid: Exception? = null
        for (line in responseLines(c, { end }, cancelled)) {
            checkBusy(line)
            if (invalid != null && line.startsWith("FT8LOG,END,")) throw RadioException(invalid.message ?: "errore", invalid)
            try {
                if (line.startsWith("FT8LOG,BEGIN,")) {
                    if (header != null) throw RadioException("Intestazione giornale ripetuta")
                    val f = line.split(",")
                    if (f.size != 7 || f[3] != "1") throw RadioException("Protocollo giornale radio non supportato")
                    val count = f[2].trim().toLong(); val session = f[4].trim().toLong()
                    val uptime = f[5].trim().toLong(); val utc = f[6].trim().toLong()
                    if (count !in 0..MAX_RECORDS || uptime !in 0..U32) throw RadioException("Intestazione giornale non valida")
                    header = Ft8Snapshot(count.toInt(), session, uptime, utc, System.currentTimeMillis() / 1000.0)
                    end = monotonic() + 10 + count * 190.0 * 10 / baud      // ~190 byte/record a 10 bit/byte
                } else if (line.startsWith("FT8QSO,")) {
                    val h = header ?: throw RadioException("Intestazione giornale mancante")
                    val r = parseRecord(line)
                    if (!seen.add(r.sequence)) throw RadioException("Record duplicato")
                    records.add(r)
                    if (records.size > h.count) throw RadioException("Numero record incoerente")
                } else if (line.startsWith("FT8LOG,END,")) {
                    if (header == null || records.size != header.count || line.split(",")[2].trim().toInt() != records.size)
                        throw RadioException("Scaricamento incompleto; riprovare")
                    return Ft8Journal(header, records.sortedBy { it.sequence })
                }
            } catch (e: RadioException) { if (invalid == null) invalid = e
            } catch (e: NumberFormatException) { if (invalid == null) invalid = e
            } catch (e: IndexOutOfBoundsException) { if (invalid == null) invalid = e }
            if (line.startsWith("FT8LOG,END,")) throw RadioException(invalid?.message ?: "errore", invalid)
        }
        throw RadioException("Scaricamento interrotto")
    }

    /** Cancella la memoria FT8 della radio (PRIMA scaricare e salvare il giornale!). */
    fun clear(c: SerialLink, cancelled: () -> Boolean = { false }) {
        sendCommand(c, "ft8log clear confirm")
        val end = monotonic() + 20
        for (line in responseLines(c, { end }, cancelled)) {
            checkBusy(line)
            if (line == "FT8LOG,CLEAR,OK") return
            if (line.startsWith("FT8LOG,CLEAR,")) throw RadioException(line)
        }
    }

    // ------------------------------------------------------------- ADIF / JSON
    fun adifField(name: String, value: Any): String {
        val v = value.toString()
        return if (v.isEmpty()) "" else "<$name:${v.length}>$v"
    }

    /** (epoch, fonte): 'radio', 'pc_estimated' (stimato dall'uptime nella stessa sessione) o ('null','unknown'). */
    fun utcStart(r: Ft8Record, s: Ft8Snapshot): Pair<Long?, String> {
        if (r.utcEpoch != 0L) return r.utcEpoch to "radio"
        if (s.session != 0L && r.session == s.session) {
            val elapsed = (s.uptimeMs - r.startedMs) and U32
            return (s.hostEpoch - elapsed / 1000.0).toLong() to "pc_estimated"
        }
        return null to "unknown"
    }

    private val DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
    private val TIME = DateTimeFormatter.ofPattern("HHmmss").withZone(ZoneOffset.UTC)

    fun toAdif(j: Ft8Journal): AdifResult {
        val text = ArrayList<String>()
        text.add("G106 OPEN FT8 QSO journal")
        text.add(adifField("ADIF_VER", "3.1.6") + adifField("PROGRAMID", PROGRAM) + adifField("PROGRAMVERSION", "1.0") + "<EOH>")
        var missing = 0; var estimated = 0
        for (r in j.records) {
            val f = ArrayList<Pair<String, Any>>()
            f += "STATION_CALLSIGN" to r.stationCall; f += "CALL" to r.callsign; f += "MODE" to "FT8"
            f += "FREQ" to fmtFixed(r.frequencyHz / 1_000_000.0, 6)
            f += "MY_GRIDSQUARE" to r.sentGrid; f += "GRIDSQUARE" to r.receivedGrid
            f += "RST_SENT" to r.rstSent; f += "RST_RCVD" to r.rstReceived
            val (epoch, source) = utcStart(r, j.snapshot)
            if (epoch != null) {
                val start = Instant.ofEpochSecond(epoch)
                val finish = Instant.ofEpochSecond(epoch + r.durationMs / 1000)
                f += "QSO_DATE" to DATE.format(start); f += "TIME_ON" to TIME.format(start)
                f += "QSO_DATE_OFF" to DATE.format(finish); f += "TIME_OFF" to TIME.format(finish)
                if (source == "pc_estimated") estimated++
            } else {
                missing++
                f += "COMMENT" to "UTC unknown: radio power-cycled before time synchronization/download"
            }
            f += "APP_G106OPEN_SEQUENCE" to r.sequence; f += "APP_G106OPEN_TIME_SOURCE" to source
            text.add(f.filter { it.second.toString().isNotEmpty() }.joinToString(" ") { adifField(it.first, it.second) } + " <EOR>")
        }
        return AdifResult(text.joinToString("\n") + "\n", missing, estimated)
    }

    private fun jsonStr(s: String) = buildString {
        append('"')
        for (ch in s) when {
            ch == '"' -> append("\\\""); ch == '\\' -> append("\\\\")
            ch.code < 32 -> append("\\u%04x".format(ch.code)); else -> append(ch)
        }
        append('"')
    }

    /** Backup JSON del giornale (stessa struttura del core Python). */
    fun toJson(j: Ft8Journal): String {
        val s = j.snapshot
        val host = java.math.BigDecimal(java.lang.Double.toString(s.hostEpoch)).toPlainString()
        val recs = j.records.joinToString(",\n") { r ->
            """    {
      "sequence": ${r.sequence},
      "utc_epoch": ${r.utcEpoch},
      "frequency_hz": ${r.frequencyHz},
      "station_call": ${jsonStr(r.stationCall)},
      "callsign": ${jsonStr(r.callsign)},
      "sent_grid": ${jsonStr(r.sentGrid)},
      "received_grid": ${jsonStr(r.receivedGrid)},
      "rst_sent": ${jsonStr(r.rstSent)},
      "rst_received": ${jsonStr(r.rstReceived)},
      "session": ${r.session},
      "started_ms": ${r.startedMs},
      "duration_ms": ${r.durationMs}
    }"""
        }
        return """{
  "format": "G106_FT8_LOG",
  "version": 1,
  "snapshot": {
    "count": ${s.count},
    "session": ${s.session},
    "uptime_ms": ${s.uptimeMs},
    "radio_utc": ${s.radioUtc},
    "host_epoch": $host,
    "protocol": ${s.protocol}
  },
  "records": [
$recs
  ]
}
"""
    }
}
