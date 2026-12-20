package it.g106.scope

import android.content.SharedPreferences
import g106.core.AutoSpotPlanner
import g106.core.DxCommand
import g106.core.DxTelnet
import g106.core.Logbook
import g106.core.Qso
import g106.core.QsoRole
import g106.core.Spots
import g106.core.TelnetResult
import kotlin.math.abs

/**
 * Auto self-spot sul DX-Cluster Telnet (solo con «Mia attivazione»; gli spot POTA/SOTA restano manuali).
 * Le regole stanno nel core ([AutoSpotPlanner], [DxCommand], [DxTelnet]); qui ci sono le impostazioni (preferenze),
 * il thread di invio e lo stato da mostrare. Il QSO è già salvato quando si arriva qui: l'invio è in un thread a parte
 * e un errore non tocca mai il Logbook, il TX trigger o il salvataggio.
 *
 * Tutto tranne il thread di rete gira sul thread UI ([ui] riporta lì i risultati); [onStatus] avvisa la schermata.
 */
class AutoSpotController(
    private val prefs: SharedPreferences,
    private val log: (String) -> Unit,
    private val ui: (Runnable) -> Unit,
    private val onStatus: () -> Unit,
) {
    private sealed class State {
        object Idle : State()
        object Sending : State()
        class Sent(val atSec: Long) : State()
        class Failed(val textId: Int) : State()
    }

    private val planner = AutoSpotPlanner()
    private var state: State = State.Idle

    init { planner.threshold = threshold }

    // ------------------------------------------------------------------ impostazioni (preferenze, non nel file del Logbook)
    var enabled: Boolean
        get() = prefs.getBoolean(PREF_ON, false)
        set(v) {
            prefs.edit().putBoolean(PREF_ON, v).apply()
            planner.reset()                       // attivando o disattivando si riparte da zero
            state = State.Idle
            onStatus()
        }

    /** Soglia in QSO: 1, 3 (predefinito) o 5. */
    var threshold: Int
        get() = prefs.getInt(PREF_N, 3).takeIf { it in THRESHOLDS } ?: 3
        set(v) {
            prefs.edit().putInt(PREF_N, if (v in THRESHOLDS) v else 3).apply()
            planner.threshold = threshold
            onStatus()
        }

    var host: String
        get() = prefs.getString(PREF_HOST, "") ?: ""
        set(v) { prefs.edit().putString(PREF_HOST, v.trim()).apply() }

    /** Porta come testo (il campo si può svuotare mentre si scrive). */
    var portText: String
        get() = prefs.getString(PREF_PORT, DEFAULT_PORT.toString()) ?: DEFAULT_PORT.toString()
        set(v) { prefs.edit().putString(PREF_PORT, v.filter { it.isDigit() }.take(5)).apply() }

    private val port: Int get() = portText.toIntOrNull() ?: 0

    // ------------------------------------------------------------------ QSO salvato
    /**
     * Da chiamare dopo ogni QSO nuovo salvato dall'utente. Conta solo i QSO di «Mia attivazione» registrati adesso
     * (un QSO inserito a mano con data e ora del passato non conta) e, se serve, invia lo spot in background.
     */
    fun onQsoSaved(q: Qso, myCall: String, nowSec: Long = System.currentTimeMillis() / 1000) {
        if (!enabled || q.role != QsoRole.ACTIVATION) return
        if (abs(q.epochSec - nowSec) > FRESH_SEC) return
        val plan = planner.onQso(nowSec, q.freqHz)
        if (!plan.spot) { onStatus(); return }

        fun fail(textId: Int, why: String) {
            planner.rollback()
            state = State.Failed(textId)
            log("Auto self-spot non inviato: $why")
            onStatus()
        }
        val call = Logbook.cleanCall(myCall)
        val h = host.trim()
        val p = port
        if (!Logbook.isValidCall(call)) return fail(R.string.as_err_nocall, "manca il nominativo")
        if (!DxTelnet.validHost(h) || p !in 1..65535) return fail(R.string.as_err_nohost, "host o porta non validi")
        if (state is State.Sending) { planner.rollback(); return }       // un invio è già in corso
        val cmd = DxCommand.build(plan.freqHz, call, q.myPota, q.mySota, q.mode.label)
            ?: return fail(R.string.as_err_other, "comando non valido")

        state = State.Sending
        onStatus()
        log("Auto self-spot: invio a $h:$p → $cmd")
        val login = Spots.baseCall(call)
        Thread({
            val r = try {
                DxTelnet.send(h, p, login, cmd)
            } catch (e: Throwable) {
                TelnetResult(TelnetResult.Code.CONNECT, e.message ?: e.javaClass.simpleName)
            }
            ui(Runnable { finish(r) })
        }, "auto-spot").apply { isDaemon = true; start() }
    }

    private fun finish(r: TelnetResult) {
        if (!enabled) { state = State.Idle; return }                       // nel frattempo l'utente l'ha spenta
        if (r.ok) {
            state = State.Sent(System.currentTimeMillis() / 1000)
            log("Auto self-spot: inviato")
        } else {
            planner.rollback()                                             // al prossimo QSO si riprova
            state = State.Failed(errorText(r.code))
            log("Auto self-spot: errore ${r.code} ${r.detail}".trim())
        }
        onStatus()
    }

    private fun errorText(c: TelnetResult.Code) = when (c) {
        TelnetResult.Code.BAD_TARGET -> R.string.as_err_nohost
        TelnetResult.Code.CONNECT -> R.string.as_err_conn
        TelnetResult.Code.TIMEOUT -> R.string.as_err_timeout
        TelnetResult.Code.LOGIN -> R.string.as_err_login
        TelnetResult.Code.NODE -> R.string.as_err_node
        TelnetResult.Code.OK -> R.string.as_err_other
    }

    // ------------------------------------------------------------------ micro-stato
    /** Riga di stato discreta (vuota se la funzione è spenta). */
    fun statusText(lang: Lang, nowSec: Long = System.currentTimeMillis() / 1000): String {
        if (!enabled) return ""
        val left = planner.cooldownLeft(nowSec)
        return when (val st = state) {
            is State.Sending -> lang.s(R.string.as_st_sending)
            is State.Failed -> lang.s(st.textId)
            is State.Sent ->
                if (left > 0) lang.s(R.string.as_st_cool, Logbook.timeText(st.atSec), (left + 59) / 60)
                else lang.s(R.string.as_st_sent, Logbook.timeText(st.atSec), planner.countNow, threshold)
            is State.Idle -> lang.s(R.string.as_st_idle, planner.countNow, threshold)
        }
    }

    companion object {
        const val PREF_ON = "as_on"
        const val PREF_N = "as_n"
        const val PREF_HOST = "as_host"
        const val PREF_PORT = "as_port"
        const val DEFAULT_PORT = 7300
        val THRESHOLDS = listOf(1, 3, 5)
        /** Un QSO conta solo se registrato negli ultimi 10 minuti (non per i QSO inseriti a mano col passato). */
        private const val FRESH_SEC = 600L
    }
}
