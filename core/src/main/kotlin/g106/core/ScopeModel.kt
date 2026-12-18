package g106.core

/**
 * Macchina a stati della scope (in G106.exe viveva dentro ScopeApp/Tk).
 * Nessun widget né timer UI: la UI chiama onFrame/onRadio/tick e legge i campi.
 * I tempi sono secondi monotoni passati dal chiamante (testabile).
 */
class ScopeModel {
    var frequency = 14_074_000; private set
    var flags = 0; private set
    var mode = 2; private set
    var connected = false
    var remoteReady = false
    var journalBusy = false
    var lastFrame: SpectrumFrame? = null; private set
    var lastFrameAt = 0.0; private set
    val history = History()
    var smoothLevels: DoubleArray? = null; private set
    var pendingTune: Int? = null; private set
    private var tuneSendAt: Double? = null
    private var tuneDeadline = 0.0
    private var historyTick = 0.0
    private var renderAt = 0.0
    var values: List<Int>? = null; private set
    /** ident -> istante fino al quale non sovrascrivere il widget con il valore della radio. */
    val settingPending = HashMap<Int, Double>()

    val transmitting get() = flags and Controls.FLAG_TX != 0
    val canTune get() = connected && flags and Controls.FLAG_TUNE_OK != 0 && !journalBusy
    val shownFrequency get() = pendingTune ?: frequency

    fun onConnected(now: Double) { connected = true; historyTick = now }

    fun onClosed() {
        connected = false; remoteReady = false; pendingTune = null; tuneSendAt = null; journalBusy = false
    }

    fun onFrame(f: SpectrumFrame, now: Double) {
        val last = lastFrame
        if (last == null || f.center != last.center || f.mode != last.mode) smoothLevels = f.dbfs()
        lastFrame = f; lastFrameAt = now
        onRadio(f.dial, f.mode, f.flags, now)
    }

    fun onRadio(frequency: Int, mode: Int, flags: Int, now: Double) {
        this.frequency = frequency; this.mode = mode; this.flags = flags
        val p = pendingTune
        if (p != null && tuneSendAt == null) {
            if (frequency == p || now >= tuneDeadline || flags and Controls.FLAG_TUNE_OK == 0) pendingTune = null
        }
    }

    fun onSettings(v: List<Int>) { values = v; remoteReady = true }

    /** Da chiamare a ~60 Hz: aggiunge righe al waterfall e aggiorna lo smoothing. */
    fun tick(now: Double) {
        if (journalBusy) historyTick = now
        else if (now - historyTick > MAX_CATCHUP) historyTick = now - Spectrum.ROW_INTERVAL
        while (now - historyTick >= Spectrum.ROW_INTERVAL) {
            val f = lastFrame
            if (connected && f != null && now - lastFrameAt < STALE_FRAME && flags and Controls.FLAG_TX == 0) history.append(f)
            else if (connected && f != null) history.blank(f, flags and Controls.FLAG_TX != 0)
            historyTick += Spectrum.ROW_INTERVAL
        }
        val dt = minOf(0.1, maxOf(0.001, now - renderAt))
        renderAt = now
        val f = lastFrame
        if (f != null) {
            val target = f.dbfs()
            val cur = smoothLevels ?: target.copyOf()
            smoothLevels = Spectrum.smooth(cur, target, dt)
        }
    }

    fun waterfallPhase(now: Double): Double =
        if (!connected || journalBusy) 1.0 else minOf(1.0, maxOf(0.0, (now - historyTick) / Spectrum.ROW_INTERVAL))

    /** false se la sintonia non è consentita (non in RX su HF / giornale / offline). */
    fun requestTune(freq: Int, now: Double): Boolean {
        if (!canTune) return false
        pendingTune = maxOf(Protocol.DIAL_MIN, minOf(Protocol.DIAL_MAX, freq))
        tuneSendAt = now + TUNE_DEBOUNCE
        return true
    }

    fun nudge(direction: Int, step: Int, now: Double) = requestTune(shownFrequency + direction * step, now)

    /** Frequenza da inviare (ZF) se il debounce è scaduto, altrimenti null. */
    fun dueTune(now: Double): Int? {
        val at = tuneSendAt ?: return null
        if (now < at) return null
        tuneSendAt = null
        if (canTune) { tuneDeadline = now + TUNE_CONFIRM_WINDOW; return pendingTune }
        pendingTune = null
        return null
    }

    companion object {
        const val TUNE_DEBOUNCE = 0.045
        const val TUNE_CONFIRM_WINDOW = 1.0
        const val STALE_FRAME = 1.0
        const val MAX_CATCHUP = 0.25
    }
}
