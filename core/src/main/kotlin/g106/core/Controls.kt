package g106.core

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** Formattazione tipo Python f"{x:.Nf}" (arrotondamento half-even sul valore binario esatto). */
fun fmtFixed(x: Double, digits: Int): String {
    var s = BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
    if ((x < 0 || (x == 0.0 && 1.0 / x < 0)) && !s.startsWith("-")) s = "-$s"
    return s
}

/** Formattazione tipo Python f"{x:g}" per i valori usati dai controlli. */
fun fmtG(x: Double): String {
    if (x == 0.0) return if (1.0 / x < 0) "-0" else "0"
    val r = BigDecimal(x).round(MathContext(6, RoundingMode.HALF_EVEN)).stripTrailingZeros()
    return r.toPlainString()
}

/** Float come Python float(): solo decimali con eventuale esponente. */
private val FLOAT_RE = Regex("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")
fun parsePyFloat(text: String): Double? = text.trim().takeIf { FLOAT_RE.matches(it) }?.toDouble()

data class Control(
    val id: Int, val label: String, val low: Int = 0, val high: Int = 1, val step: Int = 1,
    val scale: Double = 1.0, val offset: Double = 0.0,
    val names: List<String> = emptyList(), val values: List<Int> = emptyList(),
) {
    /** Valore grezzo del firmware -> testo mostrato. */
    fun text(raw: Int): String {
        if (names.isNotEmpty()) {
            if (values.isNotEmpty()) {
                val i = values.indexOf(raw)
                return if (i >= 0) names[i] else "$raw (legacy)"
            }
            return if (raw in low..high) names[raw - low] else raw.toString()
        }
        return fmtG(raw * scale + offset)
    }

    /** Testo -> valore grezzo da inviare; IllegalArgumentException se fuori limiti. */
    fun value(text: String): Int {
        if (names.isNotEmpty()) {
            val i = names.indexOf(text)
            require(i >= 0) { "$label: valore non valido" }
            return if (values.isNotEmpty()) values[i] else low + i
        }
        val bad = IllegalArgumentException("$label: ${text(low)} … ${text(high)}")
        val v = parsePyFloat(text.replace(",", ".")) ?: throw bad
        val value = (v - offset) / scale
        if (!value.isFinite()) throw bad
        val result = Math.rint(value).toInt()
        if (Math.abs(result - value) > 0.001 || result !in low..high || (result - low) % step != 0) throw bad
        return result
    }

    /** Numero di posizioni di una SeekBar: indici 0..n-1 su valori low, low+step, ... */
    val positions: Int get() = if (names.isNotEmpty()) names.size else (high - low) / step + 1
}

object Controls {
    const val VALUE_COUNT = 57
    const val FLAG_TX = 1
    const val FLAG_TUNE_OK = 4
    const val EXT_SPEAKER_ID = 41
    val MODE_CHOICES = Protocol.MODES + "WFM (88–108)"

    // Azioni ZA<n>;
    const val ACTION_PREV_BAND = 0
    const val ACTION_NEXT_BAND = 1
    const val ACTION_SAVE_SETTINGS = 2
    const val ACTION_TX = 3
    const val ACTION_RX_STOP = 4
    const val ACTION_CQ = 5
    const val ACTION_CALL = 6
    const val ACTION_REPLY = 7
    const val ACTION_END = 8
    const val ACTION_BEACON_START = 9
    const val ACTION_BEACON_STOP = 10
    const val ACTION_SAVE_MEMORY = 11

    /** Campi di testo in EEPROM: indice = <ident> di ZT<ident>. */
    val TEXT_FIELDS = listOf("CALL SIGN" to 15, "FT8 QTH" to 4, "CW BEACON" to 24,
        "CW CQ" to 63, "CW CALL" to 63, "CW REPLY" to 63, "CW END" to 63)

    private fun toggle(id: Int, label: String) = Control(id, label, names = listOf("OFF", "ON"))
    private val EQ = listOf("LOW", "MID", "HIGH")

    private val SOFT_LABELS = listOf(
        "V/M", "A/B", "MW", "MC", "CWF", "CWT", "CWR", "QSK", "SPD", "KEY", "IMB", "CALL", "SPL",
        "SCOPE", "BEEP", "VER", "WFM", "B.LIM", "MIC", "TXP", "SSB", "ZOOM", "AGC", "SQL", "EQLO",
        "EQMD", "EQHI", "COMP", "NB", "NR", "CWMON", "CWSET", "EQ", "RXLO", "RXMD", "RXHI", "BASIC",
        "BAND", "MODE", "BW", "MIC SET", "PGA", "BANK", "CW DEC", "PRACT", "FT8", "BEACON", "", "",
        "", "RX", "TX", "CW", "DISP", "SYS", "BEACON", "DIGI", "CAT")
    private val SOFT_ACTIONS = listOf(0, 1, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 17, 18, 19, 21, 22, 23, 24, 25, 26,
        27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 41, 42, 43, 44, 45, 46, 50, 51, 52, 53, 54, 55, 56, 57)
    val SOFT_VALUES = listOf(0) + SOFT_ACTIONS.map { it + 1 }
    val SOFT_NAMES = listOf("EMPTY") + SOFT_ACTIONS.map { "${it + 1}: ${SOFT_LABELS[it]}" }

