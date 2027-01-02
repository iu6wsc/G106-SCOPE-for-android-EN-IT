package g106.core

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs

/** Attività riconosciute in uno spot (maschera di bit: uno spot può averne più d'una, es. POTA + WWFF). */
object SpotTag {
    const val POTA = 1
    const val SOTA = 2
    const val WWFF = 4
    const val IOTA = 8

    fun label(tag: Int) = when (tag) { POTA -> "POTA"; SOTA -> "SOTA"; WWFF -> "WWFF"; IOTA -> "IOTA"; else -> "DX" }

    /** Attività principale (per colore ed etichetta): POTA > SOTA > WWFF > IOTA, altrimenti 0 = spot DX generico. */
    fun primary(tags: Int) = when {
        tags and POTA != 0 -> POTA
        tags and SOTA != 0 -> SOTA
        tags and WWFF != 0 -> WWFF
        tags and IOTA != 0 -> IOTA
        else -> 0
    }
}

/** Da dove arrivano gli spot. */
enum class SpotSource(val label: String) { HAMQTH("HamQTH"), POTA("POTA"), SOTA("SOTA") }

/** Filtro scelto dall'utente. [sources]: i feed che servono davvero per quel filtro (meno dati scaricati). */
enum class SpotFilter(val key: String, val title: String, val sub: String, val mask: Int, val sources: Set<SpotSource>) {
    ALL("all", "Tutti gli spot", "Intero cluster: ogni stazione spottata", 0,
        setOf(SpotSource.HAMQTH, SpotSource.POTA, SpotSource.SOTA)),
    POTA("pota", "Solo POTA", "Parks on the Air", SpotTag.POTA, setOf(SpotSource.HAMQTH, SpotSource.POTA)),
    SOTA("sota", "Solo SOTA", "Summits on the Air", SpotTag.SOTA, setOf(SpotSource.HAMQTH, SpotSource.SOTA)),
    WWFF("wwff", "Solo WWFF", "World Wide Flora & Fauna (dai commenti del cluster)", SpotTag.WWFF, setOf(SpotSource.HAMQTH)),
    IOTA("iota", "Solo IOTA", "Islands on the Air (dai commenti del cluster)", SpotTag.IOTA, setOf(SpotSource.HAMQTH));

    companion object {
        fun fromKey(k: String?) = entries.firstOrNull { it.key == k } ?: ALL
    }
}

data class Spot(
    val call: String,
    val freqHz: Int,
    val tags: Int,
    val ref: String,
    val place: String,
    val mode: String,
    val comment: String,
    val timeSec: Long,
    val source: SpotSource,
) {
    val primary get() = SpotTag.primary(tags)

    /** "POTA I-1234 · FT8 · 14.074" (+ età se nota). */
    fun detail(nowSec: Long? = null, nowText: String = "ora", agoFormat: String = "%d min fa"): String {
        val parts = ArrayList<String>()
        val act = ArrayList<String>()
        for (t in listOf(SpotTag.POTA, SpotTag.SOTA, SpotTag.WWFF, SpotTag.IOTA)) if (tags and t != 0) act.add(SpotTag.label(t))
        val head = (act.joinToString("+") + (if (ref.isNotEmpty()) " $ref" else "")).trim()
        if (head.isNotEmpty()) parts.add(head)
        if (mode.isNotEmpty()) parts.add(mode)
        parts.add(String.format(Locale.US, "%.3f", freqHz / 1e6))
        if (nowSec != null) {
            val m = ((nowSec - timeSec) / 60).coerceAtLeast(0)
            parts.add(if (m < 1) nowText else String.format(Locale.US, agoFormat, m))
        }
        return parts.joinToString(" · ")
    }
}

/**
 * Spot del DX-Cluster: lettura dei feed (HamQTH, POTA, SOTA), riconoscimento di POTA/SOTA/WWFF/IOTA dai commenti,
 * unione dei duplicati, filtri e ricerca dello spot più vicino a una frequenza. Tutto puro e testabile.
 */
object Spots {
    const val DUP_HZ = 1000

    private val SOTA_WORD = Regex("\\bSOTA\\b")
    private val SOTA_REF = Regex("\\b[A-Z0-9]{1,3}/[A-Z]{2}-\\d{3}\\b")
    private val WWFF_WORD = Regex("\\bWWFF\\b")
    private val WWFF_REF = Regex("\\b[A-Z0-9]{1,3}FF-\\d{4}\\b")
    private val IOTA_WORD = Regex("\\bIOTA\\b")
    private val IOTA_REF = Regex("\\b(?:AF|AN|AS|EU|NA|OC|SA)-\\d{3}\\b")
    private val POTA_WORD = Regex("\\bPOTA\\b")
    private val POTA_REF = Regex("\\b[A-Z]{1,3}-\\d{4,5}\\b")
    private val MODES = listOf("FT8", "FT4", "JS8", "RTTY", "PSK31", "PSK", "SSTV", "CW", "SSB", "USB", "LSB", "AM", "FM")

