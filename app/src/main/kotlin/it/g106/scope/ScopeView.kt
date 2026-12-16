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
import android.view.MotionEvent
import android.view.View
import g106.core.HistoryRow
import g106.core.Protocol
import g106.core.ScopeModel
import g106.core.Spectrum
import g106.core.monotonic

/**
 * Spettro (sopra) e waterfall (sotto). La matematica è tutta nel core ([Spectrum], [ScopeModel]);
 * qui c'è solo il disegno e il tocco -> frequenza.
 * Tocco/trascinamento = cursore con frequenza (comunicata in tempo reale con [onDrag]); rilascio = sintonizza
 * (snap al passo scelto): alla radio parte un solo comando, al rilascio.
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
    /** Frequenza (già agganciata al passo) sotto il dito durante il trascinamento; null quando finisce. Non invia comandi. */
    var onDrag: ((Int?) -> Unit)? = null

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
        cursorX?.let { x ->
            c.drawLine(x, spec.top, x, spec.bottom, cursorPaint)
            c.drawLine(x, wf.top, x, wf.bottom, cursorPaint)
        }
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

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragArea = areaAt(e.x, e.y)
                drag(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> drag(e.x, e.y)
            MotionEvent.ACTION_UP -> {
                val area = dragArea
                val f = area?.let { frequencyIn(it, e.x, e.y) }
                cursorX = null; onHint?.invoke(null); invalidate()
                // prima la sintonia (la frequenza in alto resta quella nuova), poi si chiude il trascinamento
                if (f != null) onTune?.invoke(Spectrum.snap(f.toDouble(), stepHz()))
                onDrag?.invoke(null)
                dragArea = null
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> { dragArea = null; cursorX = null; onHint?.invoke(null); onDrag?.invoke(null); invalidate() }
        }
        return true
    }

    /** Dito che scorre: sposta la linea e comunica la frequenza (agganciata al passo) senza inviare nulla alla radio. */
    private fun drag(x: Float, y: Float) {
        lastX = x; lastY = y
        val area = dragArea
        val f = area?.let { frequencyIn(it, x, y) }
        cursorX = if (f != null && area != null) x.coerceIn(area.left, area.right) else null
        onHint?.invoke(f?.let { "${Protocol.formatFrequency(Spectrum.snap(it.toDouble(), stepHz()))} Hz · rilascia per sintonizzare" })
        onDrag?.invoke(f?.let { Spectrum.snap(it.toDouble(), stepHz()) })
        invalidate()
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
