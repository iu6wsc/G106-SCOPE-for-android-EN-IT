package g106.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import kotlin.math.abs

/**
 * Auto self-spot sul DX-Cluster Telnet: regole (quando spottare), comando (cosa inviare) e client Telnet (come).
 * Nessuna dipendenza da Android: tutto è provato dai test del core, anche il dialogo Telnet con un finto nodo.
 */

/** Costruisce il comando DX standard: «DX <kHz> <nominativo> <commento>». Tutto ciò che entra nel comando è ripulito. */
object DxCommand {
    /** Lunghezza massima del commento: i nodi lo tagliano o lo rifiutano oltre ~30 caratteri. */
    const val MAX_COMMENT = 30

    /** Solo ASCII stampabile, niente a-capo né caratteri di controllo (un testo non può mai diventare un secondo comando). */
    fun clean(s: String): String =
        s.filter { it.code in 0x20..0x7E }.trim().replace(Regex("\\s+"), " ")

    /**
     * Commento: referenza POTA e/o SOTA (se presenti), poi il modo se c'è ancora posto. Taglia sempre tra una parola e l'altra.
     * Esempio: «POTA IT-0123 SOTA I/PI-001 SSB».
     */
    fun comment(pota: String, sota: String, mode: String): String {
        val tokens = ArrayList<String>()
        val potaRefs = pota.split(',', ';', ' ').map { clean(it).uppercase() }.filter { it.isNotEmpty() }
        val sotaRefs = sota.split(',', ';', ' ').map { clean(it).uppercase() }.filter { it.isNotEmpty() }
        if (potaRefs.isNotEmpty()) { tokens.add("POTA"); tokens.addAll(potaRefs) }
        if (sotaRefs.isNotEmpty()) { tokens.add("SOTA"); tokens.addAll(sotaRefs) }
        val m = clean(mode).uppercase()
        if (m.isNotEmpty()) tokens.add(m)
        val sb = StringBuilder()
        for (t in tokens) {
            val add = if (sb.isEmpty()) t.length else t.length + 1
            if (sb.length + add > MAX_COMMENT) break
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(t)
        }
        return sb.toString()
    }

    /** Il comando, oppure null se frequenza o nominativo non sono validi. */
    fun build(freqHz: Int, call: String, pota: String, sota: String, mode: String): String? {
        val c = Logbook.cleanCall(call)
        if (freqHz < 100_000 || !Logbook.isValidCall(c)) return null
        val khz = String.format(Locale.US, "%.1f", freqHz / 1000.0)
        val cm = comment(pota, sota, mode)
        return if (cm.isEmpty()) "DX $khz $c" else "DX $khz $c $cm"
    }
}

/**
 * Quando inviare lo spot. Conta i QSO nella zona di frequenza (±[windowHz] dal primo QSO della zona, stessa banda).
 *  - Raggiunta la soglia ([threshold] QSO) parte lo spot, con la frequenza dell'ULTIMO QSO.
 *  - Dopo uno spot il conteggio riparte da zero e un nuovo spot è possibile al massimo ogni [cooldownSec] s, restando nella zona.
 *  - Cambio banda o spostamento oltre [windowHz]: conteggio E timer si azzerano subito, quindi dopo altri [threshold] QSO
 *    sulla nuova frequenza lo spot parte senza aspettare.
 * Si decide solo quando viene registrato un QSO (nessun timer in sottofondo). Non è thread-safe: va usato dal thread UI.
 */
class AutoSpotPlanner(val windowHz: Int = 3000, val cooldownSec: Long = 1800L) {
    /** Soglia in QSO (1, 3 o 5 dall'interfaccia). */
    var threshold = 3
        set(v) { field = v.coerceIn(1, 99) }

    /** Esito di [onQso]: [spot] = inviare adesso a [freqHz]; altrimenti [count] QSO contati e [cooldownLeft] s di attesa. */
    data class Plan(val spot: Boolean, val freqHz: Int, val count: Int, val cooldownLeft: Long)

