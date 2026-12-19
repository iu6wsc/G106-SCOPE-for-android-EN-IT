package it.g106.scope

import android.os.Handler
import android.os.Looper
import g106.core.NameBook
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Ricerca discreta del nome di un operatore (solo il nome di battesimo, per mostrarlo sotto il nominativo).
 * Una sola richiesta alla volta, timeout brevi, mai ripetuta per lo stesso nominativo per qualche ora, e solo su azione
 * dell'utente con l'app aperta: non rallenta né blocca nulla. Se il servizio non risponde o non conosce il nominativo
 * non succede niente e il nome si può scrivere a mano. Dal telefono parte solo il nominativo (profilo pubblico POTA).
 * Il risultato lo memorizza chi chiama, nella rubrica [NameBook].
 */
class NameLookup {
    private val ui = Handler(Looper.getMainLooper())
    private val tried = HashMap<String, Long>()
    @Volatile private var busy = false

    /** Cerca il nome di [key] (nominativo base); se lo trova chiama [onFound] sul thread UI. */
    fun fetch(key: String, onFound: (String) -> Unit) {
        if (busy || key.length < 3) return
        val now = System.currentTimeMillis()
        val last = tried[key]
        if (last != null && now - last < RETRY_MS) return
        tried[key] = now
        busy = true
        Thread({
            var name: String? = null
            try {
                name = NameBook.parseLookup(get(URL(ENDPOINT + URLEncoder.encode(key, "UTF-8"))))
            } catch (_: Exception) {
                // nessuna rete, nominativo sconosciuto, risposta strana: si resta senza nome
            } finally {
                busy = false
            }
            val found = name
            if (found != null) ui.post { onFound(found) }
        }, "name-lookup").apply { isDaemon = true; start() }
    }

    private fun get(url: URL): String {
        val c = url.openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 4000; c.readTimeout = 5000; c.requestMethod = "GET"
            c.setRequestProperty("User-Agent", SpotFeed.USER_AGENT)
            c.setRequestProperty("Accept", "application/json")
            if (c.responseCode !in 200..299) throw java.io.IOException("HTTP ${c.responseCode}")
            c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) throw java.io.IOException("risposta troppo grande")
                }
                return out.toString("UTF-8")
            }
        } finally {
            c.disconnect()
        }
    }

    private companion object {
        const val ENDPOINT = "https://api.pota.app/stats/user/"
        const val RETRY_MS = 6 * 3600 * 1000L
        const val MAX_BYTES = 200_000
    }
}
