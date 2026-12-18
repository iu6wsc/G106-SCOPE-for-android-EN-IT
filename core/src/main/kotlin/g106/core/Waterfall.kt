package g106.core

/**
 * Waterfall "morbido": invece di disegnare 512 colonne x 1 riga per quadro (a blocchi), i livelli (dBFS) vengono
 *  1. leggermente filtrati tra bin vicini e nel tempo (riduce la grana del rumore, la banda occupata risalta);
 *  2. interpolati con curva cubica fino alla risoluzione dello schermo;
 *  3. interpolati anche tra una riga e la successiva (sotto-righe);
 *  4. trasformati in colore solo alla fine (tavolozza continua con curva di contrasto).
 * Tutto puro (nessuna classe Android) e quindi testabile; la UI si limita a copiare in un Bitmap le righe nuove.
 */
object WaterfallMath {
    const val LUT_SIZE = 1024
    val SMOOTH_NAMES = listOf("Off", "Media", "Alta")
    val CONTRAST_NAMES = listOf("Normale", "Medio", "Alto")

    /** Peso della riga precedente nel filtro temporale (ricorsivo: ogni riga nuova pesa 1 - a). */
    fun temporalWeight(smooth: Int) = when (smooth) { 1 -> 0.30f; 2 -> 0.50f; else -> 0f }

    /** Filtro tra bin vicini (simmetrico, somma 1): niente / [1 2 1]/4 / binomiale a 5 punti. */
    fun kernel(smooth: Int): FloatArray = when (smooth) {
        1 -> floatArrayOf(0.25f, 0.5f, 0.25f)
        2 -> floatArrayOf(1 / 16f, 4 / 16f, 6 / 16f, 4 / 16f, 1 / 16f)
        else -> floatArrayOf(1f)
    }

    /** Curva a S (smoothstep) mescolata alla retta: scurisce il rumore e accende i segnali. 0..1 -> 0..1, monotona. */
    fun contrastCurve(t: Double, contrast: Int): Double {
        val k = when (contrast) { 1 -> 0.5; 2 -> 1.0; else -> 0.0 }
        val x = t.coerceIn(0.0, 1.0)
        return (1 - k) * x + k * (x * x * (3 - 2 * x))
    }

    /** Tavolozza continua: indice 0..LUT_SIZE-1 = livello da [floor] a [ceiling] dBFS, colore ARGB opaco. */
    fun lut(name: String, floor: Double, ceiling: Double, contrast: Int): IntArray {
        val stops = Spectrum.PALETTES.getValue(name)
        return IntArray(LUT_SIZE) { i ->
            val t = contrastCurve(i / (LUT_SIZE - 1.0), contrast)
            val pos = t * (stops.size - 1)
            val lo = minOf(stops.size - 2, pos.toInt())
            val mix = pos - lo
            var rgb = 0xFF
            for (c in 0 until 3) rgb = (rgb shl 8) or Math.rint(stops[lo][c] * (1 - mix) + stops[lo + 1][c] * mix).toInt().coerceIn(0, 255)
            rgb
        }
    }

    /**
     * Da [Spectrum.POINTS] livelli grezzi a `out.size` dBFS: filtro tra bin ([smooth]) e interpolazione
     * (lineare se Off, cubica Catmull-Rom altrimenti). [work] = due vettori di POINTS float riutilizzabili.
     */
    fun upsample(levels: ByteArray, out: FloatArray, smooth: Int, work: Array<FloatArray>) {
        val n = Spectrum.POINTS
        val src = work[0]; val flt = work[1]
        for (i in 0 until n) src[i] = -128f + 0.5f * (levels[i].toInt() and 0xFF)
        val k = kernel(smooth)
        if (k.size == 1) System.arraycopy(src, 0, flt, 0, n)
        else {
            val r = k.size / 2
            for (i in 0 until n) {
                var s = 0f
                for (j in -r..r) s += k[j + r] * src[(i + j).coerceIn(0, n - 1)]
                flt[i] = s
            }
        }
        val w = out.size
        val scale = n.toFloat() / w
        for (x in 0 until w) {
            val p = (x + 0.5f) * scale - 0.5f
            val i1 = Math.floor(p.toDouble()).toInt()
            val t = p - i1
            val p1 = flt[i1.coerceIn(0, n - 1)]
            val p2 = flt[(i1 + 1).coerceIn(0, n - 1)]
            out[x] = if (smooth == 0) p1 + (p2 - p1) * t else {
                val p0 = flt[(i1 - 1).coerceIn(0, n - 1)]
                val p3 = flt[(i1 + 2).coerceIn(0, n - 1)]
                0.5f * ((2 * p1) + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t * t + (-p0 + 3 * p1 - 3 * p2 + p3) * t * t * t)
            }
        }
    }
}