    private class State(val zoneHz: Int, val band: String, val count: Int, val lastSpotAt: Long)

    private var zoneHz = 0
    private var band = ""
    private var count = 0
    private var lastSpotAt = NEVER
    private var saved: State? = null

    val countNow get() = count

    fun reset() { zoneHz = 0; band = ""; count = 0; lastSpotAt = NEVER; saved = null }

    /** Secondi che mancano al prossimo spot consentito (0 = subito). */
    fun cooldownLeft(nowSec: Long): Long {
        if (lastSpotAt == NEVER) return 0L
        val elapsed = nowSec - lastSpotAt
        if (elapsed < 0) return cooldownSec   // orologio tornato indietro: si resta prudenti
        return maxOf(0L, cooldownSec - elapsed)
    }

    fun onQso(nowSec: Long, freqHz: Int): Plan {
        saved = null
        if (freqHz <= 0) return Plan(false, 0, count, cooldownLeft(nowSec))   // frequenza ignota: il QSO non conta
        val b = Bands.of(freqHz)
        if (zoneHz == 0 || b != band || abs(freqHz - zoneHz) > windowHz) {
            zoneHz = freqHz; band = b; count = 0; lastSpotAt = NEVER             // nuova zona: tutto da capo
        }
        count++
        if (count >= threshold && cooldownLeft(nowSec) == 0L) {
            saved = State(zoneHz, band, count, lastSpotAt)
            lastSpotAt = nowSec; count = 0
            return Plan(true, freqHz, 0, cooldownSec)
        }
        return Plan(false, freqHz, count, cooldownLeft(nowSec))
    }

    /** Lo spot appena deciso non è partito (errore): si torna allo stato di prima, così il prossimo QSO riprova. */
    fun rollback() {
        val s = saved ?: return          // nel frattempo è arrivato un altro QSO: non si tocca nulla
        zoneHz = s.zoneHz; band = s.band; count = s.count; lastSpotAt = s.lastSpotAt
        saved = null
    }

    private companion object { const val NEVER = Long.MIN_VALUE }
}

/** Esito di un invio Telnet. [detail] è solo per il log (mai mostrato come testo tradotto). */
data class TelnetResult(val code: Code, val detail: String = "") {
    enum class Code { OK, BAD_TARGET, CONNECT, TIMEOUT, LOGIN, NODE }
    val ok get() = code == Code.OK
}

/** Tempi del dialogo Telnet in millisecondi. */
data class TelnetTiming(
    val connectMs: Int = 6000,   // apertura del socket
    val promptMs: Int = 8000,    // attesa del «login:»
    val loginMs: Int = 6000,     // attesa della risposta al login
    val replyMs: Int = 4000,     // attesa della risposta al comando DX
    val quietMs: Int = 1200,     // silenzio che vale come «il nodo ha finito di rispondere»
    val totalMs: Int = 25000,    // limite assoluto di tutta la sessione
)

/**
 * Client Telnet minimale per i nodi DX-Cluster: si collega, fa il login con il solo nominativo (mai password), invia UN comando,
 * saluta e chiude il socket. Va chiamato da un thread di lavoro (blocca fino a ~25 s nel caso peggiore, mai di più).
 */
object DxTelnet {
    fun validHost(h: String) = h.length in 1..253 && h.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' } &&
        !h.startsWith(".") && !h.endsWith(".")

