package it.g106.scope

import android.app.Activity
import android.content.SharedPreferences
import android.view.View
import android.widget.Button
import g106.core.Ft8CloseReason
import g106.core.Ft8Config
import g106.core.Ft8SessionTracker
import g106.core.Ft8Window
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** La sessione FT8 sta solo in memoria e sopravvive finché vive il processo (anche se la schermata viene ricreata). */
object Ft8SessionHolder {
    val tracker = Ft8SessionTracker()
}

/**
 * Tracciamento della sessione FT8 (solo in memoria) e piccolo tasto contestuale «FT8 Start / Stop / Riprendi».
 * Non manda nessun comando alla radio e non tocca Logbook né CAT: legge soltanto frequenza e stato TX già noti all'app.
 *  - Aggancio automatico: sul canale FT8, dopo una breve permanenza, il primo TX fa partire la sessione da solo.
 *  - Il tasto compare SOLO su un canale FT8 e permette di forzare Start o Stop (poi «Riprendi» per qualche secondo).
 *  - Tocco lungo sul tasto: scheda con lo stato e le due impostazioni (permanenza 1–5 s, timeout senza TX).
 * Tutto gira sul thread UI; [tick] costa pochissimo.
 */
class Ft8SessionUi(
    private val a: Activity, private val kit: UiKit, private val lang: Lang, private val prefs: SharedPreferences,
    private val log: (String) -> Unit, private val toast: (String) -> Unit,
) {
    private val tracker = Ft8SessionHolder.tracker
    private var lastHz = 0
    private var shownMode = 0
    private var shownLang = ""

    init {
        tracker.config = Ft8Config(
            dwellMs = prefs.getInt(PREF_DWELL, DEFAULT_DWELL_S) * 1000L,
            timeoutMs = prefs.getInt(PREF_TIMEOUT, DEFAULT_TIMEOUT_MIN) * 60_000L,
        )
    }

    private fun s(id: Int): String = lang.s(id)
    private fun s(id: Int, vararg args: Any): String = lang.s(id, *args)

    /** Il tasto: nascosto finché la radio non è su un canale FT8. Va messo nella riga sotto lo scope, a destra. */
    val chip: Button = kit.pill("", kit.panel, kit.cyan, 12f).apply {
        visibility = View.GONE
        setOnClickListener { onTap() }
        setOnLongClickListener { showSettings(); true }
    }

    private val utc = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private fun hms(ms: Long) = utc.format(Date(ms))

    /** Da chiamare a ogni aggiornamento della schermata: [hz] = frequenza della radio (0 se non collegata), [tx] = in trasmissione. */
    fun tick(hz: Int, tx: Boolean) {
        try { tickInner(hz, tx) } catch (e: Exception) { log("FT8: tracciamento sessione, errore ignorato: ${e.message}") }   // mai un problema per la schermata principale
    }

    private fun tickInner(hz: Int, tx: Boolean) {
        lastHz = hz
        val now = System.currentTimeMillis()
        val wasActive = tracker.active
        tracker.update(now, hz, tx)
        if (tracker.active != wasActive) {
            if (tracker.active) log("FT8: sessione avviata (auto) ${hms(now)} UTC")
            else tracker.last()?.let { log("FT8: sessione chiusa ${hms(it.startUtcMs)}–${hms(it.endUtcMs)} UTC (${reasonLog(it)})") }
        }
        refresh(now)
    }

    private fun refresh(now: Long) {
        val on = tracker.onChannel(lastHz)
        val vis = if (on) View.VISIBLE else View.GONE
        if (chip.visibility != vis) chip.visibility = vis
        if (!on) return
        val st = tracker.state(now)
        val mode = if (st.active) 2 else if (st.canReopen) 3 else 1
        if (mode == shownMode && lang.code == shownLang) return
        shownMode = mode; shownLang = lang.code
        when (mode) {
            2 -> { chip.text = s(R.string.ft8s_stop); chip.background = kit.shape(kit.amber, 12); chip.setTextColor(kit.dark) }
            3 -> { chip.text = s(R.string.ft8s_resume); chip.background = kit.shape(kit.panel, 12); chip.setTextColor(kit.amber) }
            else -> { chip.text = s(R.string.ft8s_start); chip.background = kit.shape(kit.panel, 12); chip.setTextColor(kit.cyan) }
        }
    }

    private fun onTap() {
        val now = System.currentTimeMillis()
        val st = tracker.state(now)
        when {
            st.active -> {
                tracker.forceStop(now)
                toast(s(R.string.ft8s_toast_stop, (tracker.config.reopenMs / 1000).toInt()))
                log("FT8: Stop manuale ${hms(now)} UTC")
            }
            st.canReopen -> {
                tracker.reopen(now)
                toast(s(R.string.ft8s_toast_resumed))
                log("FT8: sessione ripresa ${hms(now)} UTC")
            }
            else -> {
                tracker.forceStart(now)
                toast(s(R.string.ft8s_toast_start))
                log("FT8: Start manuale ${hms(now)} UTC")
            }
        }
        refresh(now)
    }

    private fun reasonLog(w: Ft8Window) = when (w.reason) {
        Ft8CloseReason.TIMEOUT -> "nessun TX"
        Ft8CloseReason.TX_OUT_OF_WINDOW -> "TX fuori da FT8"
        Ft8CloseReason.LEFT_WINDOW -> "uscito da FT8"
        Ft8CloseReason.MANUAL -> "Stop manuale"
        null -> "in corso"
    }

    private fun reasonText(w: Ft8Window) = when (w.reason) {
        Ft8CloseReason.TIMEOUT -> s(R.string.ft8s_r_timeout)
        Ft8CloseReason.TX_OUT_OF_WINDOW -> s(R.string.ft8s_r_txout)
        Ft8CloseReason.LEFT_WINDOW -> s(R.string.ft8s_r_left)
        Ft8CloseReason.MANUAL -> s(R.string.ft8s_r_manual)
        null -> ""
    }

    private fun stateText(): String {
        val w = tracker.last() ?: return s(R.string.ft8s_state_none)
        return if (w.open) s(R.string.ft8s_state_open, hms(w.startUtcMs), hms(w.endUtcMs))
        else s(R.string.ft8s_state_closed, hms(w.startUtcMs), hms(w.endUtcMs), reasonText(w))
    }

    private fun showSettings() {
        val card = kit.Card(s(R.string.ft8s_set_t), s(R.string.ft8s_set_sub))
        card.add(kit.label(stateText(), 13f, kit.cyan), kit.lp(kit.MATCH, kit.WRAP, b = kit.px(6)))

        card.add(kit.label(s(R.string.ft8s_dwell_t), 13f, kit.text), kit.lp(kit.MATCH, kit.WRAP, t = kit.px(8)))
        val (dseg, dsel) = kit.segmented(DWELLS.map { s(R.string.ft8s_sec, it) }) { i ->
            prefs.edit().putInt(PREF_DWELL, DWELLS[i]).apply()
            tracker.config = tracker.config.copy(dwellMs = DWELLS[i] * 1000L)
        }
        card.add(dseg, kit.lp(kit.MATCH, kit.WRAP, t = kit.px(4)))
        dsel(DWELLS.indexOf(tracker.config.dwellMs.toInt() / 1000).coerceAtLeast(0))

        card.add(kit.label(s(R.string.ft8s_timeout_t), 13f, kit.text), kit.lp(kit.MATCH, kit.WRAP, t = kit.px(10)))
        val (tseg, tsel) = kit.segmented(TIMEOUTS.map { s(R.string.ft8s_min, it) }) { i ->
            prefs.edit().putInt(PREF_TIMEOUT, TIMEOUTS[i]).apply()
            tracker.config = tracker.config.copy(timeoutMs = TIMEOUTS[i] * 60_000L)
        }
        card.add(tseg, kit.lp(kit.MATCH, kit.WRAP, t = kit.px(4)))
        tsel(TIMEOUTS.indexOf((tracker.config.timeoutMs / 60_000).toInt()).coerceAtLeast(0))

        card.add(kit.label(s(R.string.ft8s_note), 11f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = kit.px(10)))
        card.button(s(R.string.btn_close), kit.amber, kit.dark).show()
    }

    companion object {
        const val PREF_DWELL = "ft8s_dwell"          // secondi
        const val PREF_TIMEOUT = "ft8s_timeout"      // minuti
        const val DEFAULT_DWELL_S = 2
        const val DEFAULT_TIMEOUT_MIN = 10
        val DWELLS = listOf(1, 2, 3, 4, 5)
        val TIMEOUTS = listOf(5, 10, 15, 30)
    }
}
