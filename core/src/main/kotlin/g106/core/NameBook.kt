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
        /** Un nome è accettabile se ha solo lettere (e spazi, trattini, apostrofi), 2–24 caratteri, e non è un segnaposto dei servizi. */
        private fun acceptable(n: String): Boolean =
            n.length in 2..MAX_LEN && n.any { it.isLetter() } && n.none { it.isDigit() || it == '_' } &&
                n.uppercase() !in setOf("NOT_FOUND", "NOTFOUND", "N/A", "UNKNOWN", "NONE", "NULL")

        private fun finish(raw: String?): String? = raw?.let { firstName(it) }?.takeIf { acceptable(it) }

        /** Nominativi USA (K, N, W, AA–AL): gli unici coperti dal database FCC di HamDB. */
        fun isUsCall(call: String): Boolean =
            Regex("^(?:[KNW][A-Z]?|A[A-L])\\d[A-Z]{1,3}$").matches(Spots.baseCall(Logbook.cleanCall(call)))

        /** Primo valore testuale con chiave [key] in un albero JSON (HamDB annida «callsign» dentro «hamdb»). */
        private fun findKey(node: Any?, key: String): String? = when (node) {
            is Map<*, *> -> (node[key] as? String) ?: node.values.firstNotNullOfOrNull { findKey(it, key) }
            is List<*> -> node.firstNotNullOfOrNull { findKey(it, key) }
            else -> null
        }

        /** Nome (campo «fname») dalla risposta JSON di HamDB; null se il nominativo non c'è. */
        fun parseHamDb(json: String): String? = try { finish(findKey(JsonLite.parse(json), "fname")) } catch (_: Exception) { null }

        private fun xmlTag(xml: String, tag: String): String? =
            Regex("<$tag>\\s*([^<]*?)\\s*</$tag>", setOf(RegexOption.IGNORE_CASE)).find(xml)?.groupValues?.get(1)
                ?.replace("&amp;", "&")?.replace("&lt;", "")?.replace("&gt;", "")?.replace("&quot;", "\"")?.replace("&apos;", "'")
                ?.takeIf { it.isNotBlank() }

        /** Chiave di sessione dal login QRZ XML («<Key>»); null se mancano (credenziali errate o sessione scaduta). */
        fun parseQrzKey(xml: String): String? = xmlTag(xml, "Key")

        /** Nome di battesimo («<fname>») dalla risposta QRZ XML. */
        fun parseQrzName(xml: String): String? = finish(xmlTag(xml, "fname"))

        /** Identificativo di sessione dal login HamQTH. */
        fun parseHamQthSession(xml: String): String? = xmlTag(xml, "session_id")

        /** Nome con cui l'operatore va in onda («<nick>»), altrimenti il nome dell'indirizzo («<adr_name>»), dalla risposta HamQTH. */
        fun parseHamQthName(xml: String): String? = finish(xmlTag(xml, "nick")) ?: finish(xmlTag(xml, "adr_name"))

        /** Nome dal commento di uno spot, SOLO se dichiarato con una parola chiave («op Mario», «name: Mario»); altrimenti null. */
        fun fromComment(text: String): String? =
            Regex("(?i)\\b(?:op|name|nome|nom)\\s*[:=]?\\s+([\\p{L}]{2,15})\\b").find(text)?.groupValues?.get(1)?.let { finish(it) }

        fun parseLookup(json: String): String? = try {
            @Suppress("UNCHECKED_CAST")
            val m = JsonLite.parse(json) as? Map<String, Any?>
            (m?.get("name") as? String)?.let { firstName(it) }?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }
}
