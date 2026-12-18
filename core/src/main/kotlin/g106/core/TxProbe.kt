package g106.core

import java.util.Locale

/**
 * Sonda per la trasmissione: misura che cosa invia DAVVERO la radio quando è in TX (quadri di spettro, quanti bin
 * cambiano da un quadro al successivo, picco, campo "meter") e ne ricava se lo scope può mostrare dati vivi.
 * Non genera né simula alcun dato: se la radio in TX non manda spettro, o manda sempre lo stesso quadro, lo stato è
 * [State.FROZEN] e la UI lo dice chiaramente invece di far finta di niente.
 */
class TxProbe {
    enum class State { RX, UNKNOWN, LIVE, FROZEN }

    var state = State.RX; private set
    private var inTx = false
    private var txStart = 0.0
    private var frames = 0
    private var lastFrameAt = 0.0
    private var prev: ByteArray? = null
    private var changeEma = 0.0
    private var changeSum = 0.0
    private var changeN = 0
    private var meterMin = Double.MAX_VALUE; private var meterMax = -Double.MAX_VALUE
    private var peakMin = Double.MAX_VALUE; private var peakMax = -Double.MAX_VALUE
    private var reported = false

    /** Da chiamare spesso con lo stato di TX del modello. Restituisce le righe di diagnostica da scrivere nel log (di solito nessuna). */
    fun update(transmitting: Boolean, now: Double): List<String> {
        val out = ArrayList<String>()
        if (transmitting && !inTx) {
            inTx = true; txStart = now; reset(); state = State.UNKNOWN
            out.add("TX iniziata: misuro i dati di spettro che la radio invia in trasmissione")
        } else if (!transmitting && inTx) {
            out.add("TX terminata dopo %.1f s: %s".format(Locale.US, now - txStart, summary()))
            inTx = false; state = State.RX
        }
        if (inTx) {
            val age = now - txStart
            val recent = frames > 0 && now - lastFrameAt < RECENT
            val moving = recent && frames >= MIN_FRAMES && changeEma >= LIVE_CHANGE
            state = when {
                moving -> State.LIVE
                age < DECIDE_AFTER -> State.UNKNOWN
                else -> State.FROZEN
            }
            if (!reported && age >= REPORT_AFTER) { reported = true; out.add("TX, primi %.0f s: %s".format(Locale.US, age, summary())) }
        }
        return out
    }

    fun onFrame(f: SpectrumFrame, now: Double) {
        if (!inTx) return
        frames++; lastFrameAt = now
        val p = prev
        if (p != null && p.size == f.levels.size) {
            var diff = 0
            for (i in p.indices) if (p[i] != f.levels[i]) diff++
            val c = diff.toDouble() / p.size
            changeEma = if (changeN == 0) c else changeEma * 0.7 + c * 0.3
            changeSum += c; changeN++
        }
        prev = f.levels.copyOf()
        var peak = 0
        for (b in f.levels) peak = maxOf(peak, b.toInt() and 0xFF)
        val peakDb = -128.0 + 0.5 * peak
        peakMin = minOf(peakMin, peakDb); peakMax = maxOf(peakMax, peakDb)
        meterMin = minOf(meterMin, f.meter); meterMax = maxOf(meterMax, f.meter)
    }

    /** Riassunto leggibile di quanto misurato dall'inizio della TX. */
    fun summary(): String {
        if (frames == 0) return "la radio NON ha inviato quadri di spettro in trasmissione (scope e waterfall non hanno dati)"
        val change = if (changeN > 0) changeSum / changeN * 100 else 0.0
        val verdict = when {
            changeN == 0 -> "troppo pochi quadri per giudicare"
            change < LIVE_CHANGE * 100 -> "spettro FISSO: i quadri arrivano uguali tra loro, nessuna modulazione visibile"
            else -> "lo spettro cambia: lo scope lo mostra così com'è"
        }
        return "%d quadri visti dalla UI, bin cambiati tra quadri %.0f%%, picco %.1f…%.1f dBFS, meter %.1f…%.1f → %s".format(
            Locale.US, frames, change, peakMin, peakMax, meterMin, meterMax, verdict)
    }

    private fun reset() {
        frames = 0; prev = null; changeEma = 0.0; changeSum = 0.0; changeN = 0; reported = false
        meterMin = Double.MAX_VALUE; meterMax = -Double.MAX_VALUE; peakMin = Double.MAX_VALUE; peakMax = -Double.MAX_VALUE
    }

    companion object {
        const val RECENT = 0.6
        const val MIN_FRAMES = 3
        const val LIVE_CHANGE = 0.15
        const val DECIDE_AFTER = 1.0
        const val REPORT_AFTER = 3.0
    }
}
