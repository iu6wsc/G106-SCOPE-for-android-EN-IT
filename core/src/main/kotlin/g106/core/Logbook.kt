package g106.core

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Logbook minimale per l'uso sul campo: UNA operazione per giorno UTC (creata da sola al primo QSO), eventuali
 * operazioni extra solo su richiesta dell'utente, QSO con stato «Mia attivazione» / «Hunter» fissato al momento del
 * salvataggio (mai retroattivo) ed esportazione ADIF pulita. Tutto puro e testabile: i file e le viste stanno nell'app.
 */

/** Ruolo con cui è stato salvato un QSO. */
enum class QsoRole(val key: String) {
    ACTIVATION("act"), HUNTER("hunt");

    val label get() = if (this == ACTIVATION) "Mia attivazione" else "Hunter"

    companion object {
        fun fromKey(k: String?) = entries.firstOrNull { it.key == k } ?: HUNTER
    }
}

/** Modo in termini ADIF: [mode] e, se serve, [submode] (es. SSB/USB, MFSK/FT4). */
data class ModeSel(val mode: String, val submode: String = "") {
    /** Nome breve da mostrare: USB, LSB, CW, FT8, FT4… */
    val label get() = submode.ifEmpty { mode }
}

/** Famiglie di rapporto: decidono i valori predefiniti e i preset rapidi. */
enum class RstKind(val default: String, val presets: List<String>) {
    PHONE("59", listOf("59", "57", "55", "53")),
    CW("599", listOf("599", "579", "559", "539")),
    DIGITAL("-10", listOf("-05", "-10", "-15", "-20"));
}

object LogModes {
    /** Voci offerte quando si sceglie il modo a mano. */
    val LABELS = listOf("LSB", "USB", "CW", "AM", "FM", "FT8", "FT4", "RTTY", "PSK31", "JS8")

    fun of(label: String): ModeSel = when (label.uppercase()) {
        "LSB" -> ModeSel("SSB", "LSB")
        "USB" -> ModeSel("SSB", "USB")
        "CW", "CWR" -> ModeSel("CW")
        "AM" -> ModeSel("AM")
        "FM", "NFM" -> ModeSel("FM")
        "FT8" -> ModeSel("FT8")
        "FT4" -> ModeSel("MFSK", "FT4")
        "JS8" -> ModeSel("MFSK", "JS8")
        "RTTY" -> ModeSel("RTTY")
        "PSK31", "PSK" -> ModeSel("PSK", "PSK31")
        else -> ModeSel("SSB", "USB")
    }

    private val DIGITAL_SPOT = setOf("FT8", "FT4", "JS8", "RTTY", "PSK31", "PSK")

    /**
     * Modo ADIF dal modo della radio (LSB, L-D, USB, U-D, CW, CWR, NFM, AM, WFM…). Nei modi «digitali» (L-D/U-D) la
     * radio non dice quale: si usa il modo indicato dallo spot, altrimenti FT8 (modificabile dall'utente).
     */
    fun fromRadio(radioMode: String, spotMode: String = ""): ModeSel {
        val r = radioMode.trim().uppercase()
        return when {
            r == "L-D" || r == "U-D" -> {
                val s = spotMode.trim().uppercase()
                if (s in DIGITAL_SPOT) of(s) else of("FT8")
            }
            r.startsWith("WFM") -> ModeSel("FM")
            else -> of(r)
        }
    }

    fun rstKind(m: ModeSel): RstKind = when {
        m.mode == "CW" || m.mode == "RTTY" || m.mode == "PSK" -> RstKind.CW
        m.mode == "FT8" || m.mode == "MFSK" -> RstKind.DIGITAL
        else -> RstKind.PHONE
    }
}

