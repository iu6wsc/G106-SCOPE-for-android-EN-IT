package it.g106.scope

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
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
import g106.core.TxProbe
import g106.core.WaterfallBuffer
import g106.core.WaterfallMath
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
        set(value) { field = value; wfDirty = true; invalidate() }
    var floor = Spectrum.DEFAULT_FLOOR
        set(value) { field = value; wfDirty = true; invalidate() }
    var ceiling = Spectrum.DEFAULT_CEILING
        set(value) { field = value; wfDirty = true; invalidate() }
    /** Morbidezza del waterfall: 0 Off, 1 Media, 2 Alta (filtro tra bin e nel tempo + interpolazione cubica). */
    var wfSmooth = 1
        set(value) { field = value.coerceIn(0, 2); wfDirty = true; invalidate() }
    /** Contrasto della tavolozza: 0 Normale (lineare), 1 Medio, 2 Alto (curva a S: rumore più scuro, segnali più accesi). */
    var wfContrast = 1
        set(value) { field = value.coerceIn(0, 2); wfDirty = true; invalidate() }
    /** Stato della trasmissione (sonda TX): se la radio in TX non manda spettro utile la curva viene attenuata e segnalata. */
    var txState: TxProbe.State = TxProbe.State.RX
        set(value) { if (field != value) { field = value; invalidate() } }
    var stepHz: () -> Int = { 100 }
    var onTune: ((Int) -> Unit)? = null
    var onHint: ((String?) -> Unit)? = null
    /** Testi nella lingua scelta (impostati da MainActivity): suggerimento di rilascio e «ora» / «N min fa» del riquadro spot. */
    var hintRelease = "rilascia per sintonizzare"
    var txtNow = "ora"
    var txtAgo = "%d min fa"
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

    private val txPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 11f * d; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }

    // waterfall: immagine ad anello (aggiornata solo con le righe nuove) e il Bitmap che la contiene
    private var wfBuf: WaterfallBuffer? = null
    private var wfBmp: Bitmap? = null
    private var wfHead: HistoryRow? = null
    private var wfDirty = true
    private var cursorX: Float? = null

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val left = 46 * d; val right = w - 8 * d; val axis = 16 * d
        val top = 6 * d; val total = h - top - 2 * axis - 6 * d
        spec.set(left, top, right, top + total * 0.36f)
        wf.set(left, spec.bottom + axis + 6 * d, right, h - axis)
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
        drawTxBadge(c)
        drawFlash(c)
    }

    private fun drawSpectrum(c: Canvas) {
        // in TX senza spettro utile la curva è solo l'ultimo quadro ricevuto: si attenua e c'è l'avviso (vedi drawTxBadge)
        val dim = txState == TxProbe.State.FROZEN
        linePaint.alpha = if (dim) 90 else 255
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
                fillPaint.alpha = if (dim) 50 else 185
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

    /**
     * Waterfall morbido. L'immagine vive in un [WaterfallBuffer] (dominio dei livelli: filtro, interpolazione cubica,
     * sotto-righe, tavolozza continua) e nel Bitmap si copiano solo le righe nuove; la GPU fa il resto della scalatura.
     */
    private fun drawWaterfall(c: Canvas, now: Double) {
        c.save(); c.clipRect(wf)
        c.drawRect(wf, panel)
        val h = model.history
        val rowPx = 2f * d
        val rows = (wf.height() / rowPx).toInt() + 3
        val w = if (wf.width() >= 1100f) 1536 else 1024          // almeno 2 colonne per bin dello schermo
        if (rows >= 4 && wf.width() > 2f) {
            var buf = wfBuf
            if (buf == null || buf.rows != rows || buf.width != w || wfDirty) {
                // sotto-righe per riga di storico: 3 sui telefoni, meno su schermi molto grandi (limite ~0,8 milioni di pixel)
                val sub = when { w * rows * 3 <= 800_000 -> 3; w * rows * 2 <= 800_000 -> 2; else -> 1 }
                if (buf == null || buf.rows != rows || buf.width != w || buf.sub != sub) {
                    buf = WaterfallBuffer(w, rows, sub)
                    wfBuf = buf
                    wfBmp = Bitmap.createBitmap(w, rows * sub, Bitmap.Config.ARGB_8888)
                }
                buf.configure(WaterfallMath.lut(palette, floor, ceiling, wfContrast), floor, ceiling, wfSmooth)
                buf.rebuild(h)
                wfHead = if (h.size > 0) h[0] else null
                wfDirty = false
            } else if (h.size > 0 && h[0] !== wfHead) {
                // righe nuove dall'ultimo disegno (di norma una): si aggiungono solo quelle
                val last = wfHead
                var k = -1
                if (last != null) for (r in 0 until minOf(h.size, 64)) if (h[r] === last) { k = r; break }
                if (k > 0) for (r in k - 1 downTo 0) buf.push(h[r]) else buf.rebuild(h)
                wfHead = h[0]
            } else if (h.size == 0 && wfHead != null) {
                buf.rebuild(h); wfHead = null
            }
            val bmp = wfBmp
            if (bmp != null) {
                buf.takeDirty()?.let { dd ->
                    for (i in 0..2 step 2) if (dd[i + 1] > 0) bmp.setPixels(buf.pix, dd[i] * buf.width, buf.width, 0, dd[i], buf.width, dd[i + 1])
                }
                val phase = model.waterfallPhase(now)
                val top = wf.top - (2 - 2 * phase).toFloat() * d
                val unit = rowPx / buf.sub                              // altezza di una sotto-riga sullo schermo
                val hA = (buf.height - buf.head) * unit                 // dalla riga più recente fino al fondo dell'anello...
                c.drawBitmap(bmp, Rect(0, buf.head, buf.width, buf.height), RectF(wf.left, top, wf.right, top + hA), bmpPaint)
                if (buf.head > 0)                                       // ...poi il resto (le più vecchie) dall'inizio
                    c.drawBitmap(bmp, Rect(0, 0, buf.width, buf.head), RectF(wf.left, top + hA, wf.right, top + hA + buf.head * unit), bmpPaint)
            }
        }
        c.restore()
    }

    /** Etichetta rossa "TX" sullo spettro; se in TX la radio non manda spettro utile lo dice (la curva è attenuata). */
    private fun drawTxBadge(c: Canvas) {
        if (txState == TxProbe.State.RX) return
        // in trasmissione solo la pillola rossa "TX", senza altri messaggi
        val text = "TX"
        val padX = 8 * d
        val tw = txPaint.measureText(text)
        val top = spec.top + 10 * d; val hgt = 18 * d
        flashRect.set(spec.right - 6 * d - tw - 2 * padX, top, spec.right - 6 * d, top + hgt)
        markBg.color = Color.argb(225, 190, 30, 40)
        c.drawRoundRect(flashRect, 9 * d, 9 * d, markBg)
        c.drawText(text, flashRect.centerX(), top + hgt - 5 * d, txPaint)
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
    private var lastLockAt = -10.0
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
        val detail = s.detail(System.currentTimeMillis() / 1000, txtNow, txtAgo)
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

    /**
     * Spot DX-Cluster su cui è sintonizzata la radio adesso (stessa tolleranza dell'aggancio col dito), oppure null.
     * Lo usa il Logbook per precompilare il QSO quando si trasmette su uno spot.
     */
    fun spotAtDial(): Spot? {
        if (spots.isEmpty()) return null
        val tol = if (wf.width() > 2f) radiusHz(wf) else 150
        return Spots.nearest(spots, model.shownFrequency, tol)
    }

    /**
     * Raggio largo del fallback in Hz. Solo con sensibilità "Preciso" ([PRECISE_MAX_DP], cioè il primo valore di
     * MainActivity.DX_RADIUS_DP): intorno doppio, per non lasciare la selezione vuota con la finestra troppo stretta.
     * Con "Normale" e "Largo" coincide col raggio normale (nessun fallback).
     */
    private fun looseRadiusHz(area: RectF): Int =
        if (spotRadiusDp <= PRECISE_MAX_DP) radiusHz(area) * 2 else radiusHz(area)

    /**
     * Frequenza del dito per l'aggancio agli spot: SEMPRE con la scala attuale (centro dell'ultimo frame, la stessa con cui
     * sono disegnate le tacche degli spot), anche se il tocco è su una riga vecchia del waterfall. Così l'aggancio segue
     * ciò che l'utente vede sotto il dito, anche dopo un cambio di sintonia.
     */
    private fun spotFrequency(area: RectF, x0: Float): Int? {
        val frame = model.lastFrame ?: return null
        val x = x0.coerceIn(area.left, area.right - 1f)
        return Spectrum.frequencyAtSpectrum(frame.center, (x - area.left).toDouble(), area.width().toDouble())
    }

    /** Spot a cui agganciarsi con il dito in [x0] (con isteresi e fallback: vedi [Spots.pick]). */
    private fun pickSpot(x0: Float, area: RectF): Spot? {
        val f = spotFrequency(area, x0) ?: return null
        return Spots.pick(spots, f, radiusHz(area), lockedSpot, looseRadiusHz(area))
    }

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
                val spot = if (area != null) pickSpot(e.x, area) else null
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
        val spot = if (area != null) pickSpot(x, area) else null
        if (spot != null && !Spots.same(spot, lockedSpot)) {
            val now = monotonic()
            flashSpot = spot; flashAt = now              // nominativo grande per ~1 s
            // una vibrazione per aggancio, ma non più di una ogni LOCK_MIN_GAP s (spot quasi sovrapposti: niente raffica)
            if (now - lastLockAt >= LOCK_MIN_GAP) { lastLockAt = now; onSpotLock?.invoke(spot) }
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
            spot != null -> "${spot.call} · ${tagText(spot)}$hintRelease"
            else -> "${Protocol.formatFrequency(f)} Hz · $hintRelease"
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
        const val LOCK_MIN_GAP = 0.12     // s tra due vibrazioni di aggancio
        const val PRECISE_MAX_DP = 6      // = MainActivity.DX_RADIUS_DP[0] ("Preciso")
    }
}