    fun send(host: String, port: Int, loginCall: String, command: String, timing: TelnetTiming = TelnetTiming()): TelnetResult {
        val h = host.trim()
        val login = Logbook.cleanCall(loginCall)
        if (!validHost(h) || port !in 1..65535 || !Logbook.isValidCall(login)) return TelnetResult(TelnetResult.Code.BAD_TARGET)
        // il comando è una sola riga di ASCII stampabile: niente a-capo che apra comandi in più
        if (command != DxCommand.clean(command) || !command.startsWith("DX ")) return TelnetResult(TelnetResult.Code.BAD_TARGET, "comando non valido")
        val sock = Socket()
        try {
            try {
                sock.connect(InetSocketAddress(h, port), timing.connectMs)
            } catch (e: SocketTimeoutException) {
                return TelnetResult(TelnetResult.Code.TIMEOUT, "connessione a $h:$port")
            } catch (e: IOException) {
                return TelnetResult(TelnetResult.Code.CONNECT, e.message ?: e.javaClass.simpleName)
            }
            sock.soTimeout = POLL_MS
            sock.tcpNoDelay = true
            return Session(sock.getInputStream(), sock.getOutputStream(), timing).run(login, command)
        } catch (e: IOException) {
            return TelnetResult(TelnetResult.Code.CONNECT, e.message ?: e.javaClass.simpleName)
        } finally {
            try { sock.close() } catch (_: IOException) {}
        }
    }

    private const val POLL_MS = 200

    private val LOGIN_PROMPT = Regex("(?is).*(login|call\\s?sign|callsign|enter your call|your call|please enter)[^\\n]*[:>?]\\s*$")
    private val PASSWORD_PROMPT = Regex("(?is).*pass(word|wd)?\\s*:\\s*$")
    private val LOGIN_REFUSED = Regex("(?i)(invalid call|not a valid call|illegal call|unknown call|not allowed|barred|banned|denied|refused|not authori[sz]ed)")
    private val NODE_ERROR = Regex("(?i)\\b(error|invalid|unknown|not allowed|sorry|cannot|can't|illegal|denied|unauthori[sz]ed|too (frequent|many|soon)|duplicate|dupe|no such|not valid)\\b")

    private class Closed : IOException("connessione chiusa dal nodo")

    private class Session(val ins: InputStream, val out: OutputStream, val t: TelnetTiming) {
        val started = System.currentTimeMillis()
        val buf = StringBuilder()

        fun left() = t.totalMs - (System.currentTimeMillis() - started)

        /** Legge quello che arriva (togliendo le negoziazioni Telnet) per al massimo [maxMs]; si ferma prima se [stop] è vero o c'è silenzio per [quietMs]. */
        fun read(maxMs: Int, quietMs: Int, quietIfEmpty: Boolean = false, stop: (String) -> Boolean): Boolean {
            val end = System.currentTimeMillis() + minOf(maxMs.toLong(), left().coerceAtLeast(0L))
            var lastData = System.currentTimeMillis()
            while (System.currentTimeMillis() < end) {
                val n = readOne()
                if (n == CLOSED) throw Closed()
                if (n == GOT) { lastData = System.currentTimeMillis(); if (stop(buf.toString())) return true }
                else if (quietMs > 0 && (quietIfEmpty || buf.isNotEmpty()) && System.currentTimeMillis() - lastData >= quietMs) return true
            }
            return false
        }

        private fun readOne(): Int {
            val b = try { ins.read() } catch (e: SocketTimeoutException) { return NONE }
            if (b < 0) return CLOSED
            if (b == IAC) { handleIac(); return NONE }
            if (b == 0) return NONE
            buf.append(b.toChar())
            if (buf.length > MAX_BUF) buf.delete(0, buf.length - MAX_BUF / 2)
            return GOT
        }

        /** Negoziazione Telnet: si rifiuta tutto (WONT/DONT), nessuna opzione serve a un nodo DX. */
        private fun handleIac() {
            val cmd = readRaw()
            when (cmd) {
                IAC -> { buf.append(255.toChar()) }
                WILL, WONT -> { val o = readRaw(); if (cmd == WILL) write(byteArrayOf(IAC.toByte(), DONT.toByte(), o.toByte())) }
                DO, DONT -> { val o = readRaw(); if (cmd == DO) write(byteArrayOf(IAC.toByte(), WONT.toByte(), o.toByte())) }
                SB -> { // sottonegoziazione: si salta fino a IAC SE
                    var prev = 0
                    while (true) { val x = readRaw(); if (prev == IAC && x == SE) break; prev = x }
                }
                else -> {}
            }
        }

