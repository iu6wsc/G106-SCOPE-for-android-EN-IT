package it.g106.scope

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/**
 * Tema e componenti grafici condivisi da schermata principale, menu, Controlli, FT8 e dialoghi,
 * così tutto ha lo stesso aspetto (colori, angoli, dimensioni minime di tocco).
 * Nessuna logica di radio o di protocollo: solo viste.
 */
class UiKit(val a: Activity) {
    // ---- colori
    val bg = Color.rgb(8, 17, 30)
    val card = Color.rgb(13, 26, 44)
    val panel = Color.rgb(20, 36, 60)
    val panelHi = Color.rgb(34, 58, 94)
    /** Sfondo delle righe di regolazione dentro i dialoghi (tra scheda e pulsanti). */
    val rowBg = Color.rgb(16, 30, 50)
    val text = Color.rgb(228, 235, 245)
    val dim = Color.rgb(140, 160, 190)
    val amber = Color.rgb(255, 176, 32)
    val cyan = Color.rgb(25, 211, 243)
    val green = Color.rgb(22, 84, 52)
    val red = Color.rgb(122, 32, 38)
    val okColor = Color.rgb(80, 210, 130)
    val errColor = Color.rgb(255, 100, 100)
    val dark = Color.rgb(20, 20, 20)

    /** Testo del pulsante «Annulla» dei dialoghi di scelta (impostato da MainActivity nella lingua corrente). */
    var cancelText = "Annulla"

    // ---- misure
    private val dp get() = a.resources.displayMetrics.density
    fun px(v: Int) = (v * dp).toInt()
    val screenW get() = a.resources.displayMetrics.widthPixels
    val screenH get() = a.resources.displayMetrics.heightPixels
    val landscape get() = a.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val tablet get() = a.resources.configuration.smallestScreenWidthDp >= 600
    /** Schermo basso (telefono in orizzontale): si riducono spazi e altezze. */
    val compact get() = landscape && a.resources.configuration.screenHeightDp < 420
    private val k get() = if (tablet) 1.25f else 1f
    /** dp scalati per i tablet. */
    fun h(v: Int) = px((v * k).toInt())