/**
 * Immagine del waterfall come buffer ad anello di pixel ARGB: [rows] righe di storico, ognuna di [sub] sotto-righe,
 * larghezza [width] colonne. Una riga nuova costa un'interpolazione di [width] valori e la scrittura di [sub] sotto-righe
 * (nessuno spostamento dell'immagine): la UI ricopia nel Bitmap solo le sotto-righe cambiate ([takeDirty]).
 * La riga più recente sta a partire da [head]; le più vecchie seguono (con ritorno a capo).
 */
class WaterfallBuffer(val width: Int, val rows: Int, val sub: Int) {
    val height = rows * sub
    val pix = IntArray(width * height)
    var head = 0; private set
    /** Righe di storico scritte finora (max [rows]). */
    var filled = 0; private set

    private var lut = IntArray(WaterfallMath.LUT_SIZE)
    private var floor = -120.0
    private var scale = 1f
    private var smooth = 1
    private var bgColor = 0xFF050C16.toInt()
    private var txColor = 0xFF2A0A10.toInt()
    private var cur = FloatArray(width)
    private var prev = FloatArray(width)
    private var hasPrev = false
    private val work = arrayOf(FloatArray(Spectrum.POINTS), FloatArray(Spectrum.POINTS))
    private var pendingSub = 0
    private var fullDirty = true

    /** Imposta tavolozza e filtri; poi chiamare [rebuild] (il contenuto già calcolato non vale più). */
    fun configure(lut: IntArray, floor: Double, ceiling: Double, smooth: Int, background: Int = bgColor) {
        this.lut = lut; this.floor = floor; this.smooth = smooth; this.bgColor = background
        scale = ((WaterfallMath.LUT_SIZE - 1) / maxOf(1.0, ceiling - floor)).toFloat()
    }

    fun reset() {
        java.util.Arrays.fill(pix, bgColor)
        head = 0; filled = 0; hasPrev = false; pendingSub = 0; fullDirty = true
    }

    /** Ricostruisce tutto dallo storico (dalla riga più vecchia visibile alla più recente). */
    fun rebuild(h: History) {
        reset()
        for (r in minOf(rows, h.size) - 1 downTo 0) push(h[r])
    }

    fun push(row: HistoryRow) {
        val a = WaterfallMath.temporalWeight(smooth)
        var ok = false
        if (!row.blank) {
            WaterfallMath.upsample(row.levels, cur, smooth, work)
            if (a > 0f && hasPrev) for (x in 0 until width) cur[x] = (1 - a) * cur[x] + a * prev[x]
            ok = true
        }
        head = (head - sub + height) % height
        for (j in 0 until sub) {
            val o = (head + j) * width
            if (!ok) java.util.Arrays.fill(pix, o, o + width, if (row.tx) txColor else lut[0])
            else if (!hasPrev) for (x in 0 until width) pix[o + x] = lut[index(cur[x])]
            else {
                val f = j.toFloat() / sub    // la sotto-riga 0 è la riga vera, le altre scivolano verso la precedente
                for (x in 0 until width) pix[o + x] = lut[index(cur[x] * (1 - f) + prev[x] * f)]
            }
        }
        if (ok) { val t = prev; prev = cur; cur = t; hasPrev = true } else hasPrev = false
        filled = minOf(rows, filled + 1)
        pendingSub = minOf(height, pendingSub + sub)
    }

    private fun index(v: Float): Int = ((v - floor.toFloat()) * scale).toInt().coerceIn(0, WaterfallMath.LUT_SIZE - 1)

    /**
     * Sotto-righe cambiate dall'ultima chiamata come [inizio1, quante1, inizio2, quante2] (quante2 = 0 se un solo tratto);
     * null se non è cambiato nulla. Dopo un [reset]/[rebuild] è l'intera immagine.
     */
    fun takeDirty(): IntArray? {
        if (fullDirty || pendingSub >= height) { fullDirty = false; pendingSub = 0; return intArrayOf(0, height, 0, 0) }
        if (pendingSub == 0) return null
        val s = head; val c = pendingSub
        pendingSub = 0
        return if (s + c <= height) intArrayOf(s, c, 0, 0) else intArrayOf(s, height - s, 0, s + c - height)
    }
}