    class Classified(val tags: Int, val ref: String)

    /** Riconosce l'attività dalle parole chiave e dai formati di riferimento nel commento (es. «POTA I-1234», «I/LO-123»). */
    fun classify(comment: String): Classified {
        val u = comment.uppercase()
        var tags = 0
        var pota = ""; var sota = ""; var wwff = ""; var iota = ""
        SOTA_REF.find(u)?.let { sota = it.value; tags = tags or SpotTag.SOTA }
        if (SOTA_WORD.containsMatchIn(u)) tags = tags or SpotTag.SOTA
        WWFF_REF.find(u)?.let { wwff = it.value; tags = tags or SpotTag.WWFF }
        if (WWFF_WORD.containsMatchIn(u)) tags = tags or SpotTag.WWFF
        IOTA_REF.find(u)?.let { iota = it.value; tags = tags or SpotTag.IOTA }
        if (IOTA_WORD.containsMatchIn(u)) tags = tags or SpotTag.IOTA
        // i riferimenti WWFF (es. IFF-0123) hanno la stessa forma di quelli POTA: si tolgono prima di cercare POTA
        val noWwff = WWFF_REF.replace(u, " ")
        POTA_REF.find(noWwff)?.let { pota = it.value; tags = tags or SpotTag.POTA }
        if (POTA_WORD.containsMatchIn(u)) tags = tags or SpotTag.POTA
        val ref = when (SpotTag.primary(tags)) {
            SpotTag.POTA -> pota; SpotTag.SOTA -> sota; SpotTag.WWFF -> wwff; SpotTag.IOTA -> iota; else -> ""
        }
        return Classified(tags, ref)
    }

    fun guessMode(comment: String): String {
        val u = comment.uppercase()
        return MODES.firstOrNull { Regex("\\b$it\\b").containsMatchIn(u) } ?: ""
    }

    /** Parte di un nominativo da confrontare per riconoscere la stessa stazione (toglie /P, /M, prefissi di paese…). */
    fun baseCall(call: String): String {
        val parts = call.uppercase().split('/').filter { it.isNotEmpty() && it !in setOf("P", "M", "QRP", "MM", "AM", "A", "B", "R") }
        return parts.maxByOrNull { it.length } ?: call.uppercase()
    }

    private fun validCall(c: String) = c.length in 3..15 && c.all { it.isLetterOrDigit() || it == '/' } &&
        c.any { it.isDigit() } && c.any { it.isLetter() }

    // ------------------------------------------------------------------ proprio nominativo (solo visualizzazione)
    /**
     * Chiave per riconoscere la propria stazione: trim + maiuscolo, solo lettere/cifre/«/», poi parte base
     * ([baseCall]: toglie /P, /M, /QRP…, prefissi di paese e cifre di distretto). Vuota se il nominativo non è valido
     * (campo non compilato o sbagliato): in quel caso non si filtra niente.
     */
    fun ownKey(call: String): String {
        val c = call.trim().uppercase().filter { (it in 'A'..'Z') || (it in '0'..'9') || it == '/' }
        if (!validCall(c)) return ""
        return baseCall(c)
    }

    /**
     * Sostituzione pulita di un valore suggerito: dopo la PRIMA modifica da tastiera su un campo precompilato ([proposed]),
     * il testo del campo è [newText] e i caratteri appena inseriti sono [typed] (vuoti se è stata una cancellazione).
     * Ritorna ciò che deve restare nel campo: solo l'input dell'utente, mai «IU6WSC» + «X». Se la tastiera ha riscritto
     * l'intera parola (valore suggerito + carattere, o carattere + valore suggerito) il valore suggerito si toglie.
     */
    fun replaceSuggested(proposed: String, newText: String, typed: String): String = when {
        newText.isEmpty() -> ""
        proposed.isNotEmpty() && newText.length > proposed.length && newText.startsWith(proposed) -> newText.substring(proposed.length)
        proposed.isNotEmpty() && newText.length > proposed.length && newText.endsWith(proposed) -> newText.substring(0, newText.length - proposed.length)
        else -> typed
    }

    /** true se [spotCall] è la stessa stazione di [myCall] (anche con /P, /M, prefisso di paese…). Mai vero se [myCall] non è valido. */
    fun isOwn(spotCall: String, myCall: String): Boolean {
        val mine = ownKey(myCall)
        return mine.isNotEmpty() && ownKey(spotCall) == mine
    }