/** Bande radioamatoriali (limiti ADIF) da una frequenza in Hz; stringa vuota se fuori banda. */
object Bands {
    private val TABLE = listOf(
        Triple(1_800_000, 2_000_000, "160M"), Triple(3_500_000, 4_000_000, "80M"), Triple(5_060_000, 5_450_000, "60M"),
        Triple(7_000_000, 7_300_000, "40M"), Triple(10_100_000, 10_150_000, "30M"), Triple(14_000_000, 14_350_000, "20M"),
        Triple(18_068_000, 18_168_000, "17M"), Triple(21_000_000, 21_450_000, "15M"), Triple(24_890_000, 24_990_000, "12M"),
        Triple(28_000_000, 29_700_000, "10M"), Triple(50_000_000, 54_000_000, "6M"), Triple(144_000_000, 148_000_000, "2M"),
    )

    fun of(hz: Int): String = TABLE.firstOrNull { hz in it.first..it.second }?.third ?: ""
}

/** Un collegamento. Il ruolo e le mie referenze sono quelli attivi al momento del salvataggio. */
data class Qso(
    val id: Long,
    val epochSec: Long,
    val call: String,
    /** 0 = frequenza sconosciuta. */
    val freqHz: Int,
    val mode: ModeSel,
    val rstSent: String,
    val rstRcvd: String,
    val role: QsoRole,
    /** Attività della stazione chiamata (POTA, SOTA, WWFF, IOTA) e referenza, se note. */
    val theirProgram: String = "",
    val theirRef: String = "",
    /** Solo per «Mia attivazione». */
    val myPota: String = "",
    val mySota: String = "",
) {
    val band get() = Bands.of(freqHz)
}

/** Dati inseriti dall'utente per un QSO (il resto lo decide il logbook al salvataggio). */
data class QsoDraft(
    val call: String,
    val freqHz: Int,
    val mode: ModeSel,
    val rstSent: String,
    val rstRcvd: String,
    val theirProgram: String = "",
    val theirRef: String = "",
    /** null = adesso. */
    val epochSec: Long? = null,
)

/** Esito di [Logbook.dupe]: [sameBand] = già collegata sulla banda in uso; [otherBands] = le altre bande (note) su cui lo è. */
data class Dupe(val sameBand: Boolean, val otherBands: List<String>)

class Operation(val id: Long, var name: String, val day: String, val auto: Boolean, val qsos: MutableList<Qso> = ArrayList()) {
    val greenCount get() = qsos.count { it.role == QsoRole.ACTIVATION }
}

class Logbook {
    val operations = ArrayList<Operation>()
    private var currentId = 0L
    /** Giorno UTC in cui l'utente ha scelto o creato a mano l'operazione corrente (vale solo per quel giorno). */
    private var selectedDay = ""
    private var nextId = 1L

    var txTrigger = false
    var activation = false
    var myPota = ""
    var mySota = ""
    var myCall = ""
    /** Cerca online il nome dell'operatore (solo visualizzazione in app): predefinito ON. */
    var nameLookup = true

    // ------------------------------------------------------------------ operazioni
    /**
     * Operazione in cui finiscono i QSO adesso, senza crearla: quella scelta a mano oggi, altrimenti quella
     * automatica del giorno UTC. Null se oggi non ne esiste ancora nessuna.
     */
    fun current(nowSec: Long): Operation? {
        val today = dayOf(nowSec)
        val sel = operations.firstOrNull { it.id == currentId }
        if (sel != null && selectedDay == today) return sel
        return operations.firstOrNull { it.auto && it.day == today }
    }

    /** Come [current], ma crea l'operazione del giorno se manca (è l'unico caso in cui se ne crea una da sola). */
    fun currentOrCreate(nowSec: Long): Operation {
        current(nowSec)?.let { return it }
        val today = dayOf(nowSec)
        val op = Operation(nextId++, "Operazione $today", today, true)
        operations.add(op)
        currentId = op.id; selectedDay = ""
        return op
    }

    /** Operazione extra, richiesta dall'utente (anche nello stesso giorno): diventa quella corrente. */
    fun newOperation(nowSec: Long): Operation {
        val today = dayOf(nowSec)
        val base = "Operazione $today"
        var n = 2
        while (operations.any { it.name == "$base ($n)" }) n++
        val op = Operation(nextId++, "$base ($n)", today, false)
        operations.add(op)
        currentId = op.id; selectedDay = today
        return op
    }