    val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    fun lp(w: Int, hh: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        LinearLayout.LayoutParams(w, hh, weight).apply { setMargins(l, t, r, b) }

    fun <T : View> T.free(): T { (parent as? ViewGroup)?.removeView(this); return this }

    // ---- sfondi
    fun rounded(fill: Int, radiusDp: Int = 12, stroke: Int = 0): Drawable =
        GradientDrawable().apply {
            setColor(fill); cornerRadius = px(radiusDp).toFloat()
            if (stroke != 0) setStroke(px(1), stroke)
        }

    /** Sfondo arrotondato con effetto ripple al tocco. */
    fun shape(fill: Int, radiusDp: Int = 12): Drawable {
        fun g(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = px(radiusDp).toFloat() }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(90, 255, 255, 255)), g(fill), g(Color.WHITE))
    }

    // ---- componenti
    fun pill(label: String, fill: Int = panel, color: Int = text, sizeSp: Float = 16f) = Button(a).apply {
        this.text = label; setAllCaps(false); textSize = sizeSp; setTextColor(color); typeface = Typeface.DEFAULT_BOLD
        background = shape(fill); stateListAnimator = null
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(px(8), 0, px(8), 0)
    }

    fun label(t: String, sizeSp: Float = 14f, color: Int = text, bold: Boolean = false) = TextView(a).apply {
        text = t; textSize = sizeSp; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun setOn(v: View, on: Boolean) { v.isEnabled = on; v.alpha = if (on) 1f else 0.4f }

    /** Pulsante grande a due righe (titolo + descrizione), usato nella schermata FT8. */
    fun bigButton(title: String, sub: String, fill: Int, onClick: () -> Unit): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
        background = shape(fill, 16); isClickable = true
        setPadding(px(18), px(14), px(18), px(14))
        addView(label(title, 22f, Color.WHITE, true))
        addView(label(sub, 13f, Color.rgb(205, 218, 236)).apply { setPadding(0, px(3), 0, 0) })
        setOnClickListener { onClick() }
    }

    /** Selettore a segmenti (OFF/ON, AGC…). Ritorna la vista e la funzione che evidenzia la voce corrente. */
    fun segmented(names: List<String>, onPick: (Int) -> Unit): Pair<LinearLayout, (Int) -> Unit> {
        val chips = names.mapIndexed { i, n ->
            pill(n, panel, text, 13f).apply { setOnClickListener { onPick(i) } }
        }
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((i, c) in chips.withIndex()) addView(c, lp(0, h(48), 1f, r = if (i == chips.size - 1) 0 else px(6)))
        }
        val select = { sel: Int ->
            for ((i, c) in chips.withIndex()) {
                val on = i == sel
                c.background = shape(if (on) amber else panel); c.setTextColor(if (on) dark else text)
            }
        }
        return row to select
    }

    // ---- ripetizione a pressione lunga
    private val handler = Handler(Looper.getMainLooper())
    private val repeats = ArrayList<Runnable>()

    /**
     * Un tocco = un'azione; tenendo premuto si ripete. [accelerate]: dopo qualche ripetizione va più veloce
     * (utile per i valori dei controlli); per la sintonia resta lento per non stressare la radio.
     */
    fun holdRepeat(b: View, accelerate: Boolean, allowed: () -> Boolean = { true }, action: () -> Unit) {
        val rep = object : Runnable {
            var n = 0
            override fun run() {
                if (!allowed()) return
                action(); n++
                handler.postDelayed(this, if (accelerate && n > 8) 70L else if (accelerate && n > 3) 110L else 150L)
            }
        }
        if (repeats.size > 300) repeats.removeAt(0)   // le righe dei dialoghi si ricreano a ogni scheda
        repeats.add(rep)
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; rep.n = 0; action(); handler.postDelayed(rep, 450) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; handler.removeCallbacks(rep) }
            }
            true
        }
    }

    fun cancelRepeats() { for (r in repeats) handler.removeCallbacks(r) }

    // ---- menu a scomparsa
    class MenuEntry(val title: String, val sub: String, val enabled: Boolean = true, val action: () -> Unit)

    // Menu aperto in questo momento (serve per ricalcolarlo quando cambiano orientamento o dimensioni della finestra)
    private var menuPw: PopupWindow? = null
    private var menuAnchor: View? = null
    private var menuEntries: List<MenuEntry> = emptyList()
    private var menuRootWatch: Pair<View, View.OnLayoutChangeListener>? = null

    fun popupMenu(anchor: View, entries: List<MenuEntry>) {
        menuAnchor = anchor
        menuEntries = entries
        showMenuPopup()
    }

    /**
     * Costruisce e mostra il menu con misure calcolate ADESSO: larghezza e altezza massima dipendono dall'area realmente
     * visibile della finestra (senza barre di sistema, tastiera e ritagli) e dalla posizione del pulsante, non dall'altezza
     * dello schermo. Se le voci non ci stanno il menu scorre, e finisce sempre dentro lo schermo.
     */
    private fun showMenuPopup() {
        val anchor = menuAnchor ?: return
        val entries = menuEntries
        menuPw?.let { it.setOnDismissListener(null); it.dismiss() }
        menuPw = null

        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(card, 16, panelHi); setPadding(px(6), px(6), px(6), px(6))
        }
        var pw: PopupWindow? = null
        for (e in entries) {
            val item = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                background = shape(card, 12); isClickable = true
                setPadding(px(16), px(8), px(16), px(8))
                addView(label(e.title, 17f, text, true))
                addView(label(e.sub, 12f, dim))
                alpha = if (e.enabled) 1f else 0.4f
                setOnClickListener { if (e.enabled) { pw?.dismiss(); e.action() } }
            }
            col.addView(item, lp(MATCH, h(58)))
        }

        val area = usableFrame(anchor)                             // finestra reale ∩ area visibile − barre/cutout
        val pos = IntArray(2)
        anchor.getLocationOnScreen(pos)
        val margin = px(8); val gap = px(6)
        val w = minOf(h(280), area.width() - 2 * margin)
        val anchorBottom = pos[1] + anchor.height
        val below = area.bottom - (anchorBottom + gap) - margin
        val above = (pos[1] - gap) - area.top - margin
        val contentH = entries.size * h(58) + px(12)
        // sotto il pulsante se ci sta (o se sopra c'è meno posto), altrimenti sopra: succede con le finestre piccole dei foldable
        val up = below < minOf(contentH, px(220)) && above > below
        val room = maxOf(if (up) above else below, minOf(px(160), area.height() - 2 * margin))
        val tall = contentH > room                                 // con molte voci su schermi bassi il menu scorre
        val popH = if (tall) room else contentH
        val content: View = if (tall) ScrollView(a).apply { isVerticalScrollBarEnabled = true; addView(col) } else col
        pw = PopupWindow(content, w, if (tall) room else WRAP, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)); isOutsideTouchable = true; elevation = px(12).toFloat()
        }
        pw.setOnDismissListener {
            if (menuPw === pw) {
                menuPw = null; menuAnchor = null
                menuRootWatch?.let { (v, l) -> v.removeOnLayoutChangeListener(l) }; menuRootWatch = null
            }
        }
        menuPw = pw
        // allineato al bordo destro del pulsante, ma sempre dentro l'area utile (niente sotto cutout, cerniera o bordo)
        val anchorRight = pos[0] + anchor.width
        val hi = area.right - margin - anchorRight
        val lo = minOf(area.left + margin + w - anchorRight, hi)
        val xoff = 0.coerceIn(lo, hi)
        val yoff = if (up) -(anchor.height + gap + popH) else gap
        pw.showAsDropDown(anchor, xoff, yoff, Gravity.END)
        watchWindow(anchor)
    }

    /**
     * Area realmente utilizzabile dal popup, in coordinate schermo: la finestra VERA dell'app (su un foldable può essere
     * più piccola dello schermo: metà schermo, multi-finestra), tolti inset di barre di sistema e cutout (fotocamera,
     * cerniera), e intersecata con l'area visibile (tastiera compresa).
     */
    private fun usableFrame(anchor: View): Rect {
        val vis = Rect()
        anchor.getWindowVisibleDisplayFrame(vis)
        val root = anchor.rootView
        val rl = IntArray(2)
        root.getLocationOnScreen(rl)
        val r = Rect(rl[0], rl[1], rl[0] + root.width, rl[1] + root.height)
        var l = 0; var tp = 0; var rt = 0; var bt = 0
        val ins = anchor.rootWindowInsets
        if (ins != null) {
            var done = false
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    val i = ins.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    l = i.left; tp = i.top; rt = i.right; bt = i.bottom; done = true
                } catch (_: Exception) {}
            }
            if (!done) {
                @Suppress("DEPRECATION") run {
                    l = ins.systemWindowInsetLeft; tp = ins.systemWindowInsetTop
                    rt = ins.systemWindowInsetRight; bt = ins.systemWindowInsetBottom
                }
                if (Build.VERSION.SDK_INT >= 28) ins.displayCutout?.let {
                    l = maxOf(l, it.safeInsetLeft); tp = maxOf(tp, it.safeInsetTop)
                    rt = maxOf(rt, it.safeInsetRight); bt = maxOf(bt, it.safeInsetBottom)
                }
            }
        }
        val out = Rect(maxOf(r.left + l, vis.left), maxOf(r.top + tp, vis.top), minOf(r.right - rt, vis.right), minOf(r.bottom - bt, vis.bottom))
        // finestra o inset incoerenti (valori vuoti/negativi): si ripiega sull'area visibile
        return if (out.width() < px(120) || out.height() < px(120)) vis else out
    }

    /** Se mentre il menu è aperto la finestra cambia misura (piega del foldable, multi-finestra, tastiera) il menu si ricalcola. */
    private fun watchWindow(anchor: View) {
        val root = anchor.rootView
        menuRootWatch?.let { (v, l) -> v.removeOnLayoutChangeListener(l) }
        val w0 = root.width; val h0 = root.height
        val l = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, left: Int, top: Int, right: Int, bottom: Int,
                                        oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int) {
                if (menuPw != null && (right - left != w0 || bottom - top != h0)) {
                    v.removeOnLayoutChangeListener(this)
                    menuRootWatch = null
                    v.post { relayoutPopup() }
                }
            }
        }
        root.addOnLayoutChangeListener(l)
        menuRootWatch = root to l
    }

    /**
     * Da chiamare quando la finestra cambia (rotazione, multi-finestra): se il menu è aperto lo chiude subito e lo riapre
     * appena la nuova disposizione è pronta, con altezza, larghezza e posizione ricalcolate per il nuovo spazio.
     */
    fun relayoutPopup() {
        val pw = menuPw ?: return
        val anchor = menuAnchor ?: return
        pw.setOnDismissListener(null)
        try { pw.dismiss() } catch (_: Exception) {}
        menuPw = null
        menuRootWatch?.let { (v, l) -> v.removeOnLayoutChangeListener(l) }; menuRootWatch = null
        var done = false
        val reopen = Runnable {
            if (done) return@Runnable
            done = true
            // un fotogramma dopo: la finestra ha già le misure del nuovo orientamento
            anchor.post { if (menuAnchor === anchor && anchor.isAttachedToWindow && menuPw == null) showMenuPopup() }
        }
        anchor.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                try { anchor.viewTreeObserver.removeOnGlobalLayoutListener(this) } catch (_: Exception) {}
                reopen.run()
            }
        })
        handler.postDelayed(reopen, 400)                            // se nessun nuovo layout arriva, si riapre comunque
    }

    // ---- dialoghi "card"
    enum class Kind { INFO, OK, WARN, ERROR }

    /**
     * Dialogo a scheda con lo stesso stile della schermata principale: titolo, contenuto scorrevole e
     * pulsanti grandi in basso. [tall]: occupa quasi tutta l'altezza (liste lunghe); altrimenti si adatta al contenuto.
     */
    inner class Card(title: String, subtitle: String? = null, private val tall: Boolean = false, titleColor: Int = text) {
        val dialog = Dialog(a)
        val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        /** Zona fissa sopra il contenuto scorrevole (es. le schede di "Controlli radio"). */
        val header = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val scroll: ScrollView = if (tall) ScrollView(a) else CappedScroll(a) { (screenH * 0.9f).toInt() - px(if (compact) 110 else 170) }
        private val footer = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        private val root = LinearLayout(a)
        private val titleView = label(title, if (compact) 18f else 21f, titleColor, true)
        private val subView: TextView? = subtitle?.let { label(it, 13f, dim) }
        private var buttons = 0

        init {
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            root.apply {
                orientation = LinearLayout.VERTICAL; background = rounded(card, 20, panelHi)
                if (compact) setPadding(px(14), px(10), px(14), px(8)) else setPadding(px(18), px(16), px(18), px(14))
            }
            root.addView(titleView)
            if (subView != null) { subView.visibility = if (compact) View.GONE else View.VISIBLE; root.addView(subView) }
            root.addView(header, lp(MATCH, WRAP))
            scroll.addView(body)
            root.addView(scroll, if (tall) lp(MATCH, 0, 1f, t = px(10)) else lp(MATCH, WRAP, t = px(10)))
            root.addView(footer, lp(MATCH, WRAP, t = px(if (compact) 8 else 12)))
            dialog.setContentView(root)
            dialog.window?.let { w ->
                w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            applySize()
        }

        /** Larghezza e altezza della finestra dal display ATTUALE (si richiama quando l'orientamento cambia a dialogo aperto). */
        private fun applySize() {
            dialog.window?.setLayout(minOf((screenW * 0.94f).toInt(), h(540)), if (tall) (screenH * 0.92f).toInt() else WRAP)
        }

        /**
         * Il dialogo è aperto e lo schermo cambia (rotazione, foldable, multi-finestra): misure e spaziature si ricalcolano
         * per il nuovo schermo, così la scheda non resta con la larghezza o l'altezza del vecchio orientamento.
         */
        fun relayout() {
            if (compact) root.setPadding(px(14), px(10), px(14), px(8)) else root.setPadding(px(18), px(16), px(18), px(14))
            titleView.textSize = if (compact) 18f else 21f
            subView?.visibility = if (compact) View.GONE else View.VISIBLE
            (footer.layoutParams as? LinearLayout.LayoutParams)?.topMargin = px(if (compact) 8 else 12)
            for (i in 0 until footer.childCount) footer.getChildAt(i).layoutParams?.height = h(if (compact) 44 else 52)
            applySize()
            scroll.requestLayout(); root.requestLayout()
        }

        fun add(v: View, params: LinearLayout.LayoutParams = lp(MATCH, WRAP)): Card { body.addView(v, params); return this }

        /** Pulsante in basso; per impostazione chiude il dialogo. */
        fun button(label: String, fill: Int = panel, color: Int = text, dismiss: Boolean = true, onClick: (() -> Unit)? = null): Card {
            val b = pill(label, fill, color, 16f).apply {
                setOnClickListener { if (dismiss) dialog.dismiss(); onClick?.invoke() }
            }
            footer.addView(b, lp(0, h(if (compact) 44 else 52), 1f, l = if (buttons == 0) 0 else px(8)))
            buttons++
            return this
        }

        fun onDismiss(f: () -> Unit): Card { dialog.setOnDismissListener { f() }; return this }
        fun show(): Card { openCards.add(this); dialog.show(); return this }
        fun dismiss() = dialog.dismiss()
    }

    private val openCards = ArrayList<Card>()

    /** Da chiamare quando cambia la configurazione dello schermo: ridimensiona i dialoghi aperti per il nuovo schermo. */
    fun relayoutDialogs() {
        fun run() {
            openCards.removeAll { !it.dialog.isShowing }
            for (c in openCards.toList()) c.relayout()
        }
        run()
        handler.postDelayed({ run() }, 250)      // le misure del display possono arrivare un attimo dopo la notifica
    }

    /** Scroll che non supera l'altezza data da [maxH] (il contenuto lungo scorre, quello breve resta compatto). */
    private class CappedScroll(ctx: Activity, private val maxH: () -> Int) : ScrollView(ctx) {
        override fun onMeasure(w: Int, hSpec: Int) {
            super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxH(), View.MeasureSpec.AT_MOST))
        }
    }

    /** Messaggio di esito (successo / avviso / errore) con titolo grande e, se serve, riga in inglese. */
    fun notice(kind: Kind, title: String, subEn: String?, message: String): Card {
        val (glyph, color) = when (kind) {
            Kind.OK -> "✓" to okColor
            Kind.ERROR -> "✕" to errColor
            Kind.WARN -> "!" to amber
            Kind.INFO -> "i" to cyan
        }
        val c = Card("$glyph  $title", subEn, titleColor = color)
        c.add(label(message, 15f, text).apply { setPadding(0, px(4), 0, 0); setTextIsSelectable(true) })
        return c
    }

    /** Elenco di scelta con voci grandi (modo, banda, palette…). Ritorna dopo aver mostrato il dialogo. */
    fun chooser(title: String, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val c = Card(title, tall = items.size > 8)
        for ((i, n) in items.withIndex()) {
            val on = i == selected
            c.add(pill(n, if (on) amber else panel, if (on) dark else text, 16f).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START; setPadding(px(16), 0, px(16), 0)
                setOnClickListener { c.dismiss(); onPick(i) }
            }, lp(MATCH, h(50), t = px(6)))
        }
        c.button(cancelText).show()
    }
}