    val GROUPS: Map<String, List<Control>> = linkedMapOf(
        "RX" to listOf(
            Control(3, "Volume", 0, 35), toggle(5, "PREAMP"), Control(6, "BANDWIDTH, Hz", 50, 12500),
            Control(7, "PGA GAIN, dB", 0, 30, scale = 0.5),
            Control(8, "AGC", 0, 3, names = listOf("OFF", "SLOW", "FAST", "HARD")),
            Control(9, "SQL", 0, 9), Control(10, "NB", 0, 9), Control(11, "NR", 0, 9),
        ) + EQ.mapIndexed { i, n -> Control(12 + i, "RX EQ $n, dB", 0, 24, offset = -12.0) },
        "TX" to listOf(
            Control(4, "TX POWER, %", 10, 100, 10), Control(15, "MIC GAIN, dB", 0, 60, scale = 0.5),
            Control(16, "COMP", 0, 10), toggle(17, "COMPANDER"), Control(18, "REVERB", 0, 9),
            Control(19, "ROOM", 1, 9), Control(20, "PITCH, semitoni", 0, 12, offset = -6.0),
        ) + EQ.mapIndexed { i, n -> Control(21 + i, "TX EQ $n, dB", 0, 24, offset = -12.0) } +
            Control(40, "ROGER BEEP", 0, 3, names = listOf("OFF", "TONE 1", "TONE 2", "TONE 3")),
        "CW" to listOf(
            Control(24, "KEY TYPE", 0, 2, names = listOf("STRAIGHT", "IAMBIC", "IAMBIC REV")),
            Control(25, "IAMBIC MODE", 0, 1, names = listOf("A", "B")),
            Control(26, "SPEED, WPM", 5, 50),
            Control(27, "DASH RATIO", 0, 4, names = listOf("2.0", "2.5", "3.0", "3.5", "4.0")),
            Control(28, "SIDETONE, Hz", 500, 1000), Control(29, "MONITOR", 0, 10),
            Control(30, "QSK DELAY, ms", 0, 1000),
            Control(31, "CW DEC", 0, 2, names = listOf("OFF", "ADAPTIVE", "SCHMITT")),
            toggle(32, "CW PRACTICE"), Control(33, "RIT, Hz", -995, 995), Control(34, "XIT, Hz", -995, 995),
            Control(54, "Manopola sintonia", names = listOf("RIT", "XIT")),
        ),
        "LCD" to listOf(
            Control(35, "SCOPE", 0, 2, names = listOf("SCOPE + S", "SCOPE", "BIG SCOPE")),
            Control(36, "ZOOM", 10, 30, scale = 0.1), toggle(37, "INVERT DISPLAY"), toggle(38, "BEEP"),
            toggle(39, "FULL BAND"), toggle(41, "EXT SPEAKER"), toggle(42, "LOCK"),
        ),
        "VFO" to listOf(
            Control(1, "VFO / MEM", 0, 2, names = listOf("VFO A", "VFO B", "MEM")), toggle(2, "SPLIT"),
            Control(45, "Banco memoria", 0, 49, offset = 1.0),
            Control(56, "Banda", 0, 22, names = listOf(
                "SWL <1.8", "160M", "SWL 2–3.5", "80M", "SWL 4–5.3", "60M", "SWL 5.4–7", "40M",
                "SWL 7.3–10.1", "30M", "SWL 10.15–14", "20M", "SWL 14.35–18", "17M",
                "SWL 18.17–21", "15M", "SWL 21.45–24.89", "12M", "SWL 24.99–26.96", "11M CB",
                "SWL 27.405–28", "10M", "SWL 29.7–30")),
            Control(43, "BEACON WPM", 5, 50), Control(44, "BEACON DELAY, s", 1, 3600),
        ),
        "F1–F8" to (0 until 8).map { Control(46 + it, "F${it + 1}", 0, 58, names = SOFT_NAMES, values = SOFT_VALUES) },
    )

    val ALL: Map<Int, Control> = GROUPS.values.flatten().associateBy { it.id }

    /** Volume massimo: 25 con EXT SPEAKER attivo, altrimenti 35. */
    fun volumeMax(values: List<Int>?): Int = if (values != null && values[EXT_SPEAKER_ID] != 0) 25 else 35

    /** Larghezze di banda offerte dalla UI in base al modo (ID 0). */
    fun bandwidthChoices(mode: Int): List<Int> = when (mode) {
        4, 5 -> listOf(50, 250, 500)
        6 -> listOf(12500)
        else -> (1800..6000 step 100).toList()
    }
}
