package g106.core

/**
 * Lettore JSON minimale e tollerante (nessuna dipendenza: il core è Kotlin/JVM puro).
 * Restituisce: Map<String, Any?>, List<Any?>, String, Double, Boolean oppure null.
 * Errori di sintassi -> IllegalArgumentException. Serve solo a leggere i feed degli spot.
 */
object JsonLite {
    fun parse(text: String): Any? {
        val r = Reader(text.removePrefix("﻿"))
        return r.value(0)
    }

    private class Reader(val s: String) {
        var i = 0

        fun fail(msg: String): Nothing = throw IllegalArgumentException("JSON non valido ($msg, posizione $i)")

        fun skip() { while (i < s.length && s[i].isWhitespace()) i++ }

        fun peek(): Char = if (i < s.length) s[i] else '\u0000'

        fun value(depth: Int): Any? {
            if (depth > 40) fail("troppo annidato")
            skip()
            if (i >= s.length) fail("fine inattesa")
            val c = s[i]
            return when {
                c == '{' -> obj(depth)
                c == '[' -> arr(depth)
                c == '"' -> str()
                c == 't' -> lit("true", true)
                c == 'f' -> lit("false", false)
                c == 'n' -> lit("null", null)
                c == '-' || c.isDigit() -> num()
                else -> fail("carattere '$c'")
            }
        }

        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) fail("valore sconosciuto")
            i += word.length
            return v
        }

        fun num(): Double {
            val st = i
            while (i < s.length && s[i] in "+-0123456789.eE") i++
            return s.substring(st, i).toDoubleOrNull() ?: fail("numero")
        }

        fun str(): String {
            i++ // "
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("stringa non chiusa")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("escape incompleto")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail("\\u incompleto")
                                sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail("\\u non valido"))
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun arr(depth: Int): List<Any?> {
            i++ // [
            val out = ArrayList<Any?>()
            skip()
            if (peek() == ']') { i++; return out }
            while (true) {
                out.add(value(depth + 1))
                skip()
                when (peek()) {
                    ',' -> i++
                    ']' -> { i++; return out }
                    else -> fail("atteso ',' o ']'")
                }
            }
        }

        fun obj(depth: Int): Map<String, Any?> {
            i++ // {
            val out = LinkedHashMap<String, Any?>()
            skip()
            if (peek() == '}') { i++; return out }
            while (true) {
                skip()
                if (peek() != '"') fail("atteso nome campo")
                val k = str()
                skip()
                if (peek() != ':') fail("atteso ':'")
                i++
                out[k] = value(depth + 1)
                skip()
                when (peek()) {
                    ',' -> i++
                    '}' -> { i++; return out }
                    else -> fail("atteso ',' o '}'")
                }
            }
        }
    }
}
