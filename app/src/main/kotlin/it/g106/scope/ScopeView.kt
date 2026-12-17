package it.g106.scope

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import g106.core.HistoryRow
import g106.core.Protocol
import g106.core.ScopeModel
import g106.core.Spectrum
import g106.core.Spot
import g106.core.SpotTag
import g106.core.Spots
import g106.core.monotonic

/**
 * Spettro (sopra) e waterfall (sotto). La matematica è tutta nel core ([Spectrum], [ScopeModel], [Spots]);
 * qui c'è solo il disegno e il tocco -> frequenza.
 * Tocco/trascinamento = cursore con frequenza (comunicata in tempo reale con [onDrag]); rilascio = sintonizza
 * (snap al passo scelto): alla radio parte un solo comando, al rilascio.
 *
 * DX-Cluster: se [spots] non è vuoto, sul waterfall compaiono i nominativi degli spot (e un triangolino sullo spettro).
 * Trascinando il dito vicino a uno spot la frequenza si "aggancia" alla sua (vibrazione tramite [onSpotLock]) e il
 * nominativo compare in grande sullo spettro per circa 1 secondo, poi svanisce. Rilasciando si sintonizza esattamente lo spot.
 */
class ScopeView(context: Context, private val model: ScopeModel) : View(context) {
    var palette = "RAINBOW"
        set(value) { field = value; invalidate() }
    var floor = Spectrum.DEFAULT_FLOOR
        set(value) { field = value; invalidate() }
    var ceiling = Spectrum.DEFAULT_CEILING
        set(value) { field = value; invalidate() }
    var stepHz: () -> Int = { 100 }
    var onTune: ((Int) -> Unit)? = null
    var onHint: ((String?) -> Unit)? = null
    /** Frequenza (già agganciata al passo o allo spot) sotto il dito durante il trascinamento; null quando finisce. Non invia comandi. */
    var onDrag: ((Int?) -> Unit)? = null

    /** Spot DX-Cluster già filtrati per tipo ed età (lista vuota = funzione spenta). */
    var spots: List<Spot> = emptyList()
        set(value) { field = value; invalidate() }
    /** Raggio d'aggancio in dp sullo schermo (convertito in Hz dallo zoom attuale, mai sotto ±150 Hz). */
    var spotRadiusDp = 10
    /** Chiamata una sola volta quando il dito si aggancia a un nuovo spot (la UI fa vibrare il telefono). */
    var onSpotLock: ((Spot) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val spec = RectF()
    private val wf = RectF()
    private val bg = Color.rgb(8, 17, 30)
    private val panel = Paint().apply { color = Color.rgb(5, 12, 22) }
    private val gridPaint = Paint().apply { color = Color.argb(60, 160, 190, 230); strokeWidth = 1f; style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(140, 160, 190); textSize = 10 * d }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 1.6f * d; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; alpha = 185 }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val cursorPaint = Paint().apply { color = Color.rgb(25, 211, 243); strokeWidth = 1.2f * d; pathEffect = DashPathEffect(floatArrayOf(6f * d, 5f * d), 0f) }
    private val centerPaint = Paint().apply { color = Color.argb(110, 255, 176, 32); strokeWidth = 1f * d }
    private val path = Path()
    private val gradIdx = intArrayOf(255, 219, 182, 146, 109, 73, 36, 0)
    private val gradPos = FloatArray(gradIdx.size) { it / (gradIdx.size - 1f) }