    fun select(id: Long, nowSec: Long): Boolean {
        if (operations.none { it.id == id }) return false
        currentId = id; selectedDay = dayOf(nowSec)
        return true
    }

    fun deleteOperation(id: Long) {
        operations.removeAll { it.id == id }
        if (currentId == id) { currentId = 0; selectedDay = "" }
    }

    fun operation(id: Long) = operations.firstOrNull { it.id == id }

    /**
     * Controllo «già collegato» (solo informativo): la stazione [call] (nominativo base, quindi anche /P e /M) è già nei QSO
     * dell'operazione [opId] (0 = quella corrente) e su quali bande? [band] = banda in uso ("" se ignota); [excludeId] = QSO in modifica.
     * Ritorna null se non risulta collegata (o se non c'è ancora nessuna operazione).
     */
    fun dupe(nowSec: Long, call: String, band: String, opId: Long = 0L, excludeId: Long = 0L): Dupe? {
        val op = (if (opId != 0L) operation(opId) else current(nowSec)) ?: return null
        val key = Spots.baseCall(cleanCall(call))
        if (key.length < 3) return null
        val bands = ArrayList<String>()
        var same = false
        for (q in op.qsos) {
            if (q.id == excludeId || Spots.baseCall(q.call) != key) continue
            if (band.isNotEmpty() && q.band == band) same = true
            else if (q.band.isNotEmpty() && q.band !in bands) bands.add(q.band)
        }
        if (same || bands.isNotEmpty() || op.qsos.any { it.id != excludeId && Spots.baseCall(it.call) == key }) return Dupe(same, bands)
        return null
    }

    // ------------------------------------------------------------------ QSO
    /** Salva un QSO nell'operazione corrente (creandola se serve) con il ruolo e le referenze attivi adesso. */
    fun save(nowSec: Long, d: QsoDraft): Pair<Operation, Qso> {
        val op = currentOrCreate(nowSec)
        val act = activation
        val q = Qso(
            id = nextId++, epochSec = d.epochSec ?: nowSec, call = cleanCall(d.call), freqHz = d.freqHz, mode = d.mode,
            rstSent = cleanRst(d.rstSent, LogModes.rstKind(d.mode).default), rstRcvd = cleanRst(d.rstRcvd, LogModes.rstKind(d.mode).default),
            role = if (act) QsoRole.ACTIVATION else QsoRole.HUNTER,
            theirProgram = d.theirProgram, theirRef = d.theirRef,
            myPota = if (act) myPota else "", mySota = if (act) mySota else "",
        )
        op.qsos.add(q)
        op.qsos.sortBy { it.epochSec }
        return op to q
    }

    /** Sostituisce un QSO esistente (modifica); ruolo e mie referenze restano quelli del momento del salvataggio. */
    fun update(opId: Long, q: Qso): Boolean {
        val op = operation(opId) ?: return false
        val i = op.qsos.indexOfFirst { it.id == q.id }
        if (i < 0) return false
        op.qsos[i] = q
        op.qsos.sortBy { it.epochSec }
        return true
    }

    fun deleteQso(opId: Long, qsoId: Long): Boolean = operation(opId)?.qsos?.removeAll { it.id == qsoId } ?: false

    /** Riga per il menu: stato del trigger, ruolo e QSO di oggi. */
    fun summary(nowSec: Long): String {
        val n = current(nowSec)?.qsos?.size ?: 0
        return "${if (activation) "Mia attivazione" else "Hunter"} · TX trigger ${if (txTrigger) "ON" else "OFF"} · $n QSO"
    }

