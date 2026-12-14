package g106.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Eventi emessi dal thread del collegamento (callback sul thread worker). */
sealed interface RadioEvent {
    data class Status(val text: String) : RadioEvent
    data class Warning(val text: String) : RadioEvent
    data class Error(val text: String) : RadioEvent
    data class Baud(val baud: Int) : RadioEvent
    data class Connected(val maxFps: Int) : RadioEvent
    data class Radio(val frequency: Int, val mode: Int, val flags: Int) : RadioEvent
    data class Settings(val values: List<Int>) : RadioEvent
    data class Text(val ident: Int, val text: String) : RadioEvent
    data class Ack(val command: String, val ident: Int) : RadioEvent
    data class JournalDone(val message: String) : RadioEvent
    data class JournalError(val message: String) : RadioEvent
    object Closed : RadioEvent
}

enum class JournalAction { SYNC, DOWNLOAD, CLEAR }

/**
 * Operazione sul giornale. Per DOWNLOAD [onJournal] riceve il giornale scaricato e valido e
 * ritorna il messaggio da mostrare (salvataggio su file, ecc.); se solleva, il giornale NON va
 * considerato salvato.
 */
class JournalJob(val action: JournalAction, val onJournal: ((Ft8Journal) -> String)? = null)

/**
 * Thread proprietario della UART (porting di RadioWorker, core-py/g106core/radio.py).
 * La UI usa tune/setting/action/text/requestJournal e frame(); gli eventi arrivano su [listener].
 */
