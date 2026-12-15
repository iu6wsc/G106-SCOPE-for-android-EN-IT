package it.g106.scope

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialProber
import g106.core.Control
import g106.core.Controls
import g106.core.Ft8Log
import g106.core.JournalAction
import g106.core.JournalJob
import g106.core.Protocol
import g106.core.RadioEvent
import g106.core.RadioLink
import g106.core.ScopeModel
import g106.core.Spectrum
import g106.core.monotonic
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Schermata unica dell'app. Tutta la logica (protocollo, stati, FT8, ADIF) sta nel modulo :core;
 * qui ci sono solo USB, viste e dialoghi. Gli eventi del thread UART vengono riportati sul thread UI.
 */
class MainActivity : Activity() {
    private val model = ScopeModel()
    private val ui = Handler(Looper.getMainLooper())
    private var link: RadioLink? = null
    private var device: UsbDevice? = null
    private var started = false
    private var reconnectWanted = false
    private var lastError: String? = null
    private var baudText = ""
    private var lastStats: g106.core.RadioStats? = null

    // log diagnostico (solo thread UI)
    private val logLines = java.util.ArrayDeque<String>()
    private val logTime = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var logView: TextView? = null
    private var logScroll: ScrollView? = null
    private var logDialog: AlertDialog? = null
    private val logFile by lazy { File(getExternalFilesDir(null) ?: filesDir, "g106-scope.log") }

    // viste (create una volta sola: arrange() le dispone in verticale o in orizzontale)
    private lateinit var scope: ScopeView
    private lateinit var connectBtn: Button
    private lateinit var menuBtn: Button
    private lateinit var badge: TextView
    private lateinit var freqView: TextView
    private lateinit var minusBtn: Button
    private lateinit var plusBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var stepCaption: TextView
    private var stepChips: List<Button> = emptyList()
    private lateinit var meterView: TextView
    private lateinit var msgView: TextView
    private lateinit var statsView: TextView
    private lateinit var hintView: TextView
    private lateinit var rxBtn: Button
    private lateinit var txBtn: Button
    private var modeIndex = -1
    private var stepIndex = 2
    private var repeatRun: Runnable? = null
    private var msgAt = 0.0

    // dialoghi
    private var controlsDialog: AlertDialog? = null
    private val rows = ArrayList<Row>()
    private val textEdits = HashMap<Int, EditText>()
    private val texts = HashMap<Int, String>()
    private var journalDialog: AlertDialog? = null
    private var journalInfo: TextView? = null
    private var journalButtons: List<Button> = emptyList()
    @Volatile private var lastAdif: File? = null
    @Volatile private var downloaded = -1

    private class Row(val base: Control, val bar: SeekBar, val label: TextView) { var touching = false }

    private val steps = listOf(10, 50, 100, 500, 1000, 5000)
    private val prefs by lazy { getSharedPreferences("g106scope", MODE_PRIVATE) }
    private val dp by lazy { resources.displayMetrics.density }
    private fun px(v: Int) = (v * dp).toInt()