    // ------------------------------------------------------------------ salvataggio (JSON)
    fun toJson(): String {
        val sb = StringBuilder()
        sb.append("{\"v\":1,\"txTrigger\":").append(txTrigger).append(",\"activation\":").append(activation)
        sb.append(",\"nameLookup\":").append(nameLookup)
        sb.append(",\"myPota\":").append(jq(myPota)).append(",\"mySota\":").append(jq(mySota)).append(",\"myCall\":").append(jq(myCall))
        sb.append(",\"currentId\":").append(currentId).append(",\"selectedDay\":").append(jq(selectedDay)).append(",\"nextId\":").append(nextId)
        sb.append(",\"operations\":[")
        for ((i, op) in operations.withIndex()) {
            if (i > 0) sb.append(',')
            sb.append("{\"id\":").append(op.id).append(",\"name\":").append(jq(op.name)).append(",\"day\":").append(jq(op.day))
            sb.append(",\"auto\":").append(op.auto).append(",\"qsos\":[")
            for ((j, q) in op.qsos.withIndex()) {
                if (j > 0) sb.append(',')
                sb.append("{\"id\":").append(q.id).append(",\"t\":").append(q.epochSec).append(",\"call\":").append(jq(q.call))
                sb.append(",\"f\":").append(q.freqHz).append(",\"mode\":").append(jq(q.mode.mode)).append(",\"sub\":").append(jq(q.mode.submode))
                sb.append(",\"rs\":").append(jq(q.rstSent)).append(",\"rr\":").append(jq(q.rstRcvd)).append(",\"role\":").append(jq(q.role.key))
                sb.append(",\"tp\":").append(jq(q.theirProgram)).append(",\"tr\":").append(jq(q.theirRef))
                sb.append(",\"mp\":").append(jq(q.myPota)).append(",\"ms\":").append(jq(q.mySota)).append('}')
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    companion object {
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)

        fun dayOf(epochSec: Long): String = DAY.format(Instant.ofEpochSecond(epochSec))

        private fun jq(s: String) = buildString {
            append('"')
            for (ch in s) when {
                ch == '"' -> append("\\\""); ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n"); ch == '\r' -> append("\\r"); ch == '\t' -> append("\\t")
                ch < ' ' -> append(String.format(Locale.US, "\\u%04x", ch.code))
                else -> append(ch)
            }
            append('"')
        }

        @Suppress("UNCHECKED_CAST")
        private fun Any?.obj() = this as? Map<String, Any?> ?: emptyMap()
        private fun Map<String, Any?>.s(k: String) = (this[k] as? String) ?: ""
        private fun Map<String, Any?>.n(k: String) = (this[k] as? Double)?.toLong() ?: 0L
        private fun Map<String, Any?>.b(k: String) = this[k] as? Boolean ?: false

        /** Ricostruisce il logbook da [toJson]. Lancia IllegalArgumentException se il testo non è JSON valido. */
        fun fromJson(text: String): Logbook {
            val root = JsonLite.parse(text).obj()
            val lb = Logbook()
            lb.txTrigger = root.b("txTrigger"); lb.activation = root.b("activation")
            lb.myPota = root.s("myPota"); lb.mySota = root.s("mySota"); lb.myCall = root.s("myCall")
            lb.nameLookup = root["nameLookup"] as? Boolean ?: true
            lb.currentId = root.n("currentId"); lb.selectedDay = root.s("selectedDay")
            var maxId = 0L
            for (o in (root["operations"] as? List<*>) ?: emptyList<Any?>()) {
                val m = o.obj()
                val op = Operation(m.n("id"), m.s("name"), m.s("day"), m.b("auto"))
                maxId = maxOf(maxId, op.id)
                for (qq in (m["qsos"] as? List<*>) ?: emptyList<Any?>()) {
                    val x = qq.obj()
                    val q = Qso(
                        id = x.n("id"), epochSec = x.n("t"), call = x.s("call"), freqHz = x.n("f").toInt(),
                        mode = ModeSel(x.s("mode").ifEmpty { "SSB" }, x.s("sub")), rstSent = x.s("rs"), rstRcvd = x.s("rr"),
                        role = QsoRole.fromKey(x.s("role")), theirProgram = x.s("tp"), theirRef = x.s("tr"),
                        myPota = x.s("mp"), mySota = x.s("ms"),
                    )
                    maxId = maxOf(maxId, q.id)
                    op.qsos.add(q)
                }
                lb.operations.add(op)
            }
            lb.nextId = maxOf(root.n("nextId"), maxId + 1, 1L)
            return lb
        }

        // -------------------------------------------------------------- pulizia dei campi
        /** Nominativo in maiuscolo con soli caratteri validi (lettere, cifre, «/»). */
        fun cleanCall(s: String): String = s.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' || it == '/' }

        fun isValidCall(c: String) = c.length in 3..15 && c.any { it.isDigit() } && c.any { it in 'A'..'Z' } &&
            !c.startsWith("/") && !c.endsWith("/") && !c.contains("//")

        /** Rapporto RST: cifre, «+», «-» e lettere, al massimo 4 caratteri; vuoto = [fallback]. */
        fun cleanRst(s: String, fallback: String): String {
            val t = s.trim().uppercase().filter { it in '0'..'9' || it in 'A'..'Z' || it == '+' || it == '-' }.take(4)
            return t.ifEmpty { fallback }
        }

        private val POTA_FMT = Regex("^[A-Z0-9]{1,3}-\\d{4,5}(@[A-Z0-9-]+)?$")
        private val SOTA_FMT = Regex("^[A-Z0-9]{1,3}/[A-Z]{2}-\\d{3}$")

        /** Mie referenze: maiuscolo, senza spazi, elenco separato da virgole. */
        fun cleanRefList(s: String): String =
            s.uppercase().split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")

        fun looksLikePota(list: String) = list.isEmpty() || list.split(',').all { POTA_FMT.matches(it) }
        fun looksLikeSota(ref: String) = ref.isEmpty() || SOTA_FMT.matches(ref)

        /** Riconosce attività e referenza di una stazione dal testo (es. «I-1234» → POTA). Testo non riconosciuto: attività vuota. */
        fun parseRef(text: String): Pair<String, String> {
            val t = text.trim().uppercase().replace(" ", "")
            if (t.isEmpty()) return "" to ""
            val c = Spots.classify(t)
            val p = SpotTag.primary(c.tags)
            return if (p != 0 && c.ref.isNotEmpty()) SpotTag.label(p) to c.ref else "" to t
        }

        // -------------------------------------------------------------- data e ora UTC inserite a mano
        /** «2026-12-17», «20261217» o «17/12/2026» + «14:05», «1405» o «14:05:30» → secondi epoch UTC, oppure null. */
        fun parseDateTime(date: String, time: String): Long? {
            return try {
                val d = date.trim()
                val day = when {
                    Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(d) -> LocalDate.parse(d)
                    Regex("^\\d{8}$").matches(d) -> LocalDate.of(d.substring(0, 4).toInt(), d.substring(4, 6).toInt(), d.substring(6, 8).toInt())
                    Regex("^\\d{1,2}/\\d{1,2}/\\d{4}$").matches(d) -> {
                        val p = d.split('/'); LocalDate.of(p[2].toInt(), p[1].toInt(), p[0].toInt())
                    }
                    else -> return null
                }
                val t = time.trim()
                val tm = when {
                    Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$").matches(t) -> {
                        val p = t.split(':'); LocalTime.of(p[0].toInt(), p[1].toInt(), p.getOrNull(2)?.toInt() ?: 0)
                    }
                    Regex("^\\d{4}$").matches(t) -> LocalTime.of(t.substring(0, 2).toInt(), t.substring(2, 4).toInt())
                    Regex("^\\d{6}$").matches(t) -> LocalTime.of(t.substring(0, 2).toInt(), t.substring(2, 4).toInt(), t.substring(4, 6).toInt())
                    else -> return null
                }
                LocalDateTime.of(day, tm).toEpochSecond(ZoneOffset.UTC)
            } catch (_: Exception) {
                null
            }
        }

        fun timeText(epochSec: Long): String = TIME_HM.format(Instant.ofEpochSecond(epochSec))
        fun dateText(epochSec: Long): String = DAY.format(Instant.ofEpochSecond(epochSec))
        private val TIME_HM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC)

        /** «7.074» (MHz con 3 decimali) oppure «—» se la frequenza non è nota. */
        fun mhzText(hz: Int): String = if (hz <= 0) "—" else String.format(Locale.US, "%.3f", hz / 1e6)

        /** Nome file sicuro per l'esportazione (solo lettere, cifre, «-» e «_»); [title] = nome da mostrare (di norma [Operation.name]). */
        fun fileName(op: Operation, title: String = op.name): String {
            val core = title.replace(" ", "_").filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifEmpty { "operazione" }
            return "G106_$core.adi"
        }

        private val OP_NAME = Regex("^Operazione (\\d{4}-\\d{2}-\\d{2})(?: \\((\\d+)\\))?$")

        /** Giorno e numero d'ordine di un'operazione col nome standard («Operazione 2026-12-17 (2)» → 2026-12-17, 2), altrimenti null. */
        fun parseOpName(name: String): Pair<String, Int>? =
            OP_NAME.find(name)?.let { it.groupValues[1] to (it.groupValues[2].toIntOrNull() ?: 1) }
    }
}

