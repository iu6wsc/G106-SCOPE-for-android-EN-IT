package g106.core

/**
 * Tracciamento della sessione FT8 SOLO in memoria (nessun file, nessun comando alla radio): una piccola macchina a stati
 * che guarda soltanto dati già noti all'app, cioè frequenza, stato TX e orologio UTC del telefono. Serve a sapere quando
 * "più o meno" si è fatto FT8, per stimare l'ora dei QSO scaricati se la radio non l'aveva (vedi [Ft8Merge]).
 * Puro e testabile: l'ora arriva sempre da fuori.
 */

/** Canali FT8 abituali (frequenza di dial, USB-D) e controllo «sono su un canale FT8?». */
object Ft8Channels {
    val DIAL_HZ = intArrayOf(
        1_840_000, 3_573_000, 5_357_000, 7_074_000, 10_136_000, 14_074_000,
        18_100_000, 21_074_000, 24_915_000, 28_074_000, 50_313_000,
    )

    /** Dial del canale FT8 più vicino a [hz] entro [toleranceHz], oppure null. */
    fun near(hz: Int, toleranceHz: Int): Int? {
        if (hz <= 0) return null
        var best: Int? = null
        for (c in DIAL_HZ) {
            val d = Math.abs(hz - c)
            if (d <= toleranceHz && (best == null || d < Math.abs(hz - best))) best = c
        }
        return best
    }
}

/** Impostazioni del tracciamento. I valori fuori misura vengono riportati nei limiti da [normalized]. */
data class Ft8Config(
    /** Permanenza continua sul canale prima che un TX faccia partire la sessione (1–5 s). */
    val dwellMs: Long = 2_000,
    /** Senza TX per tanto tempo la sessione si chiude (default 10 min). */
    val timeoutMs: Long = 600_000,
    /** Uscita dal canale tollerata prima di chiudere (salti rapidi di controllo). */
    val graceMs: Long = 30_000,
    /** Distanza massima dal dial per dire «sono su FT8». */
    val toleranceHz: Int = 3_000,
    /** Dopo una chiusura si può ancora riprendere per questo tempo. */
    val reopenMs: Long = 20_000,
) {
    fun normalized() = Ft8Config(
        dwellMs.coerceIn(1_000, 5_000), timeoutMs.coerceIn(60_000, 3_600_000), graceMs.coerceIn(5_000, 300_000),
        toleranceHz.coerceIn(500, 10_000), reopenMs.coerceIn(5_000, 120_000),
    )
}

enum class Ft8Origin { AUTO, MANUAL }
enum class Ft8CloseReason { TIMEOUT, TX_OUT_OF_WINDOW, LEFT_WINDOW, MANUAL }

/** Finestra di una sessione: [endUtcMs] è l'ultimo TX visto (o l'ora dello Stop a mano). [open] = ancora in corso. */
data class Ft8Window(
    val startUtcMs: Long, val endUtcMs: Long, val open: Boolean,
    val startOrigin: Ft8Origin, val reason: Ft8CloseReason?,
)

/** Stato per la vista: sessione attiva e possibilità di riprendere una appena chiusa. */
data class Ft8State(val active: Boolean, val startUtcMs: Long, val lastTxUtcMs: Long, val canReopen: Boolean, val reopenLeftMs: Long)

class Ft8SessionTracker(config: Ft8Config = Ft8Config()) {
    var config: Ft8Config = config.normalized()
        set(v) { field = v.normalized() }

    private class Session(val startMs: Long, val origin: Ft8Origin, var lastTxMs: Long) {
        var endMs = 0L
        var reason: Ft8CloseReason? = null
        /** Riferimento per il timeout quando la sessione è stata ripresa: il tempo di attesa riparte da lì. */
        var quietFromMs = startMs
    }

    private var current: Session? = null
    private val closed = ArrayList<Session>()
    private var lastClosed: Session? = null
    private var lastClosedAt = 0L

    private var inSince: Long? = null
    private var outSince: Long? = null
    private var prevTx = false

    val active get() = current != null

    /** Sono su un canale FT8? (anche per decidere se mostrare il chip). */
    fun onChannel(hz: Int) = Ft8Channels.near(hz, config.toleranceHz) != null

