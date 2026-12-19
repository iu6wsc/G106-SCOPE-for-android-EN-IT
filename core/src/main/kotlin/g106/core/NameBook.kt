package g106.core

/**
 * Rubrica leggera dei nomi degli operatori (solo il nome di battesimo), usata UNICAMENTE per mostrare un'etichetta sotto il
 * nominativo dentro l'app. Il nome NON fa parte di [Qso], NON entra nel file del Logbook e NON viene mai esportato
 * nell'ADIF: sta in una cache a parte, limitata e cancellabile. Chiave = nominativo base (senza /P, /M, prefissi).
 */
class NameBook(private val max: Int = MAX_ENTRIES) {
    private class Entry(var name: String, var usedSec: Long)

    private val map = LinkedHashMap<String, Entry>()

    val size get() = map.size

    private fun keyOf(call: String) = Spots.baseCall(Logbook.cleanCall(call))

    /** Nome già noto per [call], oppure null. */
    fun get(call: String): String? {
        val k = keyOf(call)
        return if (k.length < 3) null else map[k]?.name
    }

    /**
     * Memorizza (o aggiorna) il nome di [call]. Un nome vuoto cancella la voce. Ritorna true se qualcosa è cambiato.
     * Oltre il limite si eliminano le voci usate meno di recente.
     */
    fun put(call: String, rawName: String, nowSec: Long): Boolean {
        val k = keyOf(call)
        if (k.length < 3) return false
        val name = clean(rawName)
        if (name.isEmpty()) return map.remove(k) != null
        val old = map[k]
        if (old != null && old.name == name) { old.usedSec = nowSec; return false }
        map.remove(k)
        map[k] = Entry(name, nowSec)
        while (map.size > max) {
            val oldest = map.entries.minByOrNull { it.value.usedSec }?.key ?: break
            map.remove(oldest)
        }
        return true
    }

    fun clear() = map.clear()

    fun toJson(): String {
        val sb = StringBuilder("{\"v\":1,\"n\":[")
        var first = true
        for ((k, e) in map) {
            if (!first) sb.append(',')
            first = false
            sb.append("{\"c\":").append(q(k)).append(",\"n\":").append(q(e.name)).append(",\"t\":").append(e.usedSec).append('}')
        }
        return sb.append("]}").toString()
    }

    companion object {
        const val MAX_ENTRIES = 500
        const val MAX_LEN = 24

        private fun q(s: String) = buildString {
            append('"')
            for (ch in s) when {
                ch == '"' -> append("\\\""); ch == '\\' -> append("\\\\")
                ch < ' ' -> append(' ')
                else -> append(ch)
            }
            append('"')
        }

        @Suppress("UNCHECKED_CAST")
        fun fromJson(text: String): NameBook {
            val b = NameBook()
            val root = JsonLite.parse(text) as? Map<String, Any?> ?: return b
            for (e in (root["n"] as? List<*>) ?: emptyList<Any?>()) {
                val m = e as? Map<String, Any?> ?: continue
                val c = m["c"] as? String ?: continue
                val n = m["n"] as? String ?: continue
                val t = (m["t"] as? Double)?.toLong() ?: 0L
                b.put(c, n, t)
            }
            return b
        }

        /** Nome pulito: senza caratteri di controllo né «<», «>», spazi doppi, al massimo [MAX_LEN] caratteri; TUTTO MAIUSCOLO o minuscolo diventa «Iniziale maiuscola». */
        fun clean(raw: String): String {
            val t = raw.filter { it >= ' ' && it != '<' && it != '>' && it != '\u007f' }.trim().replace(Regex("\\s+"), " ").take(MAX_LEN).trim()
            if (t.isEmpty()) return t
            val letters = t.filter { it.isLetter() }
            return if (letters.isNotEmpty() && (letters == letters.uppercase() || letters == letters.lowercase())) title(t) else t
        }

        private fun title(s: String): String {
            val sb = StringBuilder()
            var start = true
            for (ch in s) {
                sb.append(if (start && ch.isLetter()) ch.uppercaseChar() else if (ch.isLetter()) ch.lowercaseChar() else ch)
                start = ch == ' ' || ch == '-' || ch == '\''
            }
            return sb.toString()
        }

        /** Solo il nome di battesimo da un nome completo («Thomas Witherspoon» → «Thomas»). */
        fun firstName(full: String): String = clean(full).substringBefore(' ')

        /**
         * Nome dalla risposta JSON del profilo POTA ({"callsign":…, "name":"Mario Rossi", …}). Null se manca o il testo non è JSON.
         * Si tiene solo il nome di battesimo.
         */
        fun parseLookup(json: String): String? = try {
            @Suppress("UNCHECKED_CAST")
            val m = JsonLite.parse(json) as? Map<String, Any?>
            (m?.get("name") as? String)?.let { firstName(it) }?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }
}
