package g106.core

/**
 * Dal giornale FT8 scaricato ai QSO del Logbook odierno: ora UTC dei record, deduplica prudente e bozze di QSO.
 * Non scrive niente e non parla con la radio: calcola soltanto un piano ([Plan]) che l'app mostra all'utente.
 * Il file .adi grezzo scaricato resta quello della radio e non viene mai modificato qui.
 *
 * Ora UTC di ogni record, in quest'ordine:
 *  1. RADIO: la radio l'ha scritta (e ha un valore plausibile);
 *  2. UPTIME: ricostruita dall'uptime nella stessa sessione della radio (la stessa regola già usata per l'ADIF);
 *  3. SESSION: mancava → stimata nella finestra [inizio, fine] della sessione FT8 osservata in memoria
 *     (mai oltre ±[TOLERANCE_S] da quella finestra);
 *  4. ACQUISITION: nessuna sessione osservata → ora di acquisizione del download.
 */
object Ft8Merge {
    /** Prima di questa data un'ora UTC della radio non può essere vera (orologio non sincronizzato): conta come mancante. */
    const val MIN_VALID_EPOCH = 1_577_836_800L          // 2020-01-01
    /** Margine massimo, in secondi, oltre i bordi della finestra osservata. */
    const val TOLERANCE_S = 300L
    /** Due QSO con stessa stazione, banda e modo più vicini di così (ora certa) sono lo stesso collegamento. */
    const val DEDUPE_S = 600L
    /** Come sopra, ma quando l'ora è stimata (meno precisa). */
    const val DEDUPE_EST_S = 1200L
    /** Sessioni separate da meno di così contano come un'unica attività. */
    private const val MERGE_GAP_S = 3600L
    private const val MAX_DUR_S = 600L

    enum class TimeSource { RADIO, UPTIME, SESSION, ACQUISITION }

    /** Un record con l'ora scelta (inizio e fine in secondi epoch UTC). */
    data class Item(val record: Ft8Record, val startEpoch: Long, val endEpoch: Long, val source: TimeSource) {
        val estimated get() = source == TimeSource.SESSION || source == TimeSource.ACQUISITION
    }

    class Plan(
        val items: List<Item>,
        /** Quelli che verrebbero aggiunti al Logbook. */
        val toAdd: List<Item>,
        val duplicates: Int,
        val invalid: Int,
        val fromRadio: Int,
        val fromUptime: Int,
        val estimatedBySession: Int,
        val estimatedByAcquisition: Int,
        /** Finestra usata per la stima (secondi epoch), se è stata usata. */
        val windowStartS: Long?,
        val windowEndS: Long?,
    ) {
        val estimated get() = estimatedBySession + estimatedByAcquisition
    }

    /** Finestra (secondi) che riassume l'attività FT8 più recente prima dell'acquisizione, o null se non ce n'è. */
    fun envelope(windows: List<Ft8Window>, acquisitionS: Long): Pair<Long, Long>? {
        val w = windows.filter { it.startUtcMs / 1000 <= acquisitionS + TOLERANCE_S }.sortedBy { it.startUtcMs }
        if (w.isEmpty()) return null
        var start = w.last().startUtcMs / 1000
        val end = maxOf(w.last().endUtcMs / 1000, start)
        for (i in w.size - 2 downTo 0) {
            val prevEnd = w[i].endUtcMs / 1000
            if (start - prevEnd <= MERGE_GAP_S) start = minOf(start, w[i].startUtcMs / 1000) else break
        }
        return start to end
    }

    private fun dur(r: Ft8Record) = (r.durationMs / 1000).coerceIn(0, MAX_DUR_S)

    /** Ora dei record, nell'ordine cronologico (sequenza). */
    fun resolve(j: Ft8Journal, windows: List<Ft8Window>): List<Item> {
        val snap = j.snapshot
        val acq = snap.hostEpoch.toLong()
        val recs = j.records.sortedBy { it.sequence }
        val known = HashMap<Long, Item>()
        val unknown = ArrayList<Ft8Record>()
        for (r in recs) {
            if (r.utcEpoch >= MIN_VALID_EPOCH) {
                known[r.sequence] = Item(r, r.utcEpoch, r.utcEpoch + dur(r), TimeSource.RADIO)
            } else {
                // stessa regola dell'ADIF: uptime della stessa sessione; l'epoch non plausibile si tratta come assente
                val (e, src) = Ft8Log.utcStart(r.copy(utcEpoch = 0), snap)
                if (e != null && src == "pc_estimated") known[r.sequence] = Item(r, e, e + dur(r), TimeSource.UPTIME)
                else unknown.add(r)
            }
        }
        if (unknown.isNotEmpty()) {
            val env = envelope(windows, acq)
            val starts = if (env != null) place(unknown, env.first, env.second) else fallback(unknown, acq)
            val src = if (env != null) TimeSource.SESSION else TimeSource.ACQUISITION
            for ((i, r) in unknown.withIndex()) known[r.sequence] = Item(r, starts[i], starts[i] + dur(r), src)
        }
        return recs.map { known.getValue(it.sequence) }
    }