        /** Un byte "grezzo" durante una sequenza IAC (aspetta un po': i byte successivi sono già in arrivo). */
        private fun readRaw(): Int {
            val until = System.currentTimeMillis() + 2000
            while (System.currentTimeMillis() < until) {
                try { val b = ins.read(); if (b < 0) throw Closed(); return b } catch (_: SocketTimeoutException) {}
            }
            throw SocketTimeoutException("sequenza Telnet incompleta")
        }

        private fun write(b: ByteArray) { out.write(b); out.flush() }
        fun line(s: String) = write((s + "\r\n").toByteArray(Charsets.ISO_8859_1))

        fun lastLine(): String = buf.toString().trimEnd('\r', '\n').substringAfterLast('\n').trim()

        fun run(login: String, command: String): TelnetResult {
            try {
                // 1) attesa del «login:» (se il nodo non ne scrive uno riconoscibile ma ha parlato, si prova comunque)
                val gotPrompt = read(t.promptMs, 0) { LOGIN_PROMPT.matches(it) }
                if (!gotPrompt && buf.isEmpty()) return TelnetResult(TelnetResult.Code.TIMEOUT, "nessun benvenuto dal nodo")
                buf.setLength(0)
                // 2) login: solo il nominativo
                line(login)
                read(t.loginMs, t.quietMs) { s ->
                    val l = lastLine()
                    PASSWORD_PROMPT.matches(s) || l.endsWith(">") || LOGIN_REFUSED.containsMatchIn(s)
                }
                val after = buf.toString()
                if (PASSWORD_PROMPT.matches(after)) return TelnetResult(TelnetResult.Code.LOGIN, "il nodo chiede una password")
                if (LOGIN_REFUSED.containsMatchIn(after)) return TelnetResult(TelnetResult.Code.LOGIN, shortLine(after, LOGIN_REFUSED))
                val l = lastLine()
                if (!l.endsWith(">") && (l.endsWith(":") || l.endsWith("?"))) return TelnetResult(TelnetResult.Code.LOGIN, "il nodo chiede altri dati: $l".take(100))
                // 3) comando DX e lettura della risposta
                buf.setLength(0)
                line(command)
                cmdSent = true
                read(t.replyMs, t.quietMs, quietIfEmpty = true) { false }
                val reply = buf.toString()
                for (ln in reply.split('\n')) {
                    val x = ln.trim()
                    if (x.isEmpty() || x.startsWith("DX de", ignoreCase = true) || x.equals(command, ignoreCase = true)) continue
                    if (NODE_ERROR.containsMatchIn(x)) return TelnetResult(TelnetResult.Code.NODE, DxCommand.clean(x).take(100))
                }
                try { line("bye") } catch (_: IOException) {}
                return TelnetResult(TelnetResult.Code.OK)
            } catch (e: Closed) {
                // il nodo chiude dopo l'invio: se il comando era già partito non è un errore
                return if (cmdSent) TelnetResult(TelnetResult.Code.OK) else TelnetResult(TelnetResult.Code.LOGIN, e.message ?: "")
            } catch (e: SocketTimeoutException) {
                return TelnetResult(TelnetResult.Code.TIMEOUT, e.message ?: "")
            }
        }

        private var cmdSent = false

        private fun shortLine(text: String, re: Regex): String =
            DxCommand.clean(text.split('\n').firstOrNull { re.containsMatchIn(it) } ?: text.trim()).take(100)

        private companion object {
            const val IAC = 255; const val DONT = 254; const val DO = 253; const val WONT = 252; const val WILL = 251
            const val SB = 250; const val SE = 240
            const val NONE = 0; const val GOT = 1; const val CLOSED = -1
            const val MAX_BUF = 20_000
        }
    }
}
