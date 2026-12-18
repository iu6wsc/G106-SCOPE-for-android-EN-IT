package g106.core

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Matematica di spettro/waterfall: palette, storico, smoothing, pixel<->frequenza.
 * Porting 1:1 di core-py/g106core/spectrum.py. Il disegno resta alla UI.
 */
object Spectrum {
    const val POINTS = 512
    const val SPAN_HZ = 48_000
    const val HISTORY_CAPACITY = 2400
    const val ROW_INTERVAL = 0.05           // una riga ogni 50 ms
    const val DEFAULT_FLOOR = -120.0
    const val DEFAULT_CEILING = -40.0

    /** Nomi originali russi: Радуга, Классика, Огонь, Лёд, Зелёная, Серая. */
    val PALETTES: Map<String, List<IntArray>> = linkedMapOf(
        "RAINBOW" to listOf(intArrayOf(3, 7, 29), intArrayOf(12, 32, 195), intArrayOf(0, 170, 255), intArrayOf(0, 225, 130), intArrayOf(235, 236, 0), intArrayOf(255, 100, 0), intArrayOf(255, 20, 30)),
        "CLASSIC" to listOf(intArrayOf(4, 9, 21), intArrayOf(12, 36, 106), intArrayOf(17, 112, 178), intArrayOf(16, 219, 218), intArrayOf(240, 243, 173)),
        "FIRE" to listOf(intArrayOf(9, 4, 16), intArrayOf(82, 10, 65), intArrayOf(192, 25, 35), intArrayOf(255, 122, 9), intArrayOf(255, 248, 186)),
        "ICE" to listOf(intArrayOf(3, 10, 28), intArrayOf(16, 56, 130), intArrayOf(26, 166, 228), intArrayOf(174, 245, 255), intArrayOf(255, 255, 255)),
        "GREEN" to listOf(intArrayOf(2, 12, 10), intArrayOf(1, 75, 45), intArrayOf(6, 181, 77), intArrayOf(156, 240, 45), intArrayOf(247, 255, 171)),
        "GRAY" to listOf(intArrayOf(4, 8, 14), intArrayOf(65, 73, 83), intArrayOf(145, 153, 162), intArrayOf(248, 250, 253)),
    )

    /** Tavolozza piatta di 768 interi (R,G,B per i 256 livelli grezzi). */
    fun colorTable(name: String, floor: Double = -128.0, ceiling: Double = -0.5): IntArray {
        val stops = PALETTES.getValue(name)
        val out = IntArray(768)
        for (value in 0 until 256) {
            val t = min(1.0, max(0.0, ((-128 + value * 0.5) - floor) / max(1.0, ceiling - floor)))
            val pos = t * (stops.size - 1)
            val lo = min(stops.size - 2, pos.toInt())
            val mix = pos - lo
            for (i in 0 until 3) out[value * 3 + i] = Math.rint(stops[lo][i] * (1 - mix) + stops[lo + 1][i] * mix).toInt()
        }
        return out
    }

    /** Colore ARGB (opaco) di ogni livello grezzo 0..255. */
    fun argbTable(name: String, floor: Double, ceiling: Double): IntArray {
        val t = colorTable(name, floor, ceiling)
        return IntArray(256) { (0xFF shl 24) or (t[it * 3] shl 16) or (t[it * 3 + 1] shl 8) or t[it * 3 + 2] }
    }

    /** Smoothing esponenziale: attacco 18 ms, rilascio 90 ms; dt in secondi (0.001–0.1). */
    fun smooth(current: DoubleArray, target: DoubleArray, dtIn: Double): DoubleArray {
        val dt = min(0.1, max(0.001, dtIn))
        return DoubleArray(min(current.size, target.size)) {
            val a = current[it]; val b = target[it]
            a + (b - a) * (1 - exp(-dt / (if (b > a) 0.018 else 0.09)))
        }
    }

    /** Limiti dBFS del display; valori non validi -> (-120, -40). */
    fun parseLimits(floorText: String, ceilingText: String): Pair<Double, Double> {
        val c = parsePyFloat(ceilingText); val f = parsePyFloat(floorText)
        if (c == null || f == null || !(f + c).isFinite() || c - f < 5) return DEFAULT_FLOOR to DEFAULT_CEILING
        return f to c
    }

    /** Polilinea (x,y) in pixel dello spettro; y=0 in alto. */
    fun spectrumPoints(levels: DoubleArray, width: Int, height: Int, floor: Double, ceiling: Double): Array<DoubleArray> =
        Array(levels.size) { i ->
            doubleArrayOf(i * (width - 1) / 511.0,
                (height - 1) * (1 - min(1.0, max(0.0, (levels[i] - floor) / (ceiling - floor)))))
        }

    /** Indice 0-255 nella tavolozza a piena scala per il riempimento sotto la curva. */
    fun fillGradientIndex(y: Double, height: Int, peakY: Double): Int =
        min(255, max(0, Math.rint(((height - 1) - y) / max(1.0, (height - 1) - peakY) * 255).toInt()))

    fun frequencyAtSpectrum(center: Int, x: Double, width: Double): Int =
        Math.rint((center - 24000) + (x / width) * SPAN_HZ).toInt()

    /** 5 tacche dell'asse frequenza: (posizione 0..1, MHz con 3 decimali). */
    fun axisLabels(center: Int): List<Pair<Double, String>> =
        (0..4).map { i -> (i / 4.0) to fmtFixed(((center - 24000) + i * 12000) / 1e6, 3) }

    /** 6 tacche dell'asse livelli: (posizione 0..1 dall'alto, dBFS). */
    fun levelLabels(floor: Double, ceiling: Double): List<Pair<Double, String>> =
        (0..5).map { i -> (i / 5.0) to fmtFixed(ceiling - i * (ceiling - floor) / 5, 0) }

    fun snap(frequency: Double, step: Int): Int = (Math.rint(frequency / step) * step).toInt()
}

/** [blank]: riga vuota (nessun dato valido); [tx]: la riga è vuota perché la radio stava trasmettendo. */
class HistoryRow(val levels: ByteArray, val center: Int, val span: Int, val dial: Int,
                 val blank: Boolean = false, val tx: Boolean = false)

/** Righe del waterfall; la più recente è a indice 0. */
class History(private val capacity: Int = Spectrum.HISTORY_CAPACITY) {
    private val rows = ArrayDeque<HistoryRow>()
    val size get() = rows.size
    operator fun get(i: Int): HistoryRow = rows[i]

    private fun push(r: HistoryRow) { rows.addFirst(r); if (rows.size > capacity) rows.removeLast() }
    fun append(f: SpectrumFrame) = push(HistoryRow(f.levels, f.center, f.span, f.dial))
    fun blank(f: SpectrumFrame, tx: Boolean = false) =
        push(HistoryRow(ByteArray(Spectrum.POINTS), f.center, f.span, f.dial, blank = true, tx = tx))
    fun clear() = rows.clear()

    /** Frequenza sotto il pixel (x,y) del waterfall (righe alte 2 px, scroll = phase). */
    fun frequencyAt(x: Double, y: Double, width: Double, phase: Double = 0.0): Int? {
        val index = ((y + 2 - 2 * phase) / 2).toInt()
        if (rows.isEmpty() || index < 0 || index >= rows.size) return null
        val row = rows[index]
        return Math.rint((row.center - row.span / 2.0) + min(1.0, max(0.0, x / width)) * row.span).toInt()
    }
}