    /**
     * Toglie dall'elenco gli spot della propria stazione. Serve SOLO per ciò che si mostra (waterfall, aggancio,
     * suggerimenti/precompilazione): l'invio del self-spot non passa da qui e non ne dipende.
     * Senza nominativo valido l'elenco resta identico (stessa istanza).
     */
    fun withoutOwn(spots: List<Spot>, myCall: String): List<Spot> {
        val mine = ownKey(myCall)
        if (mine.isEmpty() || spots.isEmpty()) return spots
        return spots.filter { ownKey(it.call) != mine }
    }

    // ------------------------------------------------------------------ tempo
    private val DATE = Regex("(\\d{4})-(\\d{2})-(\\d{2})")
    private val TIME = Regex("(\\d{2}):?(\\d{2})(?::?(\\d{2}))?")

    /** Secondi epoch (UTC) da epoch numerico, ISO «2026-12-16T13:05:12», «2026-12-16 13:05», «1305»… oppure null. */
    fun parseTime(raw: String, nowSec: Long): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.length >= 9 && s.all { it.isDigit() }) { val v = s.toLongOrNull() ?: return null; return if (v > 100_000_000_000L) v / 1000 else v }
        try {
            val d = DATE.find(s)
            if (d != null) {
                val rest = s.removeRange(d.range)
                val t = TIME.find(rest)
                val (y, mo, da) = d.destructured
                val (h, mi, se) = if (t != null) Triple(t.groupValues[1].toInt(), t.groupValues[2].toInt(), t.groupValues[3].ifEmpty { "0" }.toInt()) else Triple(0, 0, 0)
                return LocalDateTime.of(y.toInt(), mo.toInt(), da.toInt(), h, mi, se).toEpochSecond(ZoneOffset.UTC)
            }
            val t = TIME.find(s) ?: return null
            val h = t.groupValues[1].toInt(); val mi = t.groupValues[2].toInt(); val se = t.groupValues[3].ifEmpty { "0" }.toInt()
            val today = LocalDateTime.ofEpochSecond(nowSec, 0, ZoneOffset.UTC).toLocalDate()
            val base = LocalDateTime.of(today, java.time.LocalTime.of(h, mi, se)).toEpochSecond(ZoneOffset.UTC)
            return if (base > nowSec + 600) base - 86400 else base
        } catch (_: Exception) {
            return null
        }
    }

    // ------------------------------------------------------------------ lettura dei campi
    private val NUMBER = Regex("-?\\d+(?:[.,]\\d+)?")

    private fun Any?.asMap(): Map<String, Any?>? {
        @Suppress("UNCHECKED_CAST")
        return this as? Map<String, Any?>
    }

    private fun text(m: Map<String, Any?>, vararg keys: String): String {
        for (k in keys) {
            when (val v = m[k]) {
                null -> {}
                is String -> if (v.isNotBlank()) return v.trim()
                is Double -> return if (v == Math.rint(v) && abs(v) < 1e15) v.toLong().toString() else v.toString()
                is Boolean -> {}
                else -> {}
            }
        }
        return ""
    }

    private fun number(m: Map<String, Any?>, vararg keys: String): Double? {
        for (k in keys) {
            when (val v = m[k]) {
                is Double -> return v
                is String -> NUMBER.find(v)?.value?.replace(',', '.')?.toDoubleOrNull()?.let { return it }
                else -> {}
            }
        }
        return null
    }

    private fun khzToHz(khz: Double?): Int? = khz?.let { Math.rint(it * 1000.0).toLong() }?.takeIf { it in 100_000..1_000_000_000 }?.toInt()

    /** Frequenza di SOTA: di norma MHz («14.062»); se il numero è grande si interpreta come kHz. */
    private fun mhzToHz(v: Double?): Int? {
        if (v == null) return null
        val hz = if (v < 1000.0) v * 1e6 else v * 1e3
        return Math.rint(hz).toLong().takeIf { it in 100_000..1_000_000_000 }?.toInt()
    }

    private fun items(root: Any?, vararg listKeys: String): List<Map<String, Any?>> {
        val list: List<Any?> = when (root) {
            is List<*> -> root
            is Map<*, *> -> listKeys.firstNotNullOfOrNull { k -> root[k] as? List<*> } ?: root.values.firstOrNull { it is List<*> } as? List<*> ?: emptyList<Any?>()
            else -> emptyList()
        }
        return list.mapNotNull { it.asMap() }
    }

    private fun isQrt(comment: String) = Regex("^\\s*QRT\\b", RegexOption.IGNORE_CASE).containsMatchIn(comment)

    // ------------------------------------------------------------------ feed
    /** HamQTH API v2 (JSON): campi dxcall, freq (kHz), comment, mode, time… (anche racchiusi in {"spots":[…]}). */
    fun parseHamQth(json: String, nowSec: Long): List<Spot> {
        val out = ArrayList<Spot>()
        for (m in items(JsonLite.parse(json), "spots", "data", "result")) {
            val call = text(m, "dxcall", "dx", "call", "callsign").uppercase()
            val hz = khzToHz(number(m, "freq", "frequency")) ?: continue
            if (!validCall(call)) continue
            val comment = text(m, "comment", "comments", "info")
            if (isQrt(comment)) continue
            val c = classify(comment)
            val mode = text(m, "mode").uppercase().ifEmpty { guessMode(comment) }
            out.add(Spot(call, hz, c.tags, c.ref, "", mode, comment, parseTime(text(m, "time", "datetime", "date"), nowSec) ?: nowSec, SpotSource.HAMQTH))
        }
        return out
    }

    /** HamQTH API v1 (CSV, separatore '^'): Call^Freq(kHz)^Ora/Data^Spotter^Commento^… (ripiego se la v2 non risponde). */
    fun parseHamQthCsv(text: String, nowSec: Long): List<Spot> {
        val out = ArrayList<Spot>()
        for (line in text.lineSequence()) {
            val f = line.split('^')
            if (f.size < 5) continue
            val call = f[0].trim().uppercase()
            val hz = khzToHz(f[1].trim().replace(',', '.').toDoubleOrNull()) ?: continue
            if (!validCall(call)) continue
            val comment = f[4].trim()
            if (isQrt(comment)) continue
            val c = classify(comment)
            out.add(Spot(call, hz, c.tags, c.ref, "", guessMode(comment), comment, parseTime(f[2], nowSec) ?: nowSec, SpotSource.HAMQTH))
        }
        return out
    }

    /** POTA (https://api.pota.app/spot/activator): activator, frequency (kHz), mode, reference, name, comments, spotTime. */
    fun parsePota(json: String, nowSec: Long): List<Spot> {
        val out = ArrayList<Spot>()
        for (m in items(JsonLite.parse(json), "spots")) {
            val call = text(m, "activator", "callsign", "dxcall").uppercase()
            val hz = khzToHz(number(m, "frequency", "freq")) ?: continue
            if (!validCall(call)) continue
            val comment = text(m, "comments", "comment")
            if (isQrt(comment)) continue
            val c = classify(comment)
            val ref = text(m, "reference")
            val place = text(m, "name", "parkName")
            out.add(Spot(call, hz, c.tags or SpotTag.POTA, ref.ifEmpty { c.ref }, place,
                text(m, "mode").uppercase().ifEmpty { guessMode(comment) }, comment,
                parseTime(text(m, "spotTime", "time"), nowSec) ?: nowSec, SpotSource.POTA))
        }
        return out
    }

    /** SOTA (https://api2.sota.org.uk/api/spots/-1/all): activatorCallsign, frequency (MHz), mode, associationCode, summitCode, timeStamp. */
    fun parseSota(json: String, nowSec: Long): List<Spot> {
        val out = ArrayList<Spot>()
        for (m in items(JsonLite.parse(json), "spots")) {
            val call = text(m, "activatorCallsign", "activator").uppercase()
            val hz = mhzToHz(number(m, "frequency", "freq")) ?: continue
            if (!validCall(call)) continue
            val comment = text(m, "comments", "comment")
            if (isQrt(comment) || text(m, "type").equals("QRT", ignoreCase = true)) continue
            val assoc = text(m, "associationCode"); val summit = text(m, "summitCode")
            val ref = if (assoc.isNotEmpty() && summit.isNotEmpty()) "$assoc/$summit" else summit
            val c = classify(comment)
            out.add(Spot(call, hz, c.tags or SpotTag.SOTA, ref, text(m, "summitDetails"),
                text(m, "mode").uppercase().ifEmpty { guessMode(comment) }, comment,
                parseTime(text(m, "timeStamp", "time"), nowSec) ?: nowSec, SpotSource.SOTA))
        }
        return out
    }

    // ------------------------------------------------------------------ unione, filtri, ricerca
    /**
     * Unisce gli elenchi dei feed: la stessa stazione (nominativo base) entro [DUP_HZ] è un solo spot, quello più
     * recente, che eredita attività e riferimento (es. un lancio del cluster arricchito dal feed POTA).
     */
    fun merge(lists: List<List<Spot>>): List<Spot> {
        val all = lists.flatten().sortedByDescending { it.timeSec }
        val out = ArrayList<Spot>()
        val byCall = HashMap<String, MutableList<Int>>()
        for (s in all) {
            val b = baseCall(s.call)
            val idx = byCall.getOrPut(b) { ArrayList() }
            val j = idx.firstOrNull { abs(out[it].freqHz - s.freqHz) <= DUP_HZ }
            if (j == null) { idx.add(out.size); out.add(s) }
            else {
                val k = out[j]
                out[j] = k.copy(
                    tags = k.tags or s.tags, ref = k.ref.ifEmpty { s.ref }, place = k.place.ifEmpty { s.place },
                    mode = k.mode.ifEmpty { s.mode }, comment = k.comment.ifEmpty { s.comment })
            }
        }
        return out
    }

    fun matches(s: Spot, filter: SpotFilter) = filter.mask == 0 || s.tags and filter.mask != 0

    /** Spot da mostrare: filtro scelto ed età massima. */
    fun visible(all: List<Spot>, filter: SpotFilter, maxAgeSec: Long, nowSec: Long): List<Spot> =
        all.filter { matches(it, filter) && nowSec - it.timeSec <= maxAgeSec }

    /** Spot più vicino a [freqHz] entro [tolHz] (a parità, il più recente), oppure null. */
    fun nearest(spots: List<Spot>, freqHz: Int, tolHz: Int): Spot? {
        var best: Spot? = null
        var bestD = Int.MAX_VALUE
        for (s in spots) {
            val d = abs(s.freqHz - freqHz)
            if (d > tolHz) continue
            if (d < bestD || (d == bestD && best != null && s.timeSec > best.timeSec)) { best = s; bestD = d }
        }
        return best
    }

    /**
     * Spot a cui agganciarsi con il dito a [raw] Hz; [current] = spot già agganciato (o null).
     *
     * - Bersaglio esatto: lo spot più vicino entro [tolHz] ha sempre la priorità.
     * - Fallback controllato ([looseHz] > [tolHz], usato dalla sensibilità "Preciso"): se la finestra stretta è vuota si
     *   guarda l'intorno fino a [looseHz], ma si aggancia solo se c'è UN candidato netto (il secondo è almeno 1,5 volte
     *   più lontano): altrimenti nessun aggancio, niente scelte a caso tra due spot quasi equidistanti.
     * - Isteresi: agganciati, si resta sullo spot finché il dito non si allontana di 1,4 volte il raggio più largo
     *   ([looseHz]); si passa a un altro solo se è più vicino al dito di un margine proporzionale alla distanza TRA i
     *   due spot (¼ della distanza, al massimo ¼ del raggio). Così con molti spot ravvicinati l'aggancio segue il dito
     *   senza restare sul precedente, e al punto di mezzo non rimbalza avanti e indietro.
     */
    fun pick(spots: List<Spot>, raw: Int, tolHz: Int, current: Spot?, looseHz: Int = tolHz): Spot? {
        if (spots.isEmpty()) return null
        val loose = maxOf(looseHz, tolHz)
        val cand = nearest(spots, raw, tolHz) ?: fallback(spots, raw, tolHz, loose)
        val cur = current?.takeIf { c -> spots.any { same(it, c) } } ?: return cand   // uno spot scaduto non resta agganciato
        val dc = abs(cur.freqHz - raw)
        if (dc > loose * 14 / 10) return cand
        if (cand == null || same(cand, cur)) return cur
        val gap = abs(cand.freqHz - cur.freqHz)
        val margin = minOf(tolHz / 4, gap / 4)
        return if (abs(cand.freqHz - raw) + margin < dc) cand else cur
    }

    /** Candidato dell'intorno largo (tolHz < distanza <= looseHz), solo se netto: il secondo è >= 1,5 volte più lontano. */
    private fun fallback(spots: List<Spot>, raw: Int, tolHz: Int, looseHz: Int): Spot? {
        if (looseHz <= tolHz) return null
        var best: Spot? = null
        var bestD = Int.MAX_VALUE
        var second = Int.MAX_VALUE
        for (s in spots) {
            val d = abs(s.freqHz - raw)
            if (d > looseHz) continue
            if (d < bestD) { second = bestD; best = s; bestD = d } else if (d < second) second = d
        }
        return if (best != null && (second == Int.MAX_VALUE || second.toLong() * 2 >= bestD.toLong() * 3)) best else null
    }

    fun same(a: Spot?, b: Spot?) = a != null && b != null && a.call == b.call && a.freqHz == b.freqHz
}