    /**
     * Da chiamare spesso (qualche volta al secondo) con ora UTC del telefono in ms, frequenza in Hz (0 = sconosciuta o
     * radio non collegata) e stato TX. Costa pochissimo e non blocca nulla.
     */
    fun update(nowMs: Long, hz: Int, tx: Boolean) {
        val inWin = onChannel(hz)
        if (inWin) { if (inSince == null) inSince = nowMs; outSince = null }
        else { inSince = null; if (outSince == null) outSince = nowMs }
        val rising = tx && !prevTx
        prevTx = tx

        val s = current
        if (s == null) {
            val since = inSince
            if (rising && inWin && since != null && nowMs - since >= config.dwellMs) start(Ft8Origin.AUTO, nowMs)
            return
        }
        if (tx) {
            if (inWin) s.lastTxMs = nowMs
            else close(s, Ft8CloseReason.TX_OUT_OF_WINDOW, s.lastTxMs, nowMs)      // TX fuori da FT8: la sessione finisce all'ultimo TX buono
            return
        }
        if (nowMs - maxOf(s.lastTxMs, s.quietFromMs) > config.timeoutMs) { close(s, Ft8CloseReason.TIMEOUT, s.lastTxMs, nowMs); return }
        val out = outSince
        if (!inWin && out != null && nowMs - out > config.graceMs) close(s, Ft8CloseReason.LEFT_WINDOW, s.lastTxMs, nowMs)
    }

    private fun start(origin: Ft8Origin, nowMs: Long) {
        current = Session(nowMs, origin, nowMs)
        lastClosed = null
    }

    private fun close(s: Session, reason: Ft8CloseReason, endMs: Long, nowMs: Long) {
        s.endMs = maxOf(endMs, s.startMs); s.reason = reason
        current = null
        closed.add(s)
        while (closed.size > MAX_HISTORY) closed.removeAt(0)
        lastClosed = s; lastClosedAt = nowMs
    }

    /** «FT8 Start» a mano: ora e orario di partenza sono quelli di adesso. False se una sessione è già attiva. */
    fun forceStart(nowMs: Long): Boolean {
        if (current != null) return false
        start(Ft8Origin.MANUAL, nowMs)
        return true
    }

    /** «FT8 Stop» a mano: la fine è adesso. False se non c'è nessuna sessione attiva. */
    fun forceStop(nowMs: Long): Boolean {
        val s = current ?: return false
        close(s, Ft8CloseReason.MANUAL, nowMs, nowMs)
        return true
    }

    fun canReopen(nowMs: Long) = lastClosed != null && current == null && nowMs - lastClosedAt <= config.reopenMs

    /** Riprende la sessione appena chiusa (anche se l'ha chiusa il timeout): l'attesa del timeout riparte da adesso. */
    fun reopen(nowMs: Long): Boolean {
        val s = lastClosed
        if (s == null || current != null || nowMs - lastClosedAt > config.reopenMs) return false
        closed.remove(s)
        s.reason = null; s.endMs = 0; s.quietFromMs = nowMs
        current = s; lastClosed = null
        outSince = if (inSince != null) null else nowMs                       // il periodo di tolleranza fuori canale riparte da adesso
        return true
    }

    fun state(nowMs: Long): Ft8State {
        val s = current
        val can = canReopen(nowMs)
        return Ft8State(s != null, s?.startMs ?: 0L, s?.lastTxMs ?: 0L, can, if (can) config.reopenMs - (nowMs - lastClosedAt) else 0L)
    }

    /** Sessioni note (chiuse e quella in corso, con fine = ultimo TX), dalla più vecchia. */
    fun windows(): List<Ft8Window> {
        val out = ArrayList<Ft8Window>()
        for (c in closed) out.add(Ft8Window(c.startMs, c.endMs, false, c.origin, c.reason))
        current?.let { out.add(Ft8Window(it.startMs, it.lastTxMs, true, it.origin, null)) }
        return out.sortedBy { it.startUtcMs }
    }

    /** Ultima sessione (in corso o chiusa), se c'è. */
    fun last(): Ft8Window? = windows().lastOrNull()

    fun clear() {
        current = null; closed.clear(); lastClosed = null; inSince = null; outSince = null; prevTx = false
    }

    companion object {
        const val MAX_HISTORY = 8
    }
}
