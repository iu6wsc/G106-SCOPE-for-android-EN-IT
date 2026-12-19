package it.g106.scope

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import g106.core.Logbook
import g106.core.NameBook
import g106.core.Spots
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Ricerca discreta del SOLO nome di battesimo di un operatore, per mostrarlo sotto il nominativo (mai nell'ADIF).
 *
 * Catena, in quest'ordine, fermandosi alla prima fonte che risponde con un nome:
 *  1. profilo pubblico POTA (api.pota.app);
 *  2. HamDB (database FCC, solo nominativi USA);
 *  3. il callbook scelto dall'utente con un proprio account, se impostato: QRZ (XML) oppure HamQTH (XML).
 * Tutto gira su un thread a parte (una sola catena alla volta, la richiesta più recente aspetta il suo turno), con timeout
 * brevi; il risultato torna sul thread UI. Mai ripetuta per lo stesso nominativo per qualche ora. Se una fonte non risponde
 * si passa alla successiva; se nessuna conosce il nominativo, il nome si scrive a mano. Dal telefono parte solo il nominativo
 * base (più, per il callbook scelto, le credenziali dell'utente verso quel servizio). Il risultato lo memorizza chi chiama,
 * nella rubrica [NameBook]: così i nominativi già visti rispondono subito e anche senza rete.
 */
class NameLookup(private val prefs: SharedPreferences) {
    private val ui = Handler(Looper.getMainLooper())
    private val tried = HashMap<String, Long>()
    private var busyKey: String? = null
    private var pending: Pair<String, (String?) -> Unit>? = null
    @Volatile private var qrzKey: String? = null
    @Volatile private var hamQthKey: String? = null
    @Volatile private var hamQthAt = 0L

    /**
     * Avvia la ricerca del nome di [key] (nominativo base). Ritorna true se partirà (o è in coda) e allora [onDone] verrà chiamata
     * sul thread UI con il nome o con null; false se non serve (già provato da poco, nominativo troppo corto).
     */
    fun fetch(key: String, onDone: (String?) -> Unit): Boolean {
        if (key.length < 3 || key == busyKey) return false
        val last = tried[key]
        if (last != null && System.currentTimeMillis() - last < RETRY_MS) return false
        if (busyKey != null) { pending = key to onDone; return true }
        start(key, onDone)
        return true
    }

    /** Da chiamare quando l'utente cambia le credenziali del callbook: nuove sessioni e nuovi tentativi. */
    fun reset() { qrzKey = null; hamQthKey = null; tried.clear() }

    private fun start(key: String, onDone: (String?) -> Unit) {
        tried[key] = System.currentTimeMillis()
        busyKey = key
        val provider = prefs.getString(PREF_PROVIDER, "") ?: ""
        val user = prefs.getString(PREF_USER, "")?.trim() ?: ""
        val pass = prefs.getString(PREF_PASS, "") ?: ""
        Thread({
            var name: String? = null
            val steps = ArrayList<() -> String?>()
            steps += { NameBook.parseLookup(get(POTA + enc(key))) }
            if (NameBook.isUsCall(key)) steps += { NameBook.parseHamDb(get(HAMDB + enc(key) + "/json/g106scope")) }
            if (user.isNotEmpty() && pass.isNotEmpty()) {
                if (provider == PROV_QRZ) steps += { qrz(key, user, pass) }
                if (provider == PROV_HAMQTH) steps += { hamQth(key, user, pass) }
            }
            for (step in steps) {
                try { name = step() } catch (_: Exception) { /* fonte non raggiungibile: si passa alla prossima */ }
                if (name != null) break
            }
            val found = name
            ui.post {
                busyKey = null
                onDone(found)
                val p = pending; pending = null
                if (p != null && !fetch(p.first, p.second)) p.second(null)
            }
        }, "name-lookup").apply { isDaemon = true; start() }
    }

    // ---- QRZ XML (documentato: login → chiave di sessione → ricerca; il nome di battesimo è <fname>)
    private fun qrz(key: String, user: String, pass: String): String? {
        for (attempt in 0..1) {
            var k = qrzKey
            if (k == null) {
                k = NameBook.parseQrzKey(get("https://xmldata.qrz.com/xml/current/?username=${enc(user)};password=${enc(pass)};agent=$AGENT")) ?: return null
                qrzKey = k
            }
            val xml = get("https://xmldata.qrz.com/xml/current/?s=${enc(k)};callsign=${enc(key)}")
            NameBook.parseQrzName(xml)?.let { return it }
            if (xml.contains("Session Timeout", true) || xml.contains("Invalid session", true)) { qrzKey = null; continue }
            return null
        }
        return null
    }

    // ---- HamQTH XML (login → sessione di un'ora → ricerca; <nick> o <adr_name>)
    private fun hamQth(key: String, user: String, pass: String): String? {
        for (attempt in 0..1) {
            var k = hamQthKey
            if (k == null || System.currentTimeMillis() - hamQthAt > 50 * 60_000L) {
                k = NameBook.parseHamQthSession(get("https://www.hamqth.com/xml.php?u=${enc(user)}&p=${enc(pass)}")) ?: return null
                hamQthKey = k; hamQthAt = System.currentTimeMillis()
            }
            val xml = get("https://www.hamqth.com/xml.php?id=${enc(k)}&callsign=${enc(key)}&prg=$AGENT")
            NameBook.parseHamQthName(xml)?.let { return it }
            if (xml.contains("expired", true) || xml.contains("does not exist", true)) { hamQthKey = null; continue }
            return null
        }
        return null
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 3500; c.readTimeout = 4500; c.requestMethod = "GET"
            c.setRequestProperty("User-Agent", SpotFeed.USER_AGENT)
            c.setRequestProperty("Accept", "application/json, application/xml, text/xml, */*")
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

    companion object {
        const val PREF_PROVIDER = "cb_provider"
        const val PREF_USER = "cb_user"
        const val PREF_PASS = "cb_pass"
        const val PROV_NONE = ""
        const val PROV_QRZ = "qrz"
        const val PROV_HAMQTH = "hamqth"
        private const val POTA = "https://api.pota.app/stats/user/"
        private const val HAMDB = "https://api.hamdb.org/"
        private const val AGENT = "G106Scope1.0"
        private const val RETRY_MS = 6 * 3600 * 1000L
        private const val MAX_BYTES = 200_000

        /** Chiave di rubrica di un nominativo (base, senza /P). */
        fun keyOf(call: String) = Spots.baseCall(Logbook.cleanCall(call))
    }
}