/** Esportazione ADIF 3.1.4 (.adi) in puro ASCII, con la lunghezza di ogni campo contata sui caratteri scritti. */
object Adif {
    const val PROGRAM = "G106 Scope"
    const val VERSION = "1.0"

    /** Toglie accenti e caratteri non ASCII e porta a capo/tabulazioni a spazio: i campi ADIF standard sono solo ASCII. */
    fun ascii(s: String): String {
        val d = Normalizer.normalize(s, Normalizer.Form.NFD)
        val sb = StringBuilder()
        for (ch in d) when {
            ch == '\n' || ch == '\r' || ch == '\t' -> sb.append(' ')
            ch.code in 0x20..0x7E -> sb.append(ch)
            else -> {}
        }
        return sb.toString().trim()
    }

    /** «<NOME:lunghezza>valore», oppure stringa vuota se il valore è vuoto. */
    fun field(name: String, value: String): String {
        val v = ascii(value)
        return if (v.isEmpty()) "" else "<$name:${v.length}>$v"
    }

    private val DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
    private val TIME = DateTimeFormatter.ofPattern("HHmmss").withZone(ZoneOffset.UTC)

    /** [title]: nome dell'operazione scritto nella riga di intestazione (di norma quello mostrato all'utente nella sua lingua). */
    fun toAdif(op: Operation, myCall: String, nowSec: Long, title: String = op.name): String {
        val out = StringBuilder()
        out.append("G106 Scope logbook - ").append(ascii(title)).append('\n')
        out.append(field("ADIF_VER", "3.1.4")).append(field("PROGRAMID", PROGRAM)).append(field("PROGRAMVERSION", VERSION))
        out.append(field("CREATED_TIMESTAMP", DATE.format(Instant.ofEpochSecond(nowSec)) + " " + TIME.format(Instant.ofEpochSecond(nowSec))))
        out.append("<EOH>\n\n")
        val station = Logbook.cleanCall(myCall)
        for (q in op.qsos) {
            val t = Instant.ofEpochSecond(q.epochSec)
            val f = ArrayList<String>()
            f += field("STATION_CALLSIGN", station)
            f += field("CALL", q.call)
            f += field("QSO_DATE", DATE.format(t))
            f += field("TIME_ON", TIME.format(t))
            if (q.freqHz > 0) {
                f += field("BAND", q.band)
                f += field("FREQ", String.format(Locale.US, "%.6f", q.freqHz / 1e6))
            }
            f += field("MODE", q.mode.mode)
            f += field("SUBMODE", q.mode.submode)
            f += field("RST_SENT", q.rstSent)
            f += field("RST_RCVD", q.rstRcvd)
            if (q.theirRef.isNotEmpty()) when (q.theirProgram) {
                "POTA" -> f += field("POTA_REF", q.theirRef)
                "SOTA" -> f += field("SOTA_REF", q.theirRef)
                "WWFF" -> f += field("WWFF_REF", q.theirRef)
                "IOTA" -> f += field("IOTA", q.theirRef)
                else -> f += field("COMMENT", "Ref: " + q.theirRef)
            }
            if (q.role == QsoRole.ACTIVATION) {
                f += field("MY_POTA_REF", q.myPota)
                f += field("MY_SOTA_REF", q.mySota)
            }
            out.append(f.filter { it.isNotEmpty() }.joinToString(" ")).append(" <EOR>\n")
        }
        return out.toString()
    }
}
