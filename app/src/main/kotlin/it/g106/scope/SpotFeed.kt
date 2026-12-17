package it.g106.scope

import g106.core.Spot
import g106.core.SpotSource
import g106.core.Spots
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/**
 * Scarica gli spot del DX-Cluster in un thread dedicato (la schermata non aspetta mai la rete).
 *  - HamQTH (cluster completo, API v2 senza chiave; ripiego sull'API v1 CSV), POTA e SOTA (feed ufficiali).
 *  - Aggiornamento ogni [REFRESH_SECONDS] s, mai più spesso di [MIN_GAP_SECONDS] s (richiesta dei gestori dei feed).
 *  - Senza rete: si tengono gli ultimi spot ricevuti e si riprova con pause crescenti (fino a 5 minuti).
 *  - Ogni sorgente è indipendente: se una non risponde le altre continuano a funzionare.
 * [onChange] viene chiamata sul thread di rete: chi la riceve deve passare al thread UI.
 */
class SpotFeed(private val onChange: () -> Unit) {
    class Status(val source: SpotSource, val ok: Boolean?, val count: Int, val atMs: Long, val error: String?)

    private val lock = Object()
    private var running = false
    private var generation = 0
    private var wanted: Set<SpotSource> = emptySet()
    private val nextAt = HashMap<SpotSource, Long>()
    private val lastFetch = HashMap<SpotSource, Long>()
    private val fails = HashMap<SpotSource, Int>()
    private val results = HashMap<SpotSource, List<Spot>>()
    private val states = HashMap<SpotSource, Status>()
    @Volatile private var merged: List<Spot> = emptyList()

    /** Avvia (o aggiorna l'elenco delle sorgenti richieste). Le sorgenti nuove vengono scaricate subito. */
    fun start(sources: Set<SpotSource>) {
        synchronized(lock) {
            wanted = sources
            for (s in sources) if (!nextAt.containsKey(s)) nextAt[s] = 0L
            remerge()
            if (!running) {
                running = true
                val gen = ++generation
                Thread({ work(gen) }, "dx-feed").apply { isDaemon = true; start() }
            }
            lock.notifyAll()
        }
    }

    /** Ferma il download. [clear]: dimentica anche gli spot ricevuti (DX-Cluster su OFF). */
    fun stop(clear: Boolean = false) {
        synchronized(lock) {
            running = false; generation++
            if (clear) { results.clear(); states.clear(); nextAt.clear(); fails.clear(); lastFetch.clear(); merged = emptyList() }
            lock.notifyAll()
        }
    }

    /** Spot attuali (già uniti e senza duplicati, non ancora filtrati). */
    fun snapshot(): List<Spot> = merged

    fun statuses(): List<Status> = synchronized(lock) { wanted.sortedBy { it.ordinal }.map { states[it] ?: Status(it, null, 0, 0L, null) } }

    /** Aggiornamento manuale. false se l'ultimo è troppo recente (pausa minima tra due richieste). */
    fun refreshNow(): Boolean = synchronized(lock) {
        val now = System.currentTimeMillis()
        if (!running || wanted.isEmpty()) return false
        if (wanted.any { now - (lastFetch[it] ?: 0L) < MIN_GAP_SECONDS * 1000 }) return false
        for (s in wanted) nextAt[s] = 0L
        fails.clear()
        lock.notifyAll()
        true
    }

    private fun remerge() {
        merged = Spots.merge(wanted.mapNotNull { results[it] })
    }

    private fun work(gen: Int) {
        while (true) {
            var todo: List<SpotSource> = emptyList()
            synchronized(lock) {
                while (true) {
                    if (!running || gen != generation) return
                    val now = System.currentTimeMillis()
                    val due = wanted.filter { now >= (nextAt[it] ?: 0L) }
                    if (due.isNotEmpty()) { todo = due; break }
                    val soon = wanted.minOfOrNull { nextAt[it] ?: 0L } ?: (now + 60_000)
                    lock.wait(maxOf(300L, minOf(soon - now, 30_000L)))
                }
            }
            for (s in todo) {
                synchronized(lock) { if (!running || gen != generation) return }
                val startMs = System.currentTimeMillis()
                var list: List<Spot>? = null
                var err: String? = null
                try { list = fetch(s) } catch (e: Exception) { err = explain(e) }
                synchronized(lock) {
                    if (!running || gen != generation) return
                    val now = System.currentTimeMillis()
                    lastFetch[s] = startMs
                    if (list != null) {
                        results[s] = list; fails[s] = 0
                        states[s] = Status(s, true, list.size, now, null)
                        nextAt[s] = now + REFRESH_SECONDS * 1000
                    } else {
                        val n = (fails[s] ?: 0) + 1; fails[s] = n
                        val old = states[s]
                        states[s] = Status(s, false, results[s]?.size ?: 0, old?.atMs ?: 0L, err)
                        nextAt[s] = now + minOf(300L, 20L shl minOf(n - 1, 4)) * 1000
                    }
                    remerge()
                }
            }
            onChange()
        }
    }

    private fun fetch(s: SpotSource): List<Spot> {
        val now = System.currentTimeMillis() / 1000
        return when (s) {
            SpotSource.POTA -> Spots.parsePota(get("https://api.pota.app/spot/activator"), now)
            SpotSource.SOTA -> Spots.parseSota(get("https://api2.sota.org.uk/api/spots/-1/all"), now)
            SpotSource.HAMQTH -> try {
                val r = Spots.parseHamQth(get("https://www.hamqth.com/api/v2/spots?limit=200"), now)
                // risposta vuota o in altro formato: si prova l'API v1 (CSV) prima di dichiarare l'errore
                if (r.isEmpty()) Spots.parseHamQthCsv(get("https://www.hamqth.com/dxc_csv.php?limit=200"), now) else r
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                Spots.parseHamQthCsv(get("https://www.hamqth.com/dxc_csv.php?limit=200"), now)
            }
        }
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 10000; c.requestMethod = "GET"
        c.setRequestProperty("User-Agent", USER_AGENT)
        c.setRequestProperty("Accept", "application/json, text/plain, */*")
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val out = ByteArrayOutputStream()
            c.inputStream.use { ins ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw IOException("risposta troppo grande")
                }
            }
            return out.toString("UTF-8")
        } finally {
            c.disconnect()
        }
    }

    private fun explain(e: Exception): String = when (e) {
        is UnknownHostException, is ConnectException -> "rete non disponibile"
        is SocketTimeoutException -> "il server non risponde (timeout)"
        is IllegalArgumentException -> "risposta in formato non riconosciuto"
        is IOException -> e.message ?: "errore di rete"
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        const val REFRESH_SECONDS = 60L
        const val MIN_GAP_SECONDS = 15L
        const val MAX_BYTES = 2_000_000
        const val USER_AGENT = "G106Scope/1.0 (Android; radioamatori; DX-Cluster)"
    }
}