class RadioLink(
    private val baud: Int,
    private val opener: () -> SerialLink,
    private val listener: (RadioEvent) -> Unit,
) : Thread("G106 UART") {
    private val stopFlag = AtomicBoolean(false)
    private val lock = Any()
    private val pending = LinkedHashMap<Int, Int>()          // FREQ_KEY | id -> valore (l'ultimo vince)
    private val actions = ArrayBlockingQueue<String>(16)
    private val journalJobs = ArrayBlockingQueue<JournalJob>(1)
    private var latestFrame: SpectrumFrame? = null
    private var linkBaud = baud
    private var fastRequested = false

    init { isDaemon = true }

    // ------------------------------------------------ API thread-safe per la UI
    fun tune(frequency: Int) = synchronized(lock) { pending[FREQ_KEY] = frequency }
    fun setting(ident: Int, value: Int) = synchronized(lock) { pending[ident] = value }
    fun action(ident: Int) = request("ZA$ident;")
    fun text(ident: Int, value: String) {
        request("ZT$ident,${value.toByteArray(Charsets.US_ASCII).joinToString("") { "%02X".format(it) }};")
    }
    fun request(command: String) {
        if (!actions.offer(command)) listener(RadioEvent.Warning("Coda comandi piena. Ripetere il comando."))
    }
    fun requestJournal(job: JournalJob): Boolean = journalJobs.offer(job)
    fun frame(): SpectrumFrame? = synchronized(lock) { latestFrame.also { latestFrame = null } }
    fun stopLink() = stopFlag.set(true)
    val stopping get() = stopFlag.get()

    // ------------------------------------------------ interno
    private fun emit(e: RadioEvent) = listener(e)

    private fun exchange(c: SerialLink, command: ByteArray, replies: Set<String>, timeout: Double,
                         retry: Double? = null, parser: Parser = Parser()): String? {
        var nextWrite = 0.0
        val deadline = monotonic() + timeout
        while (!stopFlag.get() && monotonic() < deadline) {
            val now = monotonic()
            if (now >= nextWrite) { c.write(command); nextWrite = if (retry != null) now + retry else deadline + 1 }
            val data = c.read(4096)
            if (data.isEmpty()) continue
            for (e in parser.feed(data)) if (e is TextEvent && e.text in replies) return e.text
        }
        return null
    }

    private fun negotiateSpeed(c: SerialLink) {
        if (baud != BASE_BAUD) { emit(RadioEvent.Baud(baud)); return }
        emit(RadioEvent.Status("Negoziazione velocita' G106…"))
        var reply = exchange(c, ";ZX;".toByteArray(), setOf("ZX1,115200,230400", "?"), 4.5, 0.3)
        if (stopFlag.get()) return
        if (reply == "?") {
            emit(RadioEvent.Baud(baud))
            emit(RadioEvent.Warning("Firmware senza accelerazione automatica: resto a 115200."))
            return
        }
        if (reply == null) throw RadioException("Nessuna risposta CAT a 115200. Controllare CAT ON, velocita' e collegamento.")
        fastRequested = true
        reply = exchange(c, "ZXG106;".toByteArray(), setOf("ZX1", "ZX0"), 0.8)
        if (stopFlag.get()) return
        if (reply != "ZX1") throw RadioException("La radio non ha confermato il passaggio a 230400. Riconnettersi.")
        c.baudRate = FAST_BAUD
        linkBaud = FAST_BAUD
        c.resetInput()
        reply = exchange(c, ";ZX2;".toByteArray(), setOf("ZX2", "ZX0"), 1.2, 0.2)
        if (stopFlag.get()) return
        if (reply != "ZX2") throw RadioException("Nessuna conferma a 230400. La radio tornera' da sola a 115200.")
        emit(RadioEvent.Baud(linkBaud))
    }

    private fun pauseForJournal(c: SerialLink, parser: Parser): Boolean {
        if (exchange(c, "ZP0;".toByteArray(), setOf("ZP0"), 1.5, parser = parser) == null) {
            if (stopFlag.get()) return false
            throw RadioException("La radio non ha confermato la pausa del panorama. Riconnettersi.")
        }
        if (linkBaud != baud) { c.baudRate = baud; linkBaud = baud; fastRequested = false; emit(RadioEvent.Baud(baud)) }
        return !stopFlag.get()
    }

    private fun runJournal(c: SerialLink, job: JournalJob) {
        val cancelled = { stopFlag.get() }
        try {
            val message = when (job.action) {
                JournalAction.SYNC -> {
                    val epoch = Ft8Log.syncTime(c, cancelled)
                    val utc = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                        .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochSecond(epoch))
                    "Ora impostata: $utc UTC."
                }
                JournalAction.CLEAR -> {
                    Ft8Log.clear(c, cancelled)
                    "Giornale cancellato. Reimpostare l'UTC prima dei prossimi QSO."
                }
                JournalAction.DOWNLOAD -> {
                    val journal = Ft8Log.download(c, linkBaud, cancelled)
                    job.onJournal?.invoke(journal) ?: "QSO scaricati: ${journal.records.size}."
                }
            }
            emit(RadioEvent.JournalDone(message))
        } catch (e: Exception) {
            if (!cancelled()) emit(RadioEvent.JournalError(e.message ?: e.toString()))
        }
    }

    private fun shutdownLink(c: SerialLink) {
        try {
            if (fastRequested && linkBaud != FAST_BAUD) c.baudRate = FAST_BAUD
            c.write("ZA12;ZP0;")
            var tail = ByteArray(0)
            val end = monotonic() + 0.2
            while (monotonic() < end) {
                tail += c.read(512)
                if (String(tail, Charsets.ISO_8859_1).contains("ZP0;")) break
                if (tail.size > 4096) tail = tail.copyOfRange(tail.size - 4, tail.size)
            }
        } catch (_: Exception) {}
        try { c.baudRate = baud } catch (_: Exception) {}
        try { c.close() } catch (_: Exception) {}
    }

    override fun run() {
        var link: SerialLink? = null
        try {
            link = opener()
            link.resetInput()
            negotiateSpeed(link)
            if (!stopFlag.get()) mainLoop(link)
        } catch (e: Exception) {
            emit(RadioEvent.Error(e.message ?: e.toString()))
        } finally {
            link?.let { shutdownLink(it) }
            emit(RadioEvent.Closed)
        }
    }

    private fun mainLoop(c: SerialLink) {
        var parser = Parser()
        c.write("ZP;ZQ;")
        var started = false; var gotStatus = false; var controls = false
        var version = 2
        val openedAt = monotonic()
        var lastReply = openedAt; var lastQuery = openedAt; var lastValues = openedAt
        var lastKeepalive = 0.0
        var flags = 0
        emit(RadioEvent.Status("Verifica firmware…"))
        while (!stopFlag.get()) {
            val now = monotonic()
            if (started) {
                var job: JournalJob? = null
                if (gotStatus) job = journalJobs.poll()
                if (job != null) {
                    if (flags and 1 != 0) { emit(RadioEvent.JournalError("Passare in ricezione e ripetere l'operazione.")); continue }
                    if (!pauseForJournal(c, parser)) break
                    runJournal(c, job)
                    if (stopFlag.get()) break
                    negotiateSpeed(c)
                    if (stopFlag.get()) break
                    parser = Parser()
                    c.write("ZP$version;ZQ;")
                    val t = monotonic(); lastQuery = t; lastReply = t; lastKeepalive = t
                    continue
                }
                val toSend = synchronized(lock) { LinkedHashMap(pending).also { pending.clear() } }
                val commands = ArrayList<String>()
                for ((k, v) in toSend) commands.add(if (k == FREQ_KEY) "ZF$v;" else "ZV$k,$v;")
                while (commands.size < 8) commands.add(actions.poll() ?: break)
                if (commands.isNotEmpty()) c.write(commands.joinToString(""))
                if (now - lastKeepalive >= 0.5) { c.write("ZP$version;"); lastKeepalive = now }
                if (controls && now - lastValues >= 0.8) { c.write("ZV;"); lastValues = now }
            }
            if (now - lastQuery >= 0.3) { c.write(if (started) "ZQ;" else "ZP;ZQ;"); lastQuery = now }
            val data = c.read(4096)
            if (data.isNotEmpty()) for (event in parser.feed(data)) {
                lastReply = monotonic()
                if (event is FrameEvent) {
                    flags = event.frame.flags
                    synchronized(lock) { latestFrame = event.frame }
                    continue
                }
                val text = (event as TextEvent).text
                when {
                    text.startsWith("ZP") && "," in text -> {
                        val fields = text.substring(2).split(",")
                        if (fields.size != 4 || fields[1] != "512" || fields[2] != "48000")
                            throw RadioException("Protocollo panorama incompatibile")
                        if (!started) { started = true; c.write("ZP2;"); lastKeepalive = now }
                        emit(RadioEvent.Connected(fields[3].toInt()))
                    }
                    text == "ZP2" -> if (!controls) { controls = true; c.write("ZP;ZV;ZT0;ZT1;ZT2;ZT3;ZT4;ZT5;ZT6;") }
                    text == "?" && started && version == 2 && !controls -> {
                        version = 1
                        c.write("ZP1;")
                        emit(RadioEvent.Warning("Firmware vecchio: disponibili panorama e frequenza. Per il controllo completo installare PC CONTROL."))
                    }
                    text.startsWith("ZQ") -> {
                        val f = text.substring(2).split(",")
                        if (f.size == 3) {
                            val hz = f[0].toInt(); val mode = f[1].toInt(); val nf = f[2].toInt()
                            if (hz in Protocol.DIAL_MIN..Protocol.DIAL_MAX && mode in Protocol.MODES.indices) {
                                flags = nf; gotStatus = true
                                emit(RadioEvent.Radio(hz, mode, flags))
                            }
                        }
                    }
                    text.startsWith("ZV1,") -> {
                        val v = text.substring(4).split(",").map { it.toInt() }
                        if (v.size == Controls.VALUE_COUNT) emit(RadioEvent.Settings(v))
                    }
                    text.startsWith("ZT") && "," in text -> {
                        val (ident, hex) = text.substring(2).split(",", limit = 2)
                        val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                        emit(RadioEvent.Text(ident.toInt(), String(bytes, Charsets.US_ASCII)))
                    }
                    (text.startsWith("ZK") || text.startsWith("ZA") || text.startsWith("ZH")) && "," in text -> {
                        val (ident, ok) = text.substring(2).split(",").map { it.toInt() }
                        if (ok == 0) emit(RadioEvent.Warning("Comando ${text.substring(0, 2)}$ident rifiutato: controllare modo e stato della radio."))
                        else {
                            emit(RadioEvent.Ack(text.substring(0, 2), ident))
                            if (text.startsWith("ZH")) c.write("ZT$ident;")
                        }
                        if (controls) c.write("ZV;ZQ;")
                    }
                    text == "ZF0" -> emit(RadioEvent.Warning("Sintonia non disponibile: fermare TX, beacon o FT8 interno."))
                }
            }
            if (!started && now - openedAt > 4)
                throw RadioException("Nessuna risposta del panorama. Serve il firmware PC CONTROL, CAT ON e la stessa velocita'.")
            if (started && now - lastReply > 4) throw RadioException("Risposte interrotte. Controllare cavo e alimentazione.")
            if (started && !gotStatus && now - openedAt > 4) throw RadioException("Nessuno stato di frequenza dalla radio.")
        }
    }

    companion object {
        const val FAST_BAUD = 230_400
        const val BASE_BAUD = 115_200
        private const val FREQ_KEY = -1
    }
}