    /** Offset (s) di ogni record dal primo, se sono tutti nella stessa sessione della radio (l'uptime è esatto); altrimenti null. */
    private fun offsets(u: List<Ft8Record>): LongArray? {
        if (u.any { it.session != u[0].session }) return null
        return LongArray(u.size) { ((u[it].startedMs - u[0].startedMs) and Ft8Log.U32) / 1000 }
    }

    /** Distribuisce [u] (in ordine cronologico) nella finestra [s, e] con al più ±[TOLERANCE_S] di sforamento. */
    private fun place(u: List<Ft8Record>, s: Long, e: Long): List<Long> {
        val len = e - s
        val rel = offsets(u)
        if (rel != null) {
            val span = rel.last() + dur(u.last())
            if (span <= len + 2 * TOLERANCE_S) {
                // gli intervalli veri tra un QSO e l'altro si conservano; il blocco sta al centro della finestra
                val first = (s + (len - span) / 2).coerceIn(s - TOLERANCE_S, e + TOLERANCE_S - span)
                return rel.map { first + it }
            }
            if (rel.last() > 0) {
                // più lungo della finestra: si comprime in [s, e]
                val usable = maxOf(len - dur(u.last()), 0L).toDouble()
                val f = usable / rel.last()
                return rel.map { s + Math.round(it * f) }
            }
        }
        // distribuzione uniforme
        val slot = len.toDouble() / u.size
        return u.mapIndexed { i, r -> (s + Math.round((i + 0.5) * slot - dur(r) / 2.0)).coerceIn(s, maxOf(s, e)) }
    }

    /** Senza storico: l'ora di acquisizione. Se l'uptime lo permette i QSO restano distanziati come in realtà, finendo all'acquisizione. */
    private fun fallback(u: List<Ft8Record>, acq: Long): List<Long> {
        val rel = offsets(u) ?: return u.map { acq }
        val span = rel.last() + dur(u.last())
        return rel.map { acq - span + it }
    }

    private fun bandOf(r: Ft8Record) = Bands.of(r.frequencyHz.toInt())

    private fun validCall(r: Ft8Record) = Logbook.isValidCall(Logbook.cleanCall(r.callsign)) && r.frequencyHz in 100_000..2_000_000_000

    /**
     * Piano di unione nel Logbook. [existing] = QSO già presenti (di solito tutti quelli dell'app). Un record è un doppione se
     * esiste già un QSO FT8 con la stessa stazione e banda a meno di [DEDUPE_S] ([DEDUPE_EST_S] se l'ora è stimata), oppure se
     * nello stesso download ne compare un altro identico (stessa stazione, banda e secondo).
     */
    fun plan(j: Ft8Journal, windows: List<Ft8Window>, existing: List<Qso>): Plan {
        val items = resolve(j, windows)
        val add = ArrayList<Item>()
        val seen = HashSet<String>()
        var dup = 0; var bad = 0
        for (it in items) {
            val r = it.record
            if (!validCall(r)) { bad++; continue }
            val call = Logbook.cleanCall(r.callsign); val band = bandOf(r)
            val tol = if (it.estimated) DEDUPE_EST_S else DEDUPE_S
            val already = band.isNotEmpty() && existing.any { q ->
                q.mode.mode == "FT8" && q.band == band && Logbook.cleanCall(q.call) == call && Math.abs(q.epochSec - it.startEpoch) <= tol
            }
            if (already || !seen.add("$call|$band|${it.startEpoch}")) { dup++; continue }
            add.add(it)
        }
        val env = if (items.any { it.source == TimeSource.SESSION }) envelope(windows, j.snapshot.hostEpoch.toLong()) else null
        return Plan(
            items, add, dup, bad,
            items.count { it.source == TimeSource.RADIO }, items.count { it.source == TimeSource.UPTIME },
            items.count { it.source == TimeSource.SESSION }, items.count { it.source == TimeSource.ACQUISITION },
            env?.first, env?.second,
        )
    }

    /** Bozza di QSO per [Logbook.save]: ruolo e referenze li decide il Logbook al salvataggio, come per un QSO inserito a mano. */
    fun draft(it: Item) = QsoDraft(
        call = it.record.callsign, freqHz = it.record.frequencyHz.toInt(), mode = ModeSel("FT8"),
        rstSent = it.record.rstSent, rstRcvd = it.record.rstReceived, epochSec = it.startEpoch,
    )
}