    // ------------------------------------------------------------------ ciclo di vita
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val f = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, f)
        setStatus("Non connesso")
        try { if (logFile.length() > MAX_LOG_FILE) logFile.delete() } catch (_: Exception) {}
        log("Avvio app (Android ${Build.VERSION.SDK_INT})")
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** Avviata (o riportata in primo piano) dal collegamento di un adattatore USB: si segnala soltanto, la connessione la conferma l'utente. */
    private fun handleIntent(i: Intent?) {
        if (i?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val d = deviceExtra(i)
        log("Adattatore USB collegato: ${d?.let { describeDevice(it) } ?: "?"}")
        showMessage("Adattatore USB rilevato. Premi «Connetti».", false)
    }

    private fun deviceExtra(i: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)

    private fun describeDevice(d: UsbDevice) =
        "%s VID:PID=%04X:%04X %s".format(Locale.US, d.deviceName, d.vendorId, d.productId, d.productName ?: "")

    override fun onStart() {
        super.onStart()
        started = true
        if (reconnectWanted && link == null) { reconnectWanted = false; connect() }
        ui.post(loop)
    }

    override fun onStop() {
        started = false
        ui.removeCallbacks(loop)
        repeatRun?.let { ui.removeCallbacks(it) }
        // L'app in background non deve lasciare la radio con il panorama attivo: chiude il collegamento
        // (invia ZA12;ZP0 e ripristina il baud) e lo riapre al ritorno in primo piano.
        if (link != null) { log("App in background: chiudo il collegamento e lo riapro al ritorno"); reconnectWanted = true; link?.stopLink() }
        super.onStop()
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        link?.stopLink()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI principale
    private val cBg = Color.rgb(8, 17, 30)
    private val cPanel = Color.rgb(20, 36, 60)
    private val cText = Color.rgb(228, 235, 245)
    private val cDim = Color.rgb(140, 160, 190)
    private val cAmber = Color.rgb(255, 176, 32)
    private val cCyan = Color.rgb(25, 211, 243)

    private val isLandscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val isTablet get() = resources.configuration.smallestScreenWidthDp >= 600
    private val isCompact get() = isLandscape && resources.configuration.screenHeightDp < 420

    /** Sfondo arrotondato con effetto "ripple" al tocco. */
    private fun shape(fill: Int, radiusDp: Int = 12): Drawable {
        fun g(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = px(radiusDp).toFloat() }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(90, 255, 255, 255)), g(fill), g(Color.WHITE))
    }

    private fun pill(text: String, fill: Int = cPanel, color: Int = cText, sizeSp: Float = 16f) = Button(this).apply {
        this.text = text; setAllCaps(false); textSize = sizeSp; setTextColor(color); typeface = Typeface.DEFAULT_BOLD
        background = shape(fill); stateListAnimator = null
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(px(8), 0, px(8), 0)
    }

    private fun setOn(v: View, on: Boolean) { v.isEnabled = on; v.alpha = if (on) 1f else 0.4f }

    private fun <T : View> T.free(): T { (parent as? ViewGroup)?.removeView(this); return this }

    private fun lp(w: Int, h: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(l, t, r, b) }

    private fun buildUi() {
        window.statusBarColor = cBg; window.navigationBarColor = cBg

        connectBtn = pill("Connetti", cPanel, cCyan, 15f).apply {
            setOnClickListener { if (link == null) { reconnectWanted = false; connect() } else disconnect() }
        }
        menuBtn = pill("☰  Menu", cPanel, cText, 15f).apply { setOnClickListener { showMenu() } }
        badge = TextView(this).apply {
            setTextColor(cDim); textSize = 13f; gravity = Gravity.CENTER_VERTICAL
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }

        // frequenza: tocco = digitazione diretta; il testo si ridimensiona da solo alla larghezza disponibile
        freqView = TextView(this).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); setTextColor(cAmber); text = "--.---.---"
            gravity = Gravity.CENTER; maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(18, 44, 1, TypedValue.COMPLEX_UNIT_SP)
            setOnClickListener { askFrequency() }
        }
        meterView = TextView(this).apply { setTextColor(cDim); textSize = 13f; gravity = Gravity.CENTER; maxLines = 1 }
        minusBtn = pill("−", cPanel, cText, 32f).also { holdRepeat(it, -1) }
        plusBtn = pill("+", cPanel, cText, 32f).also { holdRepeat(it, 1) }

        // passo di sintonia: scelta con un tocco
        stepIndex = steps.indexOf(prefs.getInt("step", 100)).coerceAtLeast(0)
        stepChips = steps.mapIndexed { i, hz ->
            pill(if (hz >= 1000) "${hz / 1000}k" else "$hz", cPanel, cText, 14f).apply { setOnClickListener { selectStep(i) } }
        }
        stepCaption = TextView(this).apply { text = "Passo di sintonia (Hz)"; setTextColor(cDim); textSize = 12f }
        selectStep(stepIndex)

        modeBtn = pill("Modo ▾", cPanel, cText, 15f).apply { setOnClickListener { chooseMode() } }
        rxBtn = pill("RX/STOP", Color.rgb(22, 84, 52), Color.WHITE, 15f).apply {
            setOnClickListener { link?.action(Controls.ACTION_RX_STOP) }
        }
        txBtn = pill("TX", Color.rgb(122, 32, 38), Color.WHITE, 16f).apply {
            setOnClickListener { toast("Tieni premuto TX per trasmettere") }
            setOnLongClickListener { link?.action(Controls.ACTION_TX); true }
        }

        statsView = TextView(this).apply { textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(cDim) }
        hintView = TextView(this).apply { textSize = 13f; setTextColor(cCyan); maxLines = 1; gravity = Gravity.END }
        msgView = TextView(this).apply {
            textSize = 13f; setTextColor(cDim); minLines = 1; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }

        scope = ScopeView(this, model).apply {
            palette = prefs.getString("palette", "RAINBOW") ?: "RAINBOW"
            floor = prefs.getFloat("floor", Spectrum.DEFAULT_FLOOR.toFloat()).toDouble()
            ceiling = prefs.getFloat("ceiling", Spectrum.DEFAULT_CEILING.toFloat()).toDouble()
            stepHz = { steps[stepIndex] }
            onTune = { tuneTo(it) }
            onHint = { h -> hintView.text = h ?: "" }
            minimumHeight = px(120)
        }
        arrange()
        enableControls()
    }

    /**
     * Dispone le stesse viste in verticale (scope grande, comandi in basso a portata di pollice) oppure in
     * orizzontale (scope a sinistra a tutta altezza, pannello comandi a destra, scorrevole se lo schermo è basso).
     */
    private fun arrange() {
        val k = if (isTablet) 1.25f else 1f
        fun h(v: Int) = px((v * k).toInt())
        val gap = px(8); val small = px(6)
        val topH = h(44); val tuneH = h(if (isCompact) 56 else 68); val chipH = h(44); val actH = h(if (isCompact) 48 else 56)
        val side = h(if (isCompact) 60 else 72)
        val MATCH = ViewGroup.LayoutParams.MATCH_PARENT; val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val land = isLandscape

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            if (land) {
                addView(connectBtn.free(), lp(0, topH, 1f, r = gap)); addView(menuBtn.free(), lp(0, topH, 1f))
            } else {
                addView(connectBtn.free(), lp(h(120), topH))
                addView(badge.free(), lp(0, MATCH, 1f, l = gap, r = gap)); addView(menuBtn.free(), lp(h(104), topH))
            }
        }
        val freqBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(freqView.free(), lp(MATCH, WRAP)); addView(meterView.free(), lp(MATCH, WRAP))
        }
        val tuneRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(minusBtn.free(), lp(side, tuneH)); addView(freqBox, lp(0, WRAP, 1f, l = small, r = small)); addView(plusBtn.free(), lp(side, tuneH))
        }
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((i, c) in stepChips.withIndex()) addView(c.free(), lp(0, chipH, 1f, r = if (i == stepChips.size - 1) 0 else small))
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(modeBtn.free(), lp(0, actH, 0.8f, r = gap)); addView(rxBtn.free(), lp(0, actH, 1f, r = gap)); addView(txBtn.free(), lp(0, actH, 1f))
        }
        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(msgView.free(), lp(0, WRAP, 1f, r = gap)); addView(hintView.free(), lp(WRAP, WRAP))
        }

        val root = LinearLayout(this).apply { setBackgroundColor(cBg); setPadding(gap, gap, gap, gap) }
        if (!land) {
            root.orientation = LinearLayout.VERTICAL
            root.addView(topBar, lp(MATCH, WRAP))
            root.addView(tuneRow, lp(MATCH, WRAP, t = gap))
            root.addView(scope.free(), lp(MATCH, 0, 1f, t = gap, b = small))
            root.addView(infoRow, lp(MATCH, WRAP))
            root.addView(chipsRow, lp(MATCH, WRAP, t = small))
            root.addView(actionRow, lp(MATCH, WRAP, t = gap))
        } else {
            root.orientation = LinearLayout.HORIZONTAL
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(scope.free(), lp(MATCH, 0, 1f)); addView(infoRow, lp(MATCH, WRAP, t = small))
            }
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(topBar, lp(MATCH, WRAP))
                addView(badge.free(), lp(MATCH, WRAP, t = small))
                addView(tuneRow, lp(MATCH, WRAP, t = gap))
                addView(stepCaption.free(), lp(MATCH, WRAP, t = gap, b = px(2)))
                addView(chipsRow, lp(MATCH, WRAP))
                addView(actionRow, lp(MATCH, WRAP, t = gap))
            }
            val sidePx = (resources.displayMetrics.widthPixels * 0.38f).toInt().coerceIn(px(270), px(400))
            root.addView(left, lp(0, MATCH, 1f))
            root.addView(ScrollView(this).apply { isFillViewport = true; addView(panel) }, lp(sidePx, MATCH, l = gap))
        }
        setContentView(root)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    private fun selectStep(i: Int) {
        stepIndex = i
        prefs.edit().putInt("step", steps[i]).apply()
        for ((n, c) in stepChips.withIndex()) {
            val on = n == i
            c.background = shape(if (on) cAmber else cPanel); c.setTextColor(if (on) Color.rgb(20, 20, 20) else cText)
        }
    }

    /** −/+ : un tocco = un passo; tenendo premuto si ripete (lentamente, per non stressare la radio). */
    private fun holdRepeat(b: View, dir: Int) {
        val rep = object : Runnable {
            override fun run() { if (!model.canTune) return; nudge(dir); ui.postDelayed(this, 150) }
        }
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; nudge(dir); repeatRun = rep; ui.postDelayed(rep, 450) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; ui.removeCallbacks(rep) }
            }
            true
        }
    }

    private fun updateModeButton() {
        val name = Controls.MODE_CHOICES.getOrNull(modeIndex)?.substringBefore(" ") ?: "Modo"
        modeBtn.text = "$name ▾"
    }

    private fun chooseMode() {
        if (link == null || !model.remoteReady) return
        AlertDialog.Builder(this).setTitle("Modo").setItems(Controls.MODE_CHOICES.toTypedArray()) { _, pos ->
            modeIndex = pos; updateModeButton()
            link?.setting(0, pos); model.settingPending[0] = monotonic() + 1.0
        }.show()
    }

    // ------------------------------------------------------------------ menu (funzioni secondarie)
    private fun showMenu() {
        val on = link != null && model.connected
        PopupMenu(this, menuBtn).apply {
            menu.add(0, 1, 0, "Controlli radio").isEnabled = on && model.remoteReady
            menu.add(0, 2, 1, "Giornale FT8 · ora UTC").isEnabled = on
            menu.add(0, 3, 2, "Waterfall: livelli e colori")
            menu.add(0, 4, 3, "Log e diagnostica")
            setOnMenuItemClickListener {
                when (it.itemId) { 1 -> showControls(); 2 -> showJournal(); 3 -> showDisplay(); 4 -> showLog() }
                true
            }
            show()
        }
    }

    /** Livelli min/max del grafico e tavolozza dei colori (prima erano sempre in fondo allo schermo). */
    private fun showDisplay() {
        fun seek(label: String, min: Int, max: Int, value: Int, onChange: (Int) -> Unit): LinearLayout {
            val tv = TextView(this).apply { setTextColor(cDim); textSize = 14f; text = "$label $value" }
            val sb = SeekBar(this).apply {
                this.max = max - min; progress = (value - min).coerceIn(0, max - min)
                setOnSeekBarChangeListener(onProgress { p, user -> tv.text = "$label ${min + p}"; if (user) onChange(min + p) })
            }
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(tv, LinearLayout.LayoutParams(px(110), LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(sb, LinearLayout.LayoutParams(0, px(48), 1f))
            }
        }
        val paletteSpinner = Spinner(this).apply {
            val names = Spectrum.PALETTES.keys.toList()
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
            setSelection(names.indexOf(scope.palette).coerceAtLeast(0))
            onItemSelectedListener = onSelected { scope.palette = names[it]; prefs.edit().putString("palette", names[it]).apply() }
        }
        fun applyLimits(fl: Int, ce: Int) {
            val (f, c) = Spectrum.parseLimits(fl.toString(), ce.toString())
            scope.floor = f; scope.ceiling = c
            prefs.edit().putFloat("floor", f.toFloat()).putFloat("ceiling", c.toFloat()).apply()
        }
        var fl = scope.floor.toInt(); var ce = scope.ceiling.toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), px(8)) }
        col.addView(TextView(this).apply {
            text = "Regola il contrasto del grafico: alza «Min» per scurire il rumore di fondo, abbassa «Max» per far risaltare i segnali deboli."
            setTextColor(cDim); textSize = 13f; setPadding(0, 0, 0, px(8))
        })
        col.addView(seek("Min dBFS", -140, -60, fl) { fl = it; applyLimits(fl, ce) })
        col.addView(seek("Max dBFS", -100, 0, ce) { ce = it; applyLimits(fl, ce) })
        col.addView(TextView(this).apply { text = "Colori"; setTextColor(cDim); textSize = 14f; setPadding(0, px(12), 0, 0) })
        col.addView(paletteSpinner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(48)))
        AlertDialog.Builder(this).setTitle("Waterfall: livelli e colori")
            .setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("Chiudi", null)
            .setNeutralButton("Predefiniti") { _, _ ->
                scope.floor = Spectrum.DEFAULT_FLOOR; scope.ceiling = Spectrum.DEFAULT_CEILING
                prefs.edit().putFloat("floor", Spectrum.DEFAULT_FLOOR.toFloat()).putFloat("ceiling", Spectrum.DEFAULT_CEILING.toFloat()).apply()
            }.show()
    }

    private fun onSelected(f: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = f(pos)
        override fun onNothingSelected(p: AdapterView<*>?) {}
    }

    private fun onProgress(f: (Int, Boolean) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) = f(p, user)
        override fun onStartTrackingTouch(s: SeekBar) {}
        override fun onStopTrackingTouch(s: SeekBar) {}
    }

    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    /** [sticky]: il messaggio non scompare da solo (errori di collegamento). */
    private fun showMessage(text: String, warn: Boolean, sticky: Boolean = false) {
        msgView.setTextColor(if (warn) Color.rgb(255, 176, 32) else Color.rgb(140, 160, 190))
        msgView.text = text; msgAt = if (sticky) 0.0 else monotonic()
    }

    // ------------------------------------------------------------------ log diagnostico
    private fun log(text: String) {
        val line = "${logTime.format(Date())} $text"
        logLines.addLast(line)
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        try { logFile.appendText(line + "\n") } catch (_: Exception) {}
        if (logView != null) renderLog()
    }

    private fun renderLog() {
        val tv = logView ?: return
        tv.text = logLines.joinToString("\n")
        logScroll?.let { sv -> sv.post { sv.fullScroll(View.FOCUS_DOWN) } }
    }

    private fun showLog() {
        val tv = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true); setPadding(px(12), px(8), px(12), px(8))
        }
        val sv = ScrollView(this).apply { addView(tv) }
        logView = tv; logScroll = sv
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statsView.free().apply { setPadding(px(12), px(8), px(12), 0) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.5).toInt()))
        }
        logDialog = AlertDialog.Builder(this).setTitle("Log (file: ${logFile.name})").setView(box)
            .setPositiveButton("Chiudi", null)
            .setNegativeButton("Svuota") { _, _ -> logLines.clear() }
            .setNeutralButton("Copia") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("G106 Scope log", logLines.joinToString("\n")))
                toast("Log copiato negli appunti")
            }.create().apply { setOnDismissListener { logDialog = null; logView = null; logScroll = null }; show() }
        renderLog()
    }

    private var sAt = 0.0
    private var sFrames = 0L
    private var sBytes = 0L

    private fun refreshStats(now: Double) {
        val l = link
        if (l == null) { statsView.text = ""; sAt = 0.0; return }
        if (now - sAt < 1.0) return
        val st = l.stats(); lastStats = st
        if (sAt > 0) {
            val dt = now - sAt
            statsView.text = "RX %.0f quadri/s · %.1f kB/s · scartati %d · ignorati %d · resync %d · %d baud".format(
                Locale.US, (st.frames - sFrames) / dt, (st.bytesIn - sBytes) / dt / 1000.0,
                st.badPackets, st.ignored, st.resyncs, st.baud)
        }
        sAt = now; sFrames = st.frames; sBytes = st.bytesIn
    }

    private fun setStatus(text: String) { badge.text = text }

    private fun enableControls() {
        val on = link != null && model.connected
        val ctl = on && model.remoteReady
        setOn(rxBtn, ctl); setOn(txBtn, ctl && !model.journalBusy); setOn(modeBtn, ctl)
        // −/+ restano cliccabili (mostrano il motivo del blocco) ma si attenuano quando la sintonia non è consentita
        val tune = model.canTune
        minusBtn.alpha = if (tune) 1f else 0.45f; plusBtn.alpha = minusBtn.alpha
        connectBtn.text = if (link == null) "Connetti" else "Disconnetti"
        if (link != null) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ------------------------------------------------------------------ sintonia
    private fun tuneTo(hz: Int) {
        if (!model.requestTune(hz, monotonic()))
            showMessage("Sintonia non disponibile (TX, beacon, FT8 interno o giornale in corso).", true)
    }

    private fun nudge(dir: Int) {
        if (!model.nudge(dir, steps[stepIndex], monotonic()))
            showMessage("Sintonia non disponibile (TX, beacon, FT8 interno o giornale in corso).", true)
    }

    private fun askFrequency() {
        if (!model.canTune) { showMessage("Sintonia non disponibile ora.", true); return }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE; setText(Protocol.formatFrequency(model.shownFrequency)); selectAll()
        }
        AlertDialog.Builder(this).setTitle("Frequenza (MHz)").setView(input)
            .setPositiveButton("Sintonizza") { _, _ ->
                try { tuneTo(Protocol.parseFrequency(input.text.toString())) }
                catch (e: IllegalArgumentException) { showMessage(e.message ?: "Frequenza non valida", true) }
            }.setNegativeButton("Annulla", null).show()
    }

    // ------------------------------------------------------------------ ciclo di rendering (~60 Hz)
    private var uiAt = 0.0
    private var lastTuneSentAt = -100.0
    private val loop = object : Runnable {
        override fun run() {
            val now = monotonic()
            link?.frame()?.let {
                // diagnostica: pause del panorama (>0.5 s tra due quadri) con la causa probabile
                if (model.connected && model.lastFrameAt > 0.0 && now - model.lastFrameAt > GAP_LOG_SECONDS) {
                    val cause = if (now - lastTuneSentAt < 3.0) "dopo sintonia inviata dall'app" else "senza comandi di sintonia dell'app (manopola radio o altro)"
                    log("Panorama fermo %.1f s, %s: %d -> %d Hz".format(now - model.lastFrameAt, cause, model.frequency, it.dial))
                }
                if (!model.connected) model.onConnected(now)
                model.onFrame(it, now)   // dati validi = collegamento attivo
            }
            model.tick(now)
            model.dueTune(now)?.let { lastTuneSentAt = now; link?.tune(it) }
            if (now - uiAt >= 0.1) { uiAt = now; refreshUi(now) }
            scope.invalidate()
            if (started) ui.postDelayed(this, 16)
        }
    }

    private fun refreshUi(now: Double) {
        freqView.text = Protocol.formatFrequency(model.shownFrequency)
        freqView.setTextColor(if (model.transmitting) Color.rgb(255, 80, 80) else Color.rgb(255, 176, 32))
        meterView.text = model.lastFrame?.let { "S %.1f%s".format(Locale.US, it.meter, if (model.transmitting) " · TX" else "") } ?: ""
        val shownMode = model.values?.get(0) ?: model.mode
        val pending = model.settingPending[0]
        if ((pending == null || pending < now) && shownMode in 0 until Controls.MODE_CHOICES.size && modeIndex != shownMode) {
            modeIndex = shownMode; updateModeButton()
        }
        if (msgAt > 0 && now - msgAt > 12) { msgView.text = ""; msgAt = 0.0 }
        if (controlsDialog != null) refreshControls(now)
        refreshStats(now)
        enableControls()
    }

    // ------------------------------------------------------------------ USB e collegamento
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION ->
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) { log("Permesso USB concesso"); connect() }
                    else { log("Permesso USB negato"); showMessage("Permesso USB negato.", true) }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val gone = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    log("USB scollegato: ${gone?.let { describeDevice(it) } ?: "?"}")
                    if (gone != null && gone.deviceName == device?.deviceName && link != null) {
                        showMessage("Cavo USB scollegato.", true, sticky = true); reconnectWanted = false; link?.stopLink()
                    }
                }
            }
        }
    }

    private fun findDriver(usb: UsbManager): UsbSerialDriver? {
        UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull()?.let { return it }
        // Ripiego: qualunque dispositivo con interfaccia CDC-ACM (classe 2 o 10)
        for (d in usb.deviceList.values) {
            val cdc = (0 until d.interfaceCount).any {
                d.getInterface(it).interfaceClass.let { c -> c == UsbConstants.USB_CLASS_COMM || c == UsbConstants.USB_CLASS_CDC_DATA }
            }
            if (cdc) return CdcAcmSerialDriver(d)
        }
        return null
    }

    private fun connect() {
        if (link != null) return
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val driver = findDriver(usb)
        if (driver == null) { setStatus("Nessun adattatore USB"); showMessage("Nessun cavo USB seriale trovato: collegare la G106 con cavo OTG.", true); return }
        val dev = driver.device
        log("Dispositivo: ${describeDevice(dev)} · driver ${driver.javaClass.simpleName} · porte ${driver.ports.size}")
        if (!usb.hasPermission(dev)) {
            log("Richiedo il permesso USB")
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            setStatus("Richiesta permesso USB…"); usb.requestPermission(dev, pi); return
        }
        val conn = usb.openDevice(dev)
        if (conn == null) { showMessage("Impossibile aprire il dispositivo USB.", true); return }
        val port = driver.ports.firstOrNull()
        if (port == null) { conn.close(); showMessage("Il dispositivo USB non espone porte seriali.", true); return }
        device = dev; lastError = null; baudText = ""
        model.history.clear(); msgView.text = ""; sAt = 0.0
        log("Apro la porta a $BASE_BAUD baud")
        lateinit var l: RadioLink
        l = RadioLink(BASE_BAUD, { UsbSerialLink(port, conn, BASE_BAUD) }) { e -> ui.post { onEvent(l, e) } }
        link = l
        setStatus("Connessione…"); l.start()
        enableControls()
    }

    private fun disconnect() { reconnectWanted = false; link?.stopLink(); setStatus("Chiusura…") }

    private fun onEvent(src: RadioLink, e: RadioEvent) {
        if (src !== link) return
        val now = monotonic()
        when (e) {
            is RadioEvent.Status -> { setStatus(e.text); log(e.text) }
            is RadioEvent.Warning -> { showMessage(e.text, true); log("AVVISO: ${e.text}") }
            is RadioEvent.Diag -> log(e.text)
            is RadioEvent.Error -> {
                // motivo esatto della disconnessione: prima riga a schermo (fissa), testo completo nel Log
                lastError = e.text
                showMessage("${e.text.lineSequence().first()} (dettagli: pulsante Log)", true, sticky = true)
                log("ERRORE: ${e.text}")
            }
            is RadioEvent.Baud -> { baudText = " · ${e.baud} baud"; if (model.connected) setStatus("Connesso$baudText"); log("Velocita' del collegamento: ${e.baud} baud") }
            is RadioEvent.Connected -> {
                if (!model.connected) { model.onConnected(now); log("Panorama attivo (max ${e.maxFps} quadri/s)") }
                setStatus("Connesso$baudText")
            }
            is RadioEvent.Radio -> model.onRadio(e.frequency, e.mode, e.flags, now)
            is RadioEvent.Settings -> model.onSettings(e.values)
            is RadioEvent.Text -> { texts[e.ident] = e.text; textEdits[e.ident]?.let { if (!it.hasFocus()) it.setText(e.text) } }
            is RadioEvent.Ack -> {}
            is RadioEvent.JournalDone -> { model.journalBusy = false; log("Giornale: ${e.message}"); journalResult(e.message, false) }
            is RadioEvent.JournalError -> { model.journalBusy = false; log("Giornale, errore: ${e.message}"); journalResult(e.message, true) }
            RadioEvent.Closed -> {
                lastStats = src.stats()
                link = null; model.onClosed()
                setStatus(if (lastError != null) "Disconnesso" else "Non connesso")
                log("Collegamento chiuso" + lastStats?.let { " · rx ${it.bytesIn} B, quadri ${it.frames}, ignorate ${it.ignored}, scartati ${it.badPackets}, resync ${it.resyncs}" }.orEmpty())
                controlsDialog?.dismiss(); journalDialog?.dismiss()
                if (reconnectWanted && started) { reconnectWanted = false; connect() }
            }
        }
        enableControls()
    }

    // ------------------------------------------------------------------ dialogo Controlli
    private fun effective(c: Control): Control = when (c.id) {
        3 -> c.copy(high = Controls.volumeMax(model.values))
        6 -> Controls.bandwidthChoices(model.values?.get(0) ?: model.mode).let { ch ->
            c.copy(names = ch.map { it.toString() }, values = ch)
        }
        else -> c
    }

    private fun progressOf(c: Control, raw: Int): Int = when {
        c.names.isNotEmpty() && c.values.isNotEmpty() -> c.values.indexOf(raw).coerceAtLeast(0)
        c.names.isNotEmpty() -> (raw - c.low).coerceIn(0, c.names.size - 1)
        else -> ((raw - c.low) / c.step).coerceIn(0, c.positions - 1)
    }

    private fun rawOf(c: Control, p: Int): Int = when {
        c.names.isNotEmpty() && c.values.isNotEmpty() -> c.values[p.coerceIn(0, c.values.size - 1)]
        c.names.isNotEmpty() -> c.low + p
        else -> c.low + p * c.step
    }

    private fun showControls() {
        if (!model.remoteReady) return
        rows.clear(); textEdits.clear()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(16), px(8), px(16), px(8)) }
        fun header(t: String) = TextView(this).apply {
            text = t; textSize = 16f; setTypeface(typeface, Typeface.BOLD); setPadding(0, px(14), 0, px(4))
        }
        fun actions(vararg a: Pair<String, Int>) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((label, id) in a) addView(Button(this@MainActivity).apply {
                text = label; setAllCaps(false); textSize = 12f
                setOnClickListener { link?.action(id) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        for ((group, list) in Controls.GROUPS) {
            col.addView(header(group))
            if (group == "VFO") col.addView(actions("◀ Banda" to Controls.ACTION_PREV_BAND, "Banda ▶" to Controls.ACTION_NEXT_BAND))
            for (c in list) {
                val label = TextView(this).apply { textSize = 13f }
                val bar = SeekBar(this)
                val row = Row(c, bar, label)
                bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                        val eff = effective(c)
                        label.text = "${c.label}: ${eff.text(rawOf(eff, p))}"
                        if (user) {
                            link?.setting(c.id, rawOf(eff, p)); model.settingPending[c.id] = monotonic() + 1.0
                        }
                    }
                    override fun onStartTrackingTouch(s: SeekBar) { row.touching = true }
                    override fun onStopTrackingTouch(s: SeekBar) { row.touching = false }
                })
                rows.add(row)
                col.addView(label); col.addView(bar)
            }
        }
        col.addView(header("Memorie e salvataggio"))
        col.addView(actions("Salva impostazioni" to Controls.ACTION_SAVE_SETTINGS, "Salva banco memoria" to Controls.ACTION_SAVE_MEMORY))
        col.addView(header("CW / beacon"))
        col.addView(actions("CQ" to Controls.ACTION_CQ, "CALL" to Controls.ACTION_CALL, "REPLY" to Controls.ACTION_REPLY, "END" to Controls.ACTION_END))
        col.addView(actions("Beacon ON" to Controls.ACTION_BEACON_START, "Beacon OFF" to Controls.ACTION_BEACON_STOP))
        col.addView(header("Testi (EEPROM radio)"))
        val ascii = InputFilter { src, s, e, _, _, _ -> if ((s until e).all { src[it].code in 32..126 }) null else "" }
        for ((i, f) in Controls.TEXT_FIELDS.withIndex()) {
            val (name, max) = f
            val edit = EditText(this).apply {
                setSingleLine(); filters = arrayOf(InputFilter.LengthFilter(max), ascii); setText(texts[i] ?: ""); hint = name
            }
            textEdits[i] = edit
            col.addView(TextView(this).apply { text = "$name (max $max)"; textSize = 13f })
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(edit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(Button(this@MainActivity).apply {
                    text = "Invia"; setAllCaps(false)
                    setOnClickListener { link?.text(i, edit.text.toString()); edit.clearFocus() }
                })
            })
        }
        controlsDialog = AlertDialog.Builder(this).setTitle("Controlli radio")
            .setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("Chiudi", null).create().apply {
                setOnDismissListener { controlsDialog = null; rows.clear(); textEdits.clear() }
                show()
            }
        refreshControls(monotonic(), force = true)
    }

    private fun refreshControls(now: Double, force: Boolean = false) {
        val v = model.values ?: return
        for (r in rows) {
            val pending = model.settingPending[r.base.id]
            if (!force && (r.touching || (pending != null && pending > now))) continue
            val eff = effective(r.base)
            val max = eff.positions - 1
            if (r.bar.max != max) r.bar.max = max
            val p = progressOf(eff, v[r.base.id])
            if (r.bar.progress != p) r.bar.progress = p
            r.label.text = "${r.base.label}: ${eff.text(v[r.base.id])}"
        }
    }

    // ------------------------------------------------------------------ dialogo Giornale FT8
    private fun showJournal() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(16), px(8), px(16), px(8)) }
        val info = TextView(this).apply {
            textSize = 13f
            text = "Il giornale è la memoria QSO FT8 interna della radio. Scaricare, impostare l'UTC e cancellare " +
                "richiedono la radio in ricezione (non in FT8/TX); il panorama si ferma durante l'operazione."
        }
        journalInfo = info
        val download = Button(this).apply { text = "Scarica QSO (ADIF + backup JSON)"; setAllCaps(false); setOnClickListener { downloadJournal() } }
        val sync = Button(this).apply { text = "Imposta data/ora UTC dal telefono"; setAllCaps(false); setOnClickListener { runJournal(JournalJob(JournalAction.SYNC)) } }
        val save = Button(this).apply { text = "Salva ADIF con nome…"; setAllCaps(false); isEnabled = lastAdif != null; setOnClickListener { exportAdif() } }
        val clear = Button(this).apply { text = "Cancella giornale della radio…"; setAllCaps(false); setOnClickListener { confirmClear() } }
        journalButtons = listOf(download, sync, clear)
        col.addView(info); col.addView(download); col.addView(sync); col.addView(save); col.addView(clear)
        journalDialog = AlertDialog.Builder(this).setTitle("Giornale FT8")
            .setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("Chiudi", null).create().apply {
                setOnDismissListener { journalDialog = null; journalInfo = null; journalButtons = emptyList() }
                show()
            }
        saveButton = save
    }

    private var saveButton: Button? = null

    private fun setJournalBusy(busy: Boolean) { for (b in journalButtons) b.isEnabled = !busy }

    private fun runJournal(job: JournalJob) {
        val l = link ?: return
        if (model.transmitting) { journalInfo?.text = "Radio in trasmissione: passare in ricezione."; return }
        model.journalBusy = true; setJournalBusy(true)
        journalInfo?.text = "Operazione in corso… non scollegare il cavo."
        if (!l.requestJournal(job)) { model.journalBusy = false; setJournalBusy(false); journalInfo?.text = "Un'altra operazione è già in corso." }
    }

    private fun downloadJournal() {
        // Eseguito sul thread UART: salva backup JSON + ADIF. Se la scrittura fallisce il giornale NON
        // risulta salvato (l'eccezione viene riportata come errore) e la cancellazione resta sconsigliata.
        runJournal(JournalJob(JournalAction.DOWNLOAD) { j ->
            val dir = getExternalFilesDir("journal") ?: File(filesDir, "journal")
            if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("Cartella non scrivibile: $dir")
            val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val stamp = fmt.format(Date())
            val adif = Ft8Log.toAdif(j)
            File(dir, "g106-ft8-$stamp.json").writeText(Ft8Log.toJson(j), Charsets.UTF_8)
            val f = File(dir, "g106-ft8-$stamp.adi")
            f.writeText(adif.text, Charsets.UTF_8)
            lastAdif = f; downloaded = j.records.size
            val extra = buildString {
                if (adif.missing > 0) append("\n${adif.missing} QSO senza UTC valido (esportati senza data/ora).")
                if (adif.estimated > 0) append("\n${adif.estimated} QSO con UTC stimato dall'uptime della radio.")
            }
            "QSO scaricati: ${j.records.size}.\nSalvati in ${f.parent}:\n${f.name} (+ .json di backup).$extra"
        })
    }

    private fun journalResult(message: String, error: Boolean) {
        journalInfo?.text = (if (error) "Errore: " else "") + message
        setJournalBusy(false)
        saveButton?.isEnabled = lastAdif != null
        if (error) showMessage(message, true)
    }

    private fun confirmClear() {
        val warn = if (downloaded < 0) "Non hai ancora scaricato il giornale in questa sessione: i QSO andrebbero persi.\n\n"
        else "Ultimo scaricamento: $downloaded QSO (file in memoria app).\n\n"
        AlertDialog.Builder(this).setTitle("Cancellare il giornale?")
            .setMessage(warn + "L'operazione cancella TUTTI i QSO FT8 dalla memoria della radio e non è reversibile.")
            .setPositiveButton("Cancella") { _, _ -> runJournal(JournalJob(JournalAction.CLEAR)) }
            .setNegativeButton("Annulla", null).show()
    }

    private fun exportAdif() {
        val f = lastAdif ?: return
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, f.name), REQ_EXPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_EXPORT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val f = lastAdif ?: return
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(f.readBytes()) } ?: throw java.io.IOException("flusso non disponibile")
            journalInfo?.text = "ADIF salvato."; toast("ADIF salvato")
        } catch (e: Exception) {
            journalInfo?.text = "Salvataggio non riuscito: ${e.message}"
        }
    }

    private companion object {
        const val ACTION_USB_PERMISSION = "it.g106.scope.USB_PERMISSION"
        const val BASE_BAUD = RadioLink.BASE_BAUD
        const val REQ_EXPORT = 1
        const val MAX_LOG_LINES = 400
        const val GAP_LOG_SECONDS = 0.5
        const val MAX_LOG_FILE = 300_000L
    }
}