    // pennelli degli spot
    private val markText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9.5f * d; typeface = Typeface.DEFAULT_BOLD }
    private val markBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val markLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f * d; style = Paint.Style.STROKE }
    private val markTri = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tri = Path()
    private val bigStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeWidth = 5f * d }
    private val bigFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; style = Paint.Style.FILL }
    private val flashBack = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val flashRect = RectF()

    // cache della tabella colori e del bitmap del waterfall
    private var table: IntArray? = null
    private var tableKey: Triple<String, Double, Double>? = null
    private var bmp: Bitmap? = null
    private var bmpHead: HistoryRow? = null
    private var bmpRows = 0
    private var bmpKey: Triple<String, Double, Double>? = null
    private var cursorX: Float? = null

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val left = 46 * d; val right = w - 8 * d; val axis = 16 * d
        val top = 6 * d; val total = h - top - 2 * axis - 6 * d
        spec.set(left, top, right, top + total * 0.36f)
        wf.set(left, spec.bottom + axis + 6 * d, right, h - axis)
    }

    private fun colors(): IntArray {
        val key = Triple(palette, floor, ceiling)
        if (key != tableKey || table == null) { table = Spectrum.argbTable(palette, floor, ceiling); tableKey = key }
        return table!!
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(bg)
        drawSpectrum(c)
        drawWaterfall(c, monotonic())
        drawAxes(c)
        drawSpots(c)
        cursorX?.let { x ->
            c.drawLine(x, spec.top, x, spec.bottom, cursorPaint)
            c.drawLine(x, wf.top, x, wf.bottom, cursorPaint)
        }
        drawFlash(c)
    }

    private fun drawSpectrum(c: Canvas) {
        c.save(); c.clipRect(spec)
        c.drawRect(spec, panel)
        for ((pos, _) in Spectrum.levelLabels(floor, ceiling)) {
            val y = spec.top + pos.toFloat() * spec.height()
            c.drawLine(spec.left, y, spec.right, y, gridPaint)
        }
        val levels = model.smoothLevels
        if (levels != null && spec.width() > 2 && spec.height() > 2) {
            val pts = Spectrum.spectrumPoints(levels, spec.width().toInt(), spec.height().toInt(), floor, ceiling)
            if (pts.isNotEmpty()) {
                val peak = pts.minOf { it[1] }.toFloat()
                path.reset()
                path.moveTo(spec.left, spec.bottom)
                for (p in pts) path.lineTo(spec.left + p[0].toFloat(), spec.top + p[1].toFloat())
                path.lineTo(spec.right, spec.bottom)
                val full = Spectrum.argbTable(palette, -128.0, -0.5)
                fillPaint.shader = LinearGradient(0f, spec.top + peak, 0f, spec.bottom,
                    IntArray(gradIdx.size) { full[gradIdx[it]] }, gradPos, Shader.TileMode.CLAMP)
                c.drawPath(path, fillPaint)
                path.reset()
                for ((i, p) in pts.withIndex()) {
                    val x = spec.left + p[0].toFloat(); val y = spec.top + p[1].toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                c.drawPath(path, linePaint)
            }
        }
        val mid = (spec.left + spec.right) / 2
        c.drawLine(mid, spec.top, mid, spec.bottom, centerPaint)
        c.restore()
    }

    private fun drawWaterfall(c: Canvas, now: Double) {
        c.save(); c.clipRect(wf)
        c.drawRect(wf, panel)
        val h = model.history
        val rowPx = 2f * d
        val count = minOf(h.size, (wf.height() / rowPx).toInt() + 3)
        if (count > 0) {
            val head = h[0]
            val key = Triple(palette, floor, ceiling)
            if (bmp == null || bmpRows != count || head !== bmpHead || key != bmpKey) {
                val t = colors()
                val b = if (bmp?.height == count) bmp!! else Bitmap.createBitmap(Spectrum.POINTS, count, Bitmap.Config.ARGB_8888)
                val pix = IntArray(Spectrum.POINTS * count)
                for (r in 0 until count) {
                    val lv = h[r].levels
                    val o = r * Spectrum.POINTS
                    for (x in 0 until Spectrum.POINTS) pix[o + x] = t[lv[x].toInt() and 0xFF]
                }
                b.setPixels(pix, 0, Spectrum.POINTS, 0, 0, Spectrum.POINTS, count)
                bmp = b; bmpRows = count; bmpHead = head; bmpKey = key
            }
            val phase = model.waterfallPhase(now)
            val top = wf.top - (2 - 2 * phase).toFloat() * d
            c.drawBitmap(bmp!!, null, RectF(wf.left, top, wf.right, top + count * rowPx), bmpPaint)
        }
        c.restore()
    }

    private fun drawAxes(c: Canvas) {
        val center = model.lastFrame?.center ?: model.frequency
        val labels = Spectrum.axisLabels(center)
        textPaint.textAlign = Paint.Align.CENTER
        for ((area, y) in listOf(spec to spec.bottom + 12 * d, wf to wf.bottom + 12 * d)) {
            for ((pos, text) in labels) {
                val x = area.left + pos.toFloat() * area.width()
                val shifted = when { pos <= 0.0 -> x + 16 * d; pos >= 1.0 -> x - 16 * d; else -> x }
                c.drawText(text, shifted, y, textPaint)
            }
        }
        textPaint.textAlign = Paint.Align.RIGHT
        for ((pos, text) in Spectrum.levelLabels(floor, ceiling)) {
            c.drawText(text, spec.left - 5 * d, spec.top + pos.toFloat() * spec.height() + 4 * d, textPaint)
        }
        c.drawText("MHz", spec.left - 5 * d, spec.bottom + 12 * d, textPaint)
    }

    // ------------------------------------------------------------------ spot DX-Cluster
    private class Mark(val spot: Spot, val x: Float, val lane: Int, val left: Float, val width: Float)

    private var marks: List<Mark> = emptyList()
    private var marksSpots: List<Spot>? = null
    private var marksCenter = 0
    private var marksWidth = 0f

    private var lockedSpot: Spot? = null
    private var flashSpot: Spot? = null
    private var flashAt = 0.0

    private fun spotColor(tags: Int) = when (SpotTag.primary(tags)) {
        SpotTag.POTA -> Color.rgb(80, 210, 130)
        SpotTag.SOTA -> Color.rgb(255, 150, 60)
        SpotTag.WWFF -> Color.rgb(60, 200, 190)
        SpotTag.IOTA -> Color.rgb(190, 140, 255)
        else -> Color.rgb(170, 190, 225)
    }

    private fun xOf(freq: Int, center: Int, area: RectF): Float =
        area.left + (freq - (center - Spectrum.SPAN_HZ / 2)).toFloat() / Spectrum.SPAN_HZ * area.width()

    /** Posizione e riga (altezza) di ogni etichetta: i più recenti hanno la precedenza, se non c'è posto resta solo la tacca. */
    private fun layoutMarks(center: Int) {
        val lo = center - Spectrum.SPAN_HZ / 2; val hi = center + Spectrum.SPAN_HZ / 2
        val lanes = when { wf.height() < 90 * d -> 1; wf.height() < 170 * d -> 2; else -> 3 }
        val placed = Array(lanes) { ArrayList<FloatArray>() }
        val out = ArrayList<Mark>()
        val inWindow = spots.filter { it.freqHz in lo..hi }.sortedByDescending { it.timeSec }.take(80)
        for (s in inWindow) {
            val x = xOf(s.freqHz, center, wf)
            val w = markText.measureText(s.call) + 8 * d
            val left = if (w >= wf.width()) wf.left else (x - w / 2).coerceIn(wf.left, wf.right - w)
            var lane = -1
            for (l in 0 until lanes) {
                if (placed[l].none { left < it[1] + 3 * d && left + w > it[0] - 3 * d }) { lane = l; placed[l].add(floatArrayOf(left, left + w)); break }
            }
            out.add(Mark(s, x, lane, left, w))
        }
        marks = out; marksSpots = spots; marksCenter = center; marksWidth = wf.width()
    }

    private fun drawSpots(c: Canvas) {
        if (spots.isEmpty()) return
        val center = model.lastFrame?.center ?: return
        if (marksSpots !== spots || marksCenter != center || marksWidth != wf.width()) layoutMarks(center)
        val labelH = 14 * d; val gap = 2 * d

        // spettro: triangolino in alto per ogni spot
        c.save(); c.clipRect(spec)
        for (m in marks) {
            markTri.color = spotColor(m.spot.tags)
            tri.reset()
            tri.moveTo(m.x - 4 * d, spec.top); tri.lineTo(m.x + 4 * d, spec.top); tri.lineTo(m.x, spec.top + 7 * d); tri.close()
            c.drawPath(tri, markTri)
        }
        c.restore()

        // waterfall: tacca + etichetta con il nominativo
        c.save(); c.clipRect(wf)
        for (m in marks) {
            val col = spotColor(m.spot.tags)
            val locked = Spots.same(m.spot, lockedSpot)
            markLine.color = Color.argb(if (locked) 255 else 170, Color.red(col), Color.green(col), Color.blue(col))
            if (m.lane < 0) { c.drawLine(m.x, wf.top, m.x, wf.top + 6 * d, markLine); continue }
            val top = wf.top + 2 * d + m.lane * (labelH + gap)
            c.drawLine(m.x, wf.top, m.x, top, markLine)
            markBg.color = if (locked) col else Color.argb(190, 5, 12, 22)
            flashRect.set(m.left, top, m.left + m.width, top + labelH)
            c.drawRoundRect(flashRect, 4 * d, 4 * d, markBg)
            markText.color = if (locked) Color.rgb(20, 20, 20) else col
            markText.textAlign = Paint.Align.CENTER
            c.drawText(m.spot.call, m.left + m.width / 2, top + labelH - 3.5f * d, markText)
        }
        c.restore()
    }

    /** Nominativo grande al centro dello spettro: pieno per [FLASH_HOLD] s, poi svanisce in [FLASH_FADE] s. */
    private fun drawFlash(c: Canvas) {
        val s = flashSpot ?: return
        val age = monotonic() - flashAt
        val a = when {
            age < FLASH_HOLD -> 1.0
            age < FLASH_HOLD + FLASH_FADE -> 1.0 - (age - FLASH_HOLD) / FLASH_FADE
            else -> { flashSpot = null; return }
        }
        val col = spotColor(s.tags)
        var size = minOf(36 * d, spec.height() * 0.42f).coerceAtLeast(16 * d)
        bigFill.textSize = size
        val maxW = spec.width() * 0.86f
        val w0 = bigFill.measureText(s.call)
        if (w0 > maxW) { size *= maxW / w0; bigFill.textSize = size }
        bigStroke.textSize = size
        val detail = s.detail(System.currentTimeMillis() / 1000)
        val dSize = (size * 0.4f).coerceIn(10 * d, 14 * d)
        markText.textSize = dSize
        val dw = markText.measureText(detail)
        val boxW = maxOf(bigFill.measureText(s.call), minOf(dw, maxW)) + 20 * d
        val boxH = size + dSize + 18 * d
        val cx = (spec.left + spec.right) / 2; val cy = spec.centerY()
        flashRect.set(cx - boxW / 2, cy - boxH / 2, cx + boxW / 2, cy + boxH / 2)
        flashBack.color = Color.argb((170 * a).toInt(), 5, 12, 22)
        c.drawRoundRect(flashRect, 12 * d, 12 * d, flashBack)
        bigFill.textAlign = Paint.Align.CENTER; bigStroke.textAlign = Paint.Align.CENTER
        val base = flashRect.top + 8 * d + size * 0.85f
        bigStroke.color = Color.argb((200 * a).toInt(), 0, 0, 0)
        c.drawText(s.call, cx, base, bigStroke)
        bigFill.color = Color.argb((255 * a).toInt(), 255, 255, 255)
        c.drawText(s.call, cx, base, bigFill)
        markText.color = Color.argb((255 * a).toInt(), Color.red(col), Color.green(col), Color.blue(col))
        markText.textAlign = Paint.Align.CENTER
        // la riga di dettaglio si accorcia se non entra
        val shown = if (dw > maxW) { markText.textSize = dSize * maxW / dw; detail } else detail
        c.drawText(shown, cx, flashRect.bottom - 8 * d, markText)
        markText.textSize = 9.5f * d
        postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------------ tocco
    // area (spettro o waterfall) in cui è iniziato il tocco: il trascinamento resta agganciato a quella,
    // anche se il dito esce dai bordi (le coordinate vengono limitate all'area)
    private var dragArea: RectF? = null
    private var lastX = 0f
    private var lastY = 0f

    private fun areaAt(x: Float, y: Float): RectF? = when {
        spec.contains(x, y) -> spec
        wf.contains(x, y) -> wf
        else -> null
    }

    /** Frequenza sotto il punto limitato all'area [area], oppure null senza dati. */
    private fun frequencyIn(area: RectF, x0: Float, y0: Float): Int? {
        val frame = model.lastFrame ?: return null
        val x = x0.coerceIn(area.left, area.right - 1f)
        val y = y0.coerceIn(area.top, area.bottom - 1f)
        return if (area === spec) Spectrum.frequencyAtSpectrum(frame.center, (x - area.left).toDouble(), area.width().toDouble())
        else model.history.frequencyAt((x - wf.left).toDouble(), ((y - wf.top) / d).toDouble(),
            wf.width().toDouble(), model.waterfallPhase(monotonic()))
    }

    /** Raggio d'aggancio in Hz: [spotRadiusDp] sullo schermo (il dito non è preciso), mai meno di ±150 Hz. */
    private fun radiusHz(area: RectF): Int =
        maxOf(150, (spotRadiusDp * d * Spectrum.SPAN_HZ / area.width().coerceAtLeast(1f)).toInt())

    /** Spot a cui agganciarsi con il dito a [raw] Hz (con isteresi: vedi [Spots.pick]). */
    private fun pickSpot(raw: Int, area: RectF): Spot? = Spots.pick(spots, raw, radiusHz(area), lockedSpot)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragArea = areaAt(e.x, e.y)
                lockedSpot = null
                drag(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> drag(e.x, e.y)
            MotionEvent.ACTION_UP -> {
                val area = dragArea
                val raw = area?.let { frequencyIn(it, e.x, e.y) }
                val spot = if (raw != null && area != null) pickSpot(raw, area) else null
                // uno spot agganciato si sintonizza esattamente (senza arrotondare al passo)
                val target = spot?.freqHz ?: raw?.let { Spectrum.snap(it.toDouble(), stepHz()) }
                cursorX = null; onHint?.invoke(null); invalidate()
                // prima la sintonia (la frequenza in alto resta quella nuova), poi si chiude il trascinamento
                if (target != null) onTune?.invoke(target)
                onDrag?.invoke(null)
                dragArea = null; lockedSpot = null
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> { dragArea = null; lockedSpot = null; cursorX = null; onHint?.invoke(null); onDrag?.invoke(null); invalidate() }
        }
        return true
    }

    /** Dito che scorre: sposta la linea e comunica la frequenza (agganciata al passo o a uno spot) senza inviare nulla alla radio. */
    private fun drag(x: Float, y: Float) {
        lastX = x; lastY = y
        val area = dragArea
        val raw = area?.let { frequencyIn(it, x, y) }
        val spot = if (raw != null && area != null) pickSpot(raw, area) else null
        if (spot != null && !Spots.same(spot, lockedSpot)) {
            flashSpot = spot; flashAt = monotonic()      // nominativo grande per ~1 s
            onSpotLock?.invoke(spot)                      // una sola vibrazione per aggancio
        }
        lockedSpot = spot
        val f = spot?.freqHz ?: raw?.let { Spectrum.snap(it.toDouble(), stepHz()) }
        val center = model.lastFrame?.center
        cursorX = when {
            f == null || area == null -> null
            spot != null && center != null -> xOf(spot.freqHz, center, area).coerceIn(area.left, area.right)
            else -> x.coerceIn(area.left, area.right)
        }
        onHint?.invoke(when {
            f == null -> null
            spot != null -> "${spot.call} · ${tagText(spot)}· rilascia per sintonizzare"
            else -> "${Protocol.formatFrequency(f)} Hz · rilascia per sintonizzare"
        })
        onDrag?.invoke(f)
        invalidate()
    }

    private fun tagText(s: Spot): String {
        val t = SpotTag.primary(s.tags)
        return if (t == 0) "" else SpotTag.label(t) + (if (s.ref.isNotEmpty()) " ${s.ref}" else "") + " · "
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private companion object {
        const val FLASH_HOLD = 1.0
        const val FLASH_FADE = 0.6
    }
}
