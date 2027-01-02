package it.g106.scope

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.DocumentsContract
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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
import g106.core.SpotFilter
import g106.core.Spots
import g106.core.TxProbe
import g106.core.WaterfallMath
import g106.core.monotonic
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Schermata unica dell'app (principale oppure FT8). Tutta la logica (protocollo, stati, FT8, ADIF) sta nel
 * modulo :core; qui ci sono solo USB, viste e dialoghi. L'aspetto condiviso (colori, pulsanti, dialoghi) è in [UiKit].
 * Gli eventi del thread UART vengono riportati sul thread UI.
 */
class MainActivity : Activity() {
    private val model = ScopeModel()
    private val ui = Handler(Looper.getMainLooper())
    private val kit by lazy { UiKit(this) }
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
    private var logCard: UiKit.Card? = null
    private val logFile by lazy { File(getExternalFilesDir(null) ?: filesDir, "g106-scope.log") }

    // viste della schermata principale (create una volta sola: arrange() le dispone in verticale o in orizzontale)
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
    private var msgAt = 0.0
    /** Frequenza (già agganciata al passo) sotto il dito durante il trascinamento: mostrata in alto, mai inviata finché non si rilascia. */
    private var dragFreq: Int? = null

    // viste della schermata FT8
    private var inFt8 = false
    private lateinit var ft8Back: Button
    private lateinit var ft8Sync: LinearLayout
    private lateinit var ft8Download: LinearLayout
    private lateinit var ft8Delete: LinearLayout
    private lateinit var ft8Status: TextView
    private lateinit var ft8FolderView: TextView
    private lateinit var ft8FolderBtn: Button

    // stato del giornale FT8
    private var journalAction: JournalAction? = null
    @Volatile private var lastFiles: List<File> = emptyList()
    @Volatile private var downloaded = -1
    /** File scaricati ma non ancora copiati nella cartella scelta dall'utente. */
    private var pendingExport: List<File>? = null

    // dialogo Controlli
    private var controlsCard: UiKit.Card? = null
    private val rows = ArrayList<CRow>()
    private val textEdits = HashMap<Int, EditText>()
    private val texts = HashMap<Int, String>()
    private var controlsTab = 0

    private class CRow(val base: Control, val apply: (Int) -> Unit, val touching: () -> Boolean)

    // DX-Cluster (preferenze salvate: dx_on, dx_filter, dx_vibrate, dx_radius, dx_age)
    private val feed = SpotFeed { ui.post { recomputeSpots() } }
    private var dxCard: UiKit.Card? = null
    private var dxStatusView: TextView? = null
    private var dxVisAt = 0.0
    private var dxWasOk: Boolean? = null

    // trasmissione: misura i dati di spettro che la radio invia davvero in TX (e li scrive nel log)
    private val txProbe = TxProbe()

    // Logbook di campo (pannello rapido, schermata, ADIF): la logica è nel core, qui solo il collegamento con radio e scope
    private var wasTx = false
    private val logHost = object : LogbookUi.Host {
        override fun dialHz() = if (link != null && model.connected && model.lastFrame != null) model.shownFrequency else 0
        override fun radioMode() = Controls.MODE_CHOICES.getOrNull(modeIndex)?.substringBefore(" ") ?: ""
        override fun spotAtDial() = if (dxOn) scope.spotAtDial() else null
        override fun dxOn() = this@MainActivity.dxOn
        override fun toast(text: String) = this@MainActivity.toast(text)
        override fun log(text: String) = this@MainActivity.log(text)
        override fun ownCallChanged() = recomputeSpots()
    }
    private var logbookInst: LogbookUi? = null
    private val logbook: LogbookUi get() = logbookInst ?: LogbookUi(this, kit, logHost, lang).also { logbookInst = it }

    // FT8: sessione tracciata in memoria + unione dei QSO scaricati nel Logbook (moduli isolati: Ft8SessionUi, Ft8MergeUi)
    private val ft8Track by lazy { Ft8SessionUi(this, kit, lang, prefs, { log(it) }, { toast(it) }) }
    private val ft8Merge by lazy {
        Ft8MergeUi(this, kit, lang, object : Ft8MergeUi.Host {
            override fun existing() = logbook.allQsos()
            override fun targetTitle() = logbook.todayTitle()
            override fun roleLabel() = logbook.roleNow()
            override fun add(drafts: List<g106.core.QsoDraft>) = logbook.addImported(drafts)
            override fun log(text: String) = this@MainActivity.log(text)
            override fun toast(text: String) = this@MainActivity.toast(text)
        })
    }

    private val steps = listOf(10, 50, 100, 500, 1000, 5000)
    private val prefs by lazy { getSharedPreferences("g106scope", MODE_PRIVATE) }
    /** Lingua dell'app (Italiano / English), cambiabile dal menu senza riavviare e senza toccare il collegamento USB. */
    private val lang by lazy { Lang(this, prefs) }
    private fun s(id: Int): String = lang.s(id)
    private fun s(id: Int, vararg args: Any): String = lang.s(id, *args)
    /** Stato mostrato nella barra in alto, ricalcolato quando cambia la lingua. */
    private var statusFn: () -> String = { "" }

    /** Traduce un messaggio italiano del core (la prima riga di un errore può avere in coda « [causa: …]»). */
    private fun tr(text: String): String {
        val head = text.substringBefore(" [causa:"); val tail = text.substring(head.length)
        for (e in TR) {
            val m = e.rx.matchEntire(head) ?: continue
            val out = s(e.id, *m.groupValues.drop(1).toTypedArray())
            return out + when (lang.code) {
                Lang.EN -> tail.replace(" [causa:", " [cause:")
                Lang.RU -> tail.replace(" [causa:", " [причина:")
                else -> tail
            }
        }
        return text
    }

    private fun filterTitle(f: SpotFilter) = s(when (f) {
        SpotFilter.ALL -> R.string.f_all_t; SpotFilter.POTA -> R.string.f_pota_t; SpotFilter.SOTA -> R.string.f_sota_t
        SpotFilter.WWFF -> R.string.f_wwff_t; SpotFilter.IOTA -> R.string.f_iota_t
    })

    private fun filterSub(f: SpotFilter) = s(when (f) {
        SpotFilter.ALL -> R.string.f_all_s; SpotFilter.POTA -> R.string.f_pota_s; SpotFilter.SOTA -> R.string.f_sota_s
        SpotFilter.WWFF -> R.string.f_wwff_s; SpotFilter.IOTA -> R.string.f_iota_s
    })

    private fun ctlLabel(c: Control): String = when (c.id) {
        54 -> s(R.string.ctl_lbl_54); 45 -> s(R.string.ctl_lbl_45); 56 -> s(R.string.ctl_lbl_56); 20 -> s(R.string.ctl_lbl_20)
        else -> c.label
    }
    private val dxOn get() = prefs.getBoolean("dx_on", false)
    private val dxFilter get() = SpotFilter.fromKey(prefs.getString("dx_filter", "all"))
    private val dxAgeMin get() = prefs.getInt("dx_age", 30)
    private val dxRadius get() = prefs.getInt("dx_radius", 1).coerceIn(0, 2)
    private fun px(v: Int) = kit.px(v)

    // ------------------------------------------------------------------ ciclo di vita
    override fun onCreate(savedInstanceState: Bundle?) {
        // Il tema di avvio (Theme.G106.Splash, scuro col logo) ha già riempito la finestra fino a qui: da ora l'app
        // torna al suo tema normale, così l'aspetto di tutto il resto resta identico a prima.
        setTheme(android.R.style.Theme_Material_NoActionBar)
        super.onCreate(savedInstanceState)
        val coldStart = savedInstanceState == null
        // Android 12+: lo splash è quello di sistema (stesso fondo e stesso logo del tema), noi gestiamo solo l'uscita.
        // Android 8–11: la finestra mostra già il logo; sopra la UI mettiamo un overlay identico che esce con la stessa animazione.
        if (Build.VERSION.SDK_INT >= 31) prepareSystemSplashExit(coldStart)
        buildUi()
        if (Build.VERSION.SDK_INT < 31 && coldStart) showSplashOverlay()
        val f = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, f)
        setStatus { s(R.string.st_idle) }
        try { if (logFile.length() > MAX_LOG_FILE) logFile.delete() } catch (_: Exception) {}
        log("Avvio app (Android ${Build.VERSION.SDK_INT})")
        handleIntent(intent)
    }

    // ------------------------------------------------------------------ splash di avvio
    // Un solo logo, una sola animazione: il logo è fermo per SPLASH_HOLD_MS, poi UN'unica interpolazione continua
    // (dissolvenza + ingrandimento lievissimo, pivot fisso al centro del logo) fino alla schermata principale.
    // Niente secondo logo di dimensione diversa, niente ridisegni a metà. Nulla qui sotto blocca l'avvio dell'app:
    // la UI e il collegamento USB/CAT si inizializzano normalmente, l'overlay non intercetta i tocchi.
    private var splashOverlay: View? = null
    private var splashStart: Runnable? = null
    private var splashAnim: ValueAnimator? = null

    /** Android 12+: tiene la splash di sistema per SPLASH_HOLD_MS e poi la fa uscire con l'animazione unica. */
    private fun prepareSystemSplashExit(coldStart: Boolean) {
        splashScreen.setOnExitAnimationListener { sv ->
            val icon: View? = sv.iconView
            playSplashExit(sv, icon, if (coldStart) SPLASH_HOLD_MS else 0L) {
                try { sv.remove() } catch (_: Exception) {}
            }
        }
    }

    /** Android 8–11: overlay a tutta finestra, stessa geometria della finestra di avvio (logo 240 dp al centro). */
    private fun showSplashOverlay() {
        val size = px(SPLASH_LOGO_DP)
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_splash_logo)
            setContentDescription(s(R.string.app_name))
            pivotX = size / 2f      // pivot fisso al centro: nessuno "snap" durante l'ingrandimento
            pivotY = size / 2f
        }
        val v = FrameLayout(this).apply {
            setBackgroundColor(kit.bg)
            isClickable = false
            addView(logo, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        }
        // Sulla decorView (tutta la finestra, anche sotto le barre di sistema): il centro coincide con quello della finestra di avvio.
        (window.decorView as ViewGroup).addView(
            v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        splashOverlay = v
        playSplashExit(v, logo, SPLASH_HOLD_MS) {
            splashOverlay = null
            (v.parent as? ViewGroup)?.removeView(v)
        }
    }

    /** L'unica animazione: alpha 1→0 del contenitore e scala 1→1+SPLASH_SCALE del logo, stesso tempo, stesso interpolatore. */
    private fun playSplashExit(container: View, logo: View?, holdMs: Long, onEnd: () -> Unit) {
        val start = Runnable {
            splashStart = null
            if (logo != null && logo.width > 0) { logo.pivotX = logo.width / 2f; logo.pivotY = logo.height / 2f }
            val a = ValueAnimator.ofFloat(0f, 1f)
            a.duration = SPLASH_EXIT_MS
            a.interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)   // decelerazione morbida, nessuna partenza a scatto
            a.addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                container.alpha = 1f - p
                if (logo != null) { logo.scaleX = 1f + SPLASH_SCALE * p; logo.scaleY = 1f + SPLASH_SCALE * p }
            }
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { splashAnim = null; onEnd() }
            })
            splashAnim = a
            a.start()
        }
        splashStart = start
        if (holdMs > 0) ui.postDelayed(start, holdMs) else ui.post(start)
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
        showMessage(s(R.string.msg_usb_attached), false)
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
        applyDx()
    }

    override fun onStop() {
        started = false
        ui.removeCallbacks(loop)
        kit.cancelRepeats()
        logbook.flush()
        feed.stop()   // in background niente rete: gli spot già scaricati restano in memoria
        // L'app in background non deve lasciare la radio con il panorama attivo: chiude il collegamento
        // (invia ZA12;ZP0 e ripristina il baud) e lo riapre al ritorno in primo piano.
        if (link != null) { log("App in background: chiudo il collegamento e lo riapro al ritorno"); reconnectWanted = true; link?.stopLink() }
        super.onStop()
    }

    override fun onDestroy() {
        splashStart?.let { ui.removeCallbacks(it) }
        try { splashAnim?.cancel() } catch (_: Exception) {}
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        feed.stop(clear = true)
        link?.stopLink()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (inFt8) leaveFt8() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
        kit.relayoutPopup()        // menu aperto: si ricalcolano altezza, larghezza e posizione per il nuovo orientamento
        kit.relayoutDialogs()      // schede/dialoghi aperti: si ridimensionano per il nuovo orientamento
    }

    // ------------------------------------------------------------------ viste: creazione
    private fun buildUi() {
        window.statusBarColor = kit.bg; window.navigationBarColor = kit.bg
        kit.cancelText = s(R.string.btn_cancel)

        connectBtn = kit.pill(s(R.string.btn_connect), kit.panel, kit.cyan, 15f).apply {
            setOnClickListener { if (link == null) { reconnectWanted = false; connect() } else disconnect() }
        }
        menuBtn = kit.pill(s(R.string.btn_menu), kit.panel, kit.text, 15f).apply { setOnClickListener { showMenu() } }
        badge = TextView(this).apply {
            setTextColor(kit.dim); textSize = 13f; gravity = Gravity.CENTER_VERTICAL
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }

        // frequenza: tocco = digitazione diretta; il testo si ridimensiona da solo alla larghezza disponibile
        freqView = TextView(this).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); setTextColor(kit.amber); text = "--.---.---"
            gravity = Gravity.CENTER; maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(18, 44, 1, TypedValue.COMPLEX_UNIT_SP)
            setOnClickListener { askFrequency() }
        }
        meterView = TextView(this).apply { setTextColor(kit.dim); textSize = 13f; gravity = Gravity.CENTER; maxLines = 1 }
        minusBtn = kit.pill("−", kit.panel, kit.text, 32f).also { kit.holdRepeat(it, false, { model.canTune }) { nudge(-1) } }
        plusBtn = kit.pill("+", kit.panel, kit.text, 32f).also { kit.holdRepeat(it, false, { model.canTune }) { nudge(1) } }

        // passo di sintonia: scelta con un tocco
        stepIndex = steps.indexOf(prefs.getInt("step", 100)).coerceAtLeast(0)
        stepChips = steps.mapIndexed { i, hz ->
            kit.pill(if (hz >= 1000) "${hz / 1000}k" else "$hz", kit.panel, kit.text, 14f).apply { setOnClickListener { selectStep(i) } }
        }
        stepCaption = kit.label(s(R.string.step_caption), 12f, kit.dim)
        selectStep(stepIndex)

        modeBtn = kit.pill(s(R.string.mode_default) + " ▾", kit.panel, kit.text, 15f).apply { setOnClickListener { chooseMode() } }
        rxBtn = kit.pill("RX/STOP", kit.green, Color.WHITE, 15f).apply {
            setOnClickListener { link?.action(Controls.ACTION_RX_STOP) }
        }
        txBtn = kit.pill("TX", kit.red, Color.WHITE, 16f).apply {
            setOnClickListener { toast(s(R.string.toast_tx_hold)) }
            setOnLongClickListener { link?.action(Controls.ACTION_TX); true }
        }

        statsView = TextView(this).apply { textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(kit.dim) }
        hintView = TextView(this).apply { textSize = 13f; setTextColor(kit.cyan); maxLines = 1; gravity = Gravity.END }
        msgView = TextView(this).apply {
            textSize = 13f; setTextColor(kit.dim); minLines = 1; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }

        scope = ScopeView(this, model).apply {
            palette = prefs.getString("palette", "RAINBOW") ?: "RAINBOW"
            floor = prefs.getFloat("floor", Spectrum.DEFAULT_FLOOR.toFloat()).toDouble()
            ceiling = prefs.getFloat("ceiling", Spectrum.DEFAULT_CEILING.toFloat()).toDouble()
            wfSmooth = prefs.getInt("wf_smooth", 1)
            wfContrast = prefs.getInt("wf_contrast", 1)
            stepHz = { steps[stepIndex] }
            onTune = { tuneTo(it) }
            hintRelease = s(R.string.hint_release); txtNow = s(R.string.spot_now); txtAgo = s(R.string.spot_ago)
            onHint = { h -> hintView.text = h ?: "" }
            // trascinamento: il numero in alto segue il dito in tempo reale, alla radio non parte nulla finché non si rilascia
            onDrag = { f -> dragFreq = if (f != null && model.canTune) f else null; showFrequency() }
            // DX-Cluster: una breve vibrazione quando il dito si aggancia a uno spot
            onSpotLock = { buzz() }
            spotRadiusDp = DX_RADIUS_DP[dxRadius]
            minimumHeight = px(120)
        }
        buildFt8Views()
        arrange()
        enableControls()
    }

    private fun showFrequency() {
        val dragging = dragFreq != null
        freqView.text = Protocol.formatFrequency(dragFreq ?: model.shownFrequency)
        freqView.setTextColor(when { model.transmitting -> Color.rgb(255, 80, 80); dragging -> kit.cyan; else -> kit.amber })
    }

    private fun arrange() { if (inFt8) arrangeFt8() else arrangeMain() }

    /**
     * Schermata principale. Verticale: scope grande e comandi in basso a portata di pollice. Orizzontale: scope a
     * sinistra a tutta altezza, pannello comandi a destra (scorrevole se lo schermo è molto basso).
     */
    private fun arrangeMain() = with(kit) {
        val gap = px(8); val small = px(6)
        val topH = h(44); val tuneH = h(if (compact) 56 else 68); val chipH = h(44); val actH = h(if (compact) 48 else 56)
        val side = h(if (compact) 60 else 72)
        val land = landscape

        val topBar = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            if (land) {
                addView(connectBtn.free(), lp(0, topH, 1f, r = gap)); addView(menuBtn.free(), lp(0, topH, 1f))
            } else {
                addView(connectBtn.free(), lp(h(120), topH))
                addView(badge.free(), lp(0, MATCH, 1f, l = gap, r = gap)); addView(menuBtn.free(), lp(h(104), topH))
            }
        }
        val freqBox = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            addView(freqView.free(), lp(MATCH, WRAP)); addView(meterView.free(), lp(MATCH, WRAP))
        }
        val tuneRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(minusBtn.free(), lp(side, tuneH)); addView(freqBox, lp(0, WRAP, 1f, l = small, r = small)); addView(plusBtn.free(), lp(side, tuneH))
        }
        val chipsRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((i, c) in stepChips.withIndex()) addView(c.free(), lp(0, chipH, 1f, r = if (i == stepChips.size - 1) 0 else small))
        }
        val actionRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(modeBtn.free(), lp(0, actH, 0.8f, r = gap)); addView(rxBtn.free(), lp(0, actH, 1f, r = gap)); addView(txBtn.free(), lp(0, actH, 1f))
        }
        val infoRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(msgView.free(), lp(0, WRAP, 1f, r = gap)); addView(hintView.free(), lp(WRAP, WRAP, r = gap))
            addView(ft8Track.chip.free(), lp(WRAP, h(if (compact) 30 else 34), r = gap))
            addView(logbook.quickButton.free(), lp(h(64), h(if (compact) 30 else 34)))
        }

        val root = LinearLayout(this@MainActivity).apply { setBackgroundColor(bg); setPadding(gap, gap, gap, gap) }
        if (!land) {
            root.orientation = LinearLayout.VERTICAL
            root.addView(topBar, lp(MATCH, WRAP))
            root.addView(tuneRow, lp(MATCH, WRAP, t = gap))
            root.addView(scope.free(), lp(MATCH, 0, 1f, t = gap, b = small))
            root.addView(logbook.panel.free(), lp(MATCH, WRAP, b = small))
            root.addView(infoRow, lp(MATCH, WRAP))
            root.addView(chipsRow, lp(MATCH, WRAP, t = small))
            root.addView(actionRow, lp(MATCH, WRAP, t = gap))
        } else {
            root.orientation = LinearLayout.HORIZONTAL
            val left = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(scope.free(), lp(MATCH, 0, 1f)); addView(logbook.panel.free(), lp(MATCH, WRAP, t = small))
                addView(infoRow, lp(MATCH, WRAP, t = small))
            }
            val panelCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(topBar, lp(MATCH, WRAP))
                addView(badge.free(), lp(MATCH, WRAP, t = small))
                addView(tuneRow, lp(MATCH, WRAP, t = gap))
                addView(stepCaption.free(), lp(MATCH, WRAP, t = gap, b = px(2)))
                addView(chipsRow, lp(MATCH, WRAP))
                addView(actionRow, lp(MATCH, WRAP, t = gap))
            }
            val sidePx = (screenW * 0.38f).toInt().coerceIn(px(270), px(400))
            root.addView(left, lp(0, MATCH, 1f))
            root.addView(ScrollView(this@MainActivity).apply { isFillViewport = true; addView(panelCol) }, lp(sidePx, MATCH, l = gap))
        }
        logbook.relayout()
        setContentView(root)
    }

    private fun selectStep(i: Int) {
        stepIndex = i
        prefs.edit().putInt("step", steps[i]).apply()
        for ((n, c) in stepChips.withIndex()) {
            val on = n == i
            c.background = kit.shape(if (on) kit.amber else kit.panel); c.setTextColor(if (on) kit.dark else kit.text)
        }
    }

    private fun updateModeButton() {
        val name = Controls.MODE_CHOICES.getOrNull(modeIndex)?.substringBefore(" ") ?: s(R.string.mode_default)
        modeBtn.text = "$name ▾"
    }

    private fun chooseMode() {
        if (link == null || !model.remoteReady) return
        kit.chooser(s(R.string.mode_default), Controls.MODE_CHOICES, modeIndex) { pos ->
            modeIndex = pos; updateModeButton()
            link?.setting(0, pos); model.settingPending[0] = monotonic() + 1.0
        }
    }

    // ------------------------------------------------------------------ menu (funzioni secondarie)
    private fun showMenu() {
        val on = link != null && model.connected
        kit.popupMenu(menuBtn, listOf(
            UiKit.MenuEntry(s(R.string.menu_controls), s(R.string.menu_controls_s), on && model.remoteReady) { showControls() },
            UiKit.MenuEntry(s(R.string.menu_ft8), s(R.string.menu_ft8_s)) { showFt8() },
            UiKit.MenuEntry(s(R.string.menu_dx), if (dxOn) s(R.string.menu_dx_on, filterTitle(dxFilter)) else s(R.string.menu_dx_off)) { showDxCluster() },
            UiKit.MenuEntry(s(R.string.menu_logbook), logbook.summary()) { logbook.showScreen() },
            UiKit.MenuEntry(s(R.string.menu_wf), s(R.string.menu_wf_s)) { showDisplay() },
            UiKit.MenuEntry(s(R.string.menu_log), s(R.string.menu_log_s)) { showLog() },
            UiKit.MenuEntry(s(R.string.menu_lang), s(R.string.menu_lang_s)) { chooseLanguage() },
        ))
    }

    // ------------------------------------------------------------------ lingua
    private fun chooseLanguage() {
        val codes = listOf(Lang.IT, Lang.EN, Lang.RU)
        kit.chooser(s(R.string.lang_title), listOf(s(R.string.lang_it), s(R.string.lang_en), s(R.string.lang_ru)), codes.indexOf(lang.code).coerceAtLeast(0)) { i ->
            val c = codes[i]
            if (c != lang.code) applyLanguage(c)
        }
    }

    /**
     * Cambio lingua al volo: si ricostruiscono le viste (niente recreate(): chiuderebbe il collegamento USB).
     * Logbook, menu e dialoghi si rileggono dalle risorse della nuova lingua.
     */
    private fun applyLanguage(c: String) {
        logbook.flush(); logbookInst = null
        lang.set(c)
        controlsCard?.dismiss()
        buildUi()
        badge.text = statusFn()
        msgView.text = ""; msgAt = 0.0
        updateModeButton(); recomputeSpots(); refreshFolderLabel(); enableControls()
        log("Lingua: $c")
    }

    // ------------------------------------------------------------------ DX-Cluster
    /** Avvia o ferma il download in base a ON/OFF e all'app in primo piano; poi aggiorna gli spot mostrati. */
    private fun applyDx() {
        if (dxOn && started) feed.start(dxFilter.sources) else feed.stop(clear = !dxOn)
        recomputeSpots()
    }

    /** Ricalcola gli spot da mostrare (tipo ed età) e li passa allo scope. Solo thread UI. */
    private fun recomputeSpots() {
        dxVisAt = monotonic()
        // i propri spot (dal «Mio nominativo» del Logbook) non si mostrano né si agganciano né si propongono: vale solo qui,
        // l'invio del self-spot non passa da questa lista
        scope.spots = if (dxOn) Spots.withoutOwn(
            Spots.visible(feed.snapshot(), dxFilter, dxAgeMin * 60L, System.currentTimeMillis() / 1000), logbook.myCall()
        ) else emptyList()
        refreshDxStatus()
        // la mancanza di rete si segnala una volta sola, e solo se non c'è nulla da mostrare
        val st = if (dxOn) feed.statuses() else emptyList()
        val ok: Boolean? = if (st.isEmpty() || st.any { it.ok == null }) null else st.any { it.ok == true }
        if (ok == false && dxWasOk != false && scope.spots.isEmpty()) showMessage(s(R.string.dx_net_down), true)
        dxWasOk = ok
    }

    /** Breve vibrazione quando il dito si aggancia a uno spot (se attiva nelle impostazioni DX-Cluster). */
    private fun buzz() {
        if (!prefs.getBoolean("dx_vibrate", true)) return
        try {
            @Suppress("DEPRECATION")
            val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (v.hasVibrator()) v.vibrate(VibrationEffect.createOneShot(28, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) { }
    }

    private fun setDx(on: Boolean) {
        prefs.edit().putBoolean("dx_on", on).apply()
        dxWasOk = null
        applyDx()
    }

    private fun setDxFilter(f: SpotFilter) {
        prefs.edit().putString("dx_filter", f.key).apply()
        if (dxOn && started) feed.start(f.sources)   // le sorgenti nuove si scaricano subito
        recomputeSpots()
    }

    private fun refreshDxStatus() {
        val tv = dxStatusView ?: return
        if (!dxOn) { tv.text = ""; return }
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val sb = StringBuilder()
        for (st in feed.statuses()) {
            sb.append(st.source.label.padEnd(8))
            when (st.ok) {
                null -> sb.append(s(R.string.dxs_wait))
                true -> sb.append(s(R.string.dxs_ok, st.count, fmt.format(Date(st.atMs))))
                false -> sb.append(s(R.string.dxs_err, tr(st.error ?: s(R.string.dxs_error_default)))).append(if (st.count > 0) " " + s(R.string.dxs_using, st.count) else "")
            }
            sb.append('\n')
        }
        sb.append("\n").append(s(R.string.dxs_on_wf, scope.spots.size, dxAgeMin))
        tv.text = sb.toString()
    }

    /** Interruttore grande ON/OFF: tutta la riga è un unico tocco. */
    private fun dxSwitch(onToggle: () -> Unit): View {
        val on = dxOn
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = kit.shape(if (on) kit.green else kit.rowBg, 18); isClickable = true
            setPadding(px(18), px(8), px(14), px(8))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(kit.label(s(R.string.dx_title), 22f, Color.WHITE, true))
                addView(kit.label(s(if (on) R.string.dx_switch_on else R.string.dx_switch_off), 13f, if (on) Color.rgb(205, 230, 215) else kit.dim))
            }, kit.lp(0, kit.WRAP, 1f))
            addView(TextView(this@MainActivity).apply {
                text = s(if (on) R.string.on_label else R.string.off_label); textSize = 20f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                setTextColor(if (on) kit.dark else kit.dim)
                background = kit.rounded(if (on) kit.okColor else kit.panel, 24, if (on) 0 else kit.panelHi)
            }, kit.lp(kit.h(88), kit.h(46)))
            setOnClickListener { setDx(!dxOn); onToggle() }
        }
    }

    /** Voce a scelta singola con titolo e descrizione; quella selezionata è in ambra. */
    private fun dxOption(title: String, sub: String, selected: Boolean, onClick: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            background = kit.shape(if (selected) kit.amber else kit.panel, 14); isClickable = true
            setPadding(px(16), px(6), px(16), px(6))
            addView(kit.label(if (selected) "✓  $title" else title, 16f, if (selected) kit.dark else kit.text, true))
            addView(kit.label(sub, 12f, if (selected) Color.rgb(60, 45, 10) else kit.dim))
            setOnClickListener { onClick() }
        }

    /** Riga con titolo e selettore a segmenti. */
    private fun dxChoiceRow(title: String, names: List<String>, selected: Int, onPick: (Int) -> Unit): View {
        val box = rowBox(title)
        var highlight: (Int) -> Unit = {}
        val (seg, select) = kit.segmented(names) { i -> onPick(i); highlight(i) }
        highlight = select
        select(selected)
        box.addView(seg, kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        return box
    }

    private fun showDxCluster() {
        val card = kit.Card(s(R.string.dx_title), s(R.string.dx_sub))
        dxCard = card
        val gap = kit.lp(kit.MATCH, kit.WRAP, t = px(10))
        fun fill() {
            card.body.removeAllViews()
            dxStatusView = null
            card.add(dxSwitch { fill() }, kit.lp(kit.MATCH, kit.h(76), t = px(4)))
            if (!dxOn) {
                card.add(kit.label(s(R.string.dx_off_note), 13f, kit.dim), gap)
                return
            }
            section(card.body, s(R.string.dx_sec_which))
            for (f in SpotFilter.entries) {
                card.add(dxOption(filterTitle(f), filterSub(f), f == dxFilter) { setDxFilter(f); fill() }, kit.lp(kit.MATCH, kit.h(58), t = px(6)))
            }
            section(card.body, s(R.string.dx_sec_lock), s(R.string.dx_sec_lock_h))
            card.add(dxChoiceRow(s(R.string.dx_vibrate), listOf(s(R.string.off_label), s(R.string.on_label)), if (prefs.getBoolean("dx_vibrate", true)) 1 else 0) {
                prefs.edit().putBoolean("dx_vibrate", it == 1).apply(); if (it == 1) buzz()
            }, kit.lp(kit.MATCH, kit.WRAP))
            card.add(dxChoiceRow(s(R.string.dx_radius), listOf(s(R.string.dx_rad_0), s(R.string.dx_rad_1), s(R.string.dx_rad_2)), dxRadius) {
                prefs.edit().putInt("dx_radius", it).apply(); scope.spotRadiusDp = DX_RADIUS_DP[it]
            }, gap)
            section(card.body, s(R.string.dx_sec_recent), s(R.string.dx_sec_recent_h))
            card.add(dxChoiceRow(s(R.string.dx_maxage), DX_AGES.map { s(R.string.dx_age_fmt, it) }, DX_AGES.indexOf(dxAgeMin).coerceAtLeast(1)) {
                prefs.edit().putInt("dx_age", DX_AGES[it]).apply(); recomputeSpots()
            }, kit.lp(kit.MATCH, kit.WRAP))
            section(card.body, s(R.string.dx_sec_status))
            val st = TextView(this).apply {
                typeface = Typeface.MONOSPACE; textSize = 12f; setTextColor(kit.text); setTextIsSelectable(true)
                background = kit.rounded(kit.rowBg, 12); setPadding(px(12), px(10), px(12), px(10))
            }
            dxStatusView = st
            card.add(st, kit.lp(kit.MATCH, kit.WRAP))
            card.add(kit.pill(s(R.string.dx_refresh), kit.panel, kit.cyan, 16f).apply {
                setOnClickListener { if (!feed.refreshNow()) toast(s(R.string.toast_wait)) else toast(s(R.string.toast_refreshing)) }
            }, kit.lp(kit.MATCH, kit.h(50), t = px(8)))
            card.add(kit.label(s(R.string.dx_foot, SpotFeed.REFRESH_SECONDS.toInt()), 11f, kit.dim), gap)
            refreshDxStatus()
        }
        fill()
        card.button(s(R.string.btn_close), kit.amber, kit.dark).onDismiss { dxCard = null; dxStatusView = null }.show()
    }

    /** Livelli min/max del grafico e tavolozza dei colori. */
    private fun showDisplay() {
        var fl = scope.floor.toInt(); var ce = scope.ceiling.toInt()
        fun applyLimits() {
            val (f, c) = Spectrum.parseLimits(fl.toString(), ce.toString())
            scope.floor = f; scope.ceiling = c
            prefs.edit().putFloat("floor", f.toFloat()).putFloat("ceiling", c.toFloat()).apply()
        }
        val card = kit.Card(s(R.string.wf_title), s(R.string.wf_sub))
        card.add(kit.label(s(R.string.wf_intro), 13f, kit.dim))
        val minRow = NumRow(s(R.string.wf_min), { 81 }, { "${-140 + it} dB" }) { fl = -140 + it; applyLimits() }
        minRow.set(fl + 140)
        val maxRow = NumRow(s(R.string.wf_max), { 101 }, { "${-100 + it} dB" }) { ce = -100 + it; applyLimits() }
        maxRow.set(ce + 100)
        card.add(minRow.view, kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
        card.add(maxRow.view, kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
        card.add(dxChoiceRow(s(R.string.wf_smooth), listOf(R.string.wf_smooth_0, R.string.wf_smooth_1, R.string.wf_smooth_2).map { s(it) }, scope.wfSmooth) {
            scope.wfSmooth = it; prefs.edit().putInt("wf_smooth", it).apply()
        }, kit.lp(kit.MATCH, kit.WRAP, t = px(14)))
        card.add(dxChoiceRow(s(R.string.wf_contrast), listOf(R.string.wf_contrast_0, R.string.wf_contrast_1, R.string.wf_contrast_2).map { s(it) }, scope.wfContrast) {
            scope.wfContrast = it; prefs.edit().putInt("wf_contrast", it).apply()
        }, kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
        val names = Spectrum.PALETTES.keys.toList()
        val paletteBtn = kit.pill(s(R.string.wf_colors, scope.palette), kit.rowBg, kit.text, 16f)
        paletteBtn.setOnClickListener {
            kit.chooser(s(R.string.wf_colors_t), names, names.indexOf(scope.palette)) { i ->
                scope.palette = names[i]; prefs.edit().putString("palette", names[i]).apply()
                paletteBtn.text = s(R.string.wf_colors, names[i])
            }
        }
        card.add(paletteBtn, kit.lp(kit.MATCH, kit.h(52), t = px(14)))
        card.button(s(R.string.wf_defaults), dismiss = false) {
            scope.floor = Spectrum.DEFAULT_FLOOR; scope.ceiling = Spectrum.DEFAULT_CEILING
            prefs.edit().putFloat("floor", Spectrum.DEFAULT_FLOOR.toFloat()).putFloat("ceiling", Spectrum.DEFAULT_CEILING.toFloat()).apply()
            fl = scope.floor.toInt(); ce = scope.ceiling.toInt(); minRow.set(fl + 140); maxRow.set(ce + 100)
        }.button(s(R.string.btn_close), kit.amber, kit.dark).show()
    }

    /**
     * Riga di regolazione numerica: titolo + valore, barra, pulsanti − / + grandi (un passo per tocco, tenendo premuto
     * scorrono sempre più in fretta) e, per le scale lunghe, pulsanti per salti di 5 e 10 passi.
     */
    private inner class NumRow(title: String, val positions: () -> Int, val textOf: (Int) -> String, val onUser: (Int) -> Unit) {
        val value = kit.label("", 19f, kit.amber, true).apply { gravity = Gravity.END }
        val bar = SeekBar(this@MainActivity)
        var touching = false
        val view = LinearLayout(this@MainActivity)

        init {
            bar.max = positions() - 1
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { value.text = textOf(p); if (user) onUser(p) }
                override fun onStartTrackingTouch(s: SeekBar) { touching = true }
                override fun onStopTrackingTouch(s: SeekBar) { touching = false }
            })
            val minus = kit.pill("−", kit.panel, kit.text, 28f).also { kit.holdRepeat(it, true) { step(-1) } }
            val plus = kit.pill("+", kit.panel, kit.text, 28f).also { kit.holdRepeat(it, true) { step(1) } }
            view.orientation = LinearLayout.VERTICAL
            view.background = kit.rounded(kit.rowBg, 14)
            view.setPadding(px(12), px(10), px(12), px(12))
            view.addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(kit.label(title, 15f, kit.text), kit.lp(0, kit.WRAP, 1f)); addView(value, kit.lp(kit.WRAP, kit.WRAP))
            })
            view.addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(minus, kit.lp(kit.h(56), kit.h(52)))
                addView(bar, kit.lp(0, kit.h(52), 1f, l = px(6), r = px(6)))
                addView(plus, kit.lp(kit.h(56), kit.h(52)))
            }, kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
            val n = positions()
            if (n > 30) {
                val (small, big) = if (n > 200) 10 to 50 else 5 to 10
                view.addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    for ((i, d) in listOf(-big, -small, small, big).withIndex()) {
                        addView(kit.pill(if (d > 0) "+$d" else "−${-d}", kit.panel, kit.text, 14f).apply {
                            setOnClickListener { step(d) }
                        }, kit.lp(0, kit.h(44), 1f, r = if (i == 3) 0 else px(6)))
                    }
                }, kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
            }
        }

        fun step(d: Int) {
            val p = (bar.progress + d).coerceIn(0, positions() - 1)
            if (p == bar.progress) return
            bar.progress = p; value.text = textOf(p); onUser(p)
        }

        /** Aggiorna la vista senza inviare nulla. */
        fun set(p: Int) {
            val mx = positions() - 1
            if (bar.max != mx) bar.max = mx
            val q = p.coerceIn(0, mx)
            if (bar.progress != q) bar.progress = q
            value.text = textOf(q)
        }
    }


    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    /** [sticky]: il messaggio non scompare da solo (errori di collegamento). */
    private fun showMessage(text: String, warn: Boolean, sticky: Boolean = false) {
        msgView.setTextColor(if (warn) kit.amber else kit.dim)
        msgView.text = text; msgAt = if (sticky) 0.0 else monotonic()
        if (inFt8) ft8Say(text, if (warn) kit.amber else kit.dim)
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
            typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(kit.text); setTextIsSelectable(true)
            setPadding(px(4), px(4), px(4), px(4))
        }
        val card = kit.Card(s(R.string.log_title), s(R.string.log_file, logFile.name), tall = true)
        card.header.addView(statsView.apply { (parent as? ViewGroup)?.removeView(this) }, kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
        card.add(tv)
        logView = tv; logScroll = card.scroll; logCard = card
        card.button(s(R.string.log_copy), dismiss = false) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("G106 Scope log", logLines.joinToString("\n")))
            toast(s(R.string.toast_log_copied))
        }.button(s(R.string.log_clear), dismiss = false) { logLines.clear(); renderLog() }
            .button(s(R.string.btn_close), kit.amber, kit.dark)
            .onDismiss { logCard = null; logView = null; logScroll = null }.show()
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
            statsView.text = s(R.string.stats_line, "%.0f".format(Locale.US, (st.frames - sFrames) / dt),
                "%.1f".format(Locale.US, (st.bytesIn - sBytes) / dt / 1000.0), st.badPackets, st.ignored, st.resyncs, st.baud)
        }
        sAt = now; sFrames = st.frames; sBytes = st.bytesIn
    }

    private fun setStatus(f: () -> String) { statusFn = f; badge.text = f() }

    private fun enableControls() {
        val on = link != null && model.connected
        val ctl = on && model.remoteReady
        kit.setOn(rxBtn, ctl); kit.setOn(txBtn, ctl && !model.journalBusy); kit.setOn(modeBtn, ctl)
        // −/+ restano cliccabili (mostrano il motivo del blocco) ma si attenuano quando la sintonia non è consentita
        val tune = model.canTune
        minusBtn.alpha = if (tune) 1f else 0.45f; plusBtn.alpha = minusBtn.alpha
        connectBtn.text = s(if (link == null) R.string.btn_connect else R.string.btn_disconnect)
        if (link != null) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (inFt8) updateFt8Buttons()
    }

    // ------------------------------------------------------------------ sintonia
    private fun tuneTo(hz: Int) {
        if (!model.requestTune(hz, monotonic()))
            showMessage(s(R.string.tune_na), true)
    }

    private fun nudge(dir: Int) {
        if (!model.nudge(dir, steps[stepIndex], monotonic()))
            showMessage(s(R.string.tune_na), true)
    }

    private fun askFrequency() {
        if (!model.canTune) { showMessage(s(R.string.tune_na2), true); return }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE; setSingleLine(); textSize = 26f; typeface = Typeface.MONOSPACE
            setTextColor(kit.amber); gravity = Gravity.CENTER; background = kit.rounded(kit.rowBg, 14)
            setText(Protocol.formatFrequency(model.shownFrequency)); selectAll()
        }
        val card = kit.Card(s(R.string.freq_title), s(R.string.freq_sub))
        card.add(input, kit.lp(kit.MATCH, kit.h(64)))
        card.button(s(R.string.btn_cancel)).button(s(R.string.freq_tune), kit.amber, kit.dark) {
            try { tuneTo(Protocol.parseFrequency(input.text.toString())) }
            catch (e: IllegalArgumentException) { showMessage(s(R.string.err_freq), true) }
        }.show()
        card.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        input.requestFocus()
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
                probeTx(now); txProbe.onFrame(it, now)
            }
            model.tick(now)
            probeTx(now)
            model.dueTune(now)?.let { lastTuneSentAt = now; link?.tune(it) }
            if (now - uiAt >= 0.1) { uiAt = now; refreshUi(now) }
            if (!inFt8) scope.invalidate()
            if (started) ui.postDelayed(this, 16)
        }
    }

    /** Aggiorna la sonda TX (scrive nel log inizio, rapporto e fine della trasmissione) e passa lo stato allo scope. */
    private fun probeTx(now: Double) {
        for (line in txProbe.update(model.connected && model.transmitting, now)) log(line)
        scope.txState = txProbe.state
    }

    private fun refreshUi(now: Double) {
        showFrequency()
        meterView.text = model.lastFrame?.let { "S %.1f%s".format(Locale.US, it.meter, if (model.transmitting) " · TX" else "") } ?: ""
        val shownMode = model.values?.get(0) ?: model.mode
        val pending = model.settingPending[0]
        if ((pending == null || pending < now) && shownMode in 0 until Controls.MODE_CHOICES.size && modeIndex != shownMode) {
            modeIndex = shownMode; updateModeButton()
        }
        if (msgAt > 0 && now - msgAt > 12) { msgView.text = ""; msgAt = 0.0 }
        if (dxOn && now - dxVisAt > 20) recomputeSpots()   // gli spot invecchiano anche senza nuovi download
        if (controlsCard != null) refreshControls(now)
        refreshStats(now)
        enableControls()
        // Logbook: all'inizio di ogni trasmissione (RX -> TX) può aprirsi il pannello rapido; poi aggiorna frequenza e modo mostrati
        val tx = model.connected && model.transmitting
        if (tx && !wasTx) logbook.onTxStart()
        wasTx = tx
        logbook.tick()
        ft8Track.tick(logHost.dialHz(), tx)
    }

    // ------------------------------------------------------------------ USB e collegamento
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION ->
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) { log("Permesso USB concesso"); connect() }
                    else { log("Permesso USB negato"); showMessage(s(R.string.msg_usb_denied), true) }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val gone = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    log("USB scollegato: ${gone?.let { describeDevice(it) } ?: "?"}")
                    if (gone != null && gone.deviceName == device?.deviceName && link != null) {
                        showMessage(s(R.string.msg_usb_unplugged), true, sticky = true); reconnectWanted = false; link?.stopLink()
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
        if (driver == null) { setStatus { s(R.string.st_nousb) }; showMessage(s(R.string.msg_no_cable), true); return }
        val dev = driver.device
        log("Dispositivo: ${describeDevice(dev)} · driver ${driver.javaClass.simpleName} · porte ${driver.ports.size}")
        if (!usb.hasPermission(dev)) {
            log("Richiedo il permesso USB")
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            setStatus { s(R.string.st_usbperm) }; usb.requestPermission(dev, pi); return
        }
        val conn = usb.openDevice(dev)
        if (conn == null) { showMessage(s(R.string.msg_usb_open_fail), true); return }
        val port = driver.ports.firstOrNull()
        if (port == null) { conn.close(); showMessage(s(R.string.msg_usb_noport), true); return }
        device = dev; lastError = null; baudText = ""
        model.history.clear(); msgView.text = ""; sAt = 0.0
        log("Apro la porta a $BASE_BAUD baud")
        lateinit var l: RadioLink
        l = RadioLink(BASE_BAUD, { UsbSerialLink(port, conn, BASE_BAUD) }) { e -> ui.post { onEvent(l, e) } }
        link = l
        setStatus { s(R.string.st_connecting) }; l.start()
        enableControls()
    }

    private fun disconnect() { reconnectWanted = false; link?.stopLink(); setStatus { s(R.string.st_closing) } }

    private fun onEvent(src: RadioLink, e: RadioEvent) {
        if (src !== link) return
        val now = monotonic()
        when (e) {
            is RadioEvent.Status -> { val st = e.text; setStatus { tr(st) }; log(e.text) }
            is RadioEvent.Warning -> { showMessage(tr(e.text), true); log("AVVISO: ${e.text}") }
            is RadioEvent.Diag -> log(e.text)
            is RadioEvent.Error -> {
                // motivo esatto della disconnessione: prima riga a schermo (fissa), testo completo nel Log
                lastError = e.text
                showMessage(s(R.string.msg_err_details, tr(e.text.lineSequence().first())), true, sticky = true)
                log("ERRORE: ${e.text}")
            }
            is RadioEvent.Baud -> { baudText = " · ${e.baud} baud"; if (model.connected) { val b = baudText; setStatus { s(R.string.st_connected) + b } }; log("Velocita' del collegamento: ${e.baud} baud") }
            is RadioEvent.Connected -> {
                if (!model.connected) { model.onConnected(now); log("Panorama attivo (max ${e.maxFps} quadri/s)") }
                val b = baudText; setStatus { s(R.string.st_connected) + b }
            }
            is RadioEvent.Radio -> model.onRadio(e.frequency, e.mode, e.flags, now)
            is RadioEvent.Settings -> model.onSettings(e.values)
            is RadioEvent.Text -> { texts[e.ident] = e.text; textEdits[e.ident]?.let { if (!it.hasFocus()) it.setText(e.text) } }
            is RadioEvent.Ack -> {}
            is RadioEvent.JournalDone -> { model.journalBusy = false; log("Giornale: ${e.message}"); journalFinished(true, tr(e.message)) }
            is RadioEvent.JournalError -> { model.journalBusy = false; log("Giornale, errore: ${e.message}"); journalFinished(false, tr(e.message)) }
            RadioEvent.Closed -> {
                lastStats = src.stats()
                link = null; model.onClosed()
                val wasErr = lastError != null; setStatus { s(if (wasErr) R.string.st_disconnected else R.string.st_idle) }
                log("Collegamento chiuso" + lastStats?.let { " · rx ${it.bytesIn} B, quadri ${it.frames}, ignorate ${it.ignored}, scartati ${it.badPackets}, resync ${it.resyncs}" }.orEmpty())
                controlsCard?.dismiss()
                if (journalAction != null) journalFinished(false, s(R.string.j_closed))
                if (reconnectWanted && started) { reconnectWanted = false; connect() }
            }
        }
        enableControls()
    }

    // ------------------------------------------------------------------ Controlli radio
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

    private fun sendSetting(c: Control, raw: Int) {
        link?.setting(c.id, raw); model.settingPending[c.id] = monotonic() + 1.0
    }

    private fun showControls() {
        if (!model.remoteReady) return
        val groups = Controls.GROUPS.keys.toList()
        val tabs = groups + listOf(s(R.string.tab_actions), s(R.string.tab_texts))
        val card = kit.Card(s(R.string.ctl_title), s(R.string.ctl_sub), tall = true)
        controlsCard = card
        controlsTab = controlsTab.coerceIn(0, tabs.size - 1)

        // schede in alto (scorrevoli di lato sugli schermi stretti)
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tabButtons = ArrayList<Button>()
        fun fillTab(i: Int) {
            controlsTab = i
            for ((n, b) in tabButtons.withIndex()) {
                val on = n == i
                b.background = kit.shape(if (on) kit.amber else kit.panel); b.setTextColor(if (on) kit.dark else kit.text)
            }
            card.body.removeAllViews(); rows.clear(); textEdits.clear()
            when {
                i < groups.size -> buildGroupTab(card.body, groups[i])
                i == groups.size -> buildActionsTab(card.body)
                else -> buildTextsTab(card.body)
            }
            card.scroll.scrollTo(0, 0)
            refreshControls(monotonic(), force = true)
        }
        for ((i, t) in tabs.withIndex()) {
            val b = kit.pill(t, kit.panel, kit.text, 15f).apply { setOnClickListener { fillTab(i) } }
            tabButtons.add(b)
            tabRow.addView(b, kit.lp(kit.WRAP, kit.h(46), r = px(6)).apply { width = maxOf(kit.h(72), (t.length * 10 + 36) * px(1)) })
        }
        card.header.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabRow) },
            kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.button(s(R.string.btn_close), kit.amber, kit.dark).onDismiss { controlsCard = null; rows.clear(); textEdits.clear() }.show()
        fillTab(controlsTab)
    }

    private fun gapParams() = kit.lp(kit.MATCH, kit.WRAP, t = px(10))

    private fun buildGroupTab(col: LinearLayout, group: String) {
        if (group == "VFO") {
            col.addView(actionRow(listOf(s(R.string.band_prev) to Controls.ACTION_PREV_BAND, s(R.string.band_next) to Controls.ACTION_NEXT_BAND)), kit.lp(kit.MATCH, kit.WRAP))
        }
        for (c in Controls.GROUPS[group].orEmpty()) col.addView(controlRow(c), gapParams())
    }

    /** Sceglie il tipo di riga più comodo al tocco: segmenti (≤5 voci), elenco con ◀ ▶ (molte voci) o barra con − / +. */
    private fun controlRow(c: Control): View {
        val names = c.names
        return when {
            names.isNotEmpty() && names.size <= 5 && c.id != 6 -> segmentRow(c)
            names.isNotEmpty() || c.id == 6 -> pickerRow(c)
            else -> numberRow(c)
        }
    }

    private fun rowBox(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = kit.rounded(kit.rowBg, 14); setPadding(px(12), px(10), px(12), px(12))
        addView(kit.label(title, 15f, kit.text))
    }

    private fun numberRow(c: Control): View {
        val row = NumRow(ctlLabel(c), { effective(c).positions }, { p -> effective(c).let { it.text(rawOf(it, p)) } }) { p ->
            sendSetting(c, rawOf(effective(c), p))
        }
        rows.add(CRow(c, { raw -> row.set(progressOf(effective(c), raw)) }, { row.touching }))
        return row.view
    }

    private fun segmentRow(c: Control): View {
        val box = rowBox(ctlLabel(c))
        var highlight: (Int) -> Unit = {}
        val (seg, select) = kit.segmented(c.names) { i -> sendSetting(c, rawOf(effective(c), i)); highlight(i) }
        highlight = select
        box.addView(seg, kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        rows.add(CRow(c, { raw -> select(progressOf(effective(c), raw)) }, { false }))
        return box
    }

    private fun pickerRow(c: Control): View {
        val box = rowBox(ctlLabel(c))
        var cur = 0
        fun namesOf(e: Control) = if (e.names.isNotEmpty()) e.names else (0 until e.positions).map { e.text(rawOf(e, it)) }
        val center = kit.pill("", kit.panel, kit.amber, 17f)
        fun setIdx(i: Int, user: Boolean) {
            val e = effective(c); val n = namesOf(e)
            cur = i.coerceIn(0, n.size - 1); center.text = n[cur] + "  ▾"
            if (user) sendSetting(c, rawOf(e, cur))
        }
        val prev = kit.pill("◀", kit.panel, kit.text, 20f).also { kit.holdRepeat(it, true) { setIdx(cur - 1, true) } }
        val next = kit.pill("▶", kit.panel, kit.text, 20f).also { kit.holdRepeat(it, true) { setIdx(cur + 1, true) } }
        center.setOnClickListener { kit.chooser(ctlLabel(c), namesOf(effective(c)), cur) { setIdx(it, true) } }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(prev, kit.lp(kit.h(56), kit.h(52))); addView(center, kit.lp(0, kit.h(52), 1f, l = px(6), r = px(6))); addView(next, kit.lp(kit.h(56), kit.h(52)))
        }, kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        rows.add(CRow(c, { raw -> setIdx(progressOf(effective(c), raw), false) }, { false }))
        return box
    }

    /** Riga di pulsanti-azione (ZA<n>). */
    private fun actionRow(list: List<Pair<String, Int>>, fill: Int = kit.panel): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for ((i, p) in list.withIndex()) {
            addView(kit.pill(p.first, fill, kit.text, 15f).apply { setOnClickListener { link?.action(p.second) } },
                kit.lp(0, kit.h(52), 1f, r = if (i == list.size - 1) 0 else px(8)))
        }
    }

    private fun section(col: LinearLayout, title: String, hint: String? = null) {
        col.addView(kit.label(title, 16f, kit.cyan, true), kit.lp(kit.MATCH, kit.WRAP, t = px(14), b = px(4)))
        if (hint != null) col.addView(kit.label(hint, 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, b = px(6)))
    }

    private fun confirmAction(title: String, message: String, label: String, id: Int) {
        kit.Card(title, null, titleColor = kit.amber).add(kit.label(message, 15f, kit.text))
            .button(s(R.string.btn_cancel)).button(label, kit.amber, kit.dark) { link?.action(id) }.show()
    }

    private fun buildActionsTab(col: LinearLayout) {
        section(col, s(R.string.act_sec_mem), s(R.string.act_sec_mem_h))
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(kit.pill(s(R.string.act_save_set), kit.panel, kit.text, 15f).apply {
                setOnClickListener {
                    confirmAction(s(R.string.act_save_set_t), s(R.string.act_save_set_m),
                        s(R.string.act_save), Controls.ACTION_SAVE_SETTINGS)
                }
            }, kit.lp(0, kit.h(56), 1f, r = px(8)))
            addView(kit.pill(s(R.string.act_save_mem), kit.panel, kit.text, 15f).apply {
                setOnClickListener {
                    confirmAction(s(R.string.act_save_mem_t), s(R.string.act_save_mem_m),
                        s(R.string.act_save), Controls.ACTION_SAVE_MEMORY)
                }
            }, kit.lp(0, kit.h(56), 1f))
        })
        section(col, s(R.string.act_sec_cw), s(R.string.act_sec_cw_h))
        col.addView(actionRow(listOf("CQ" to Controls.ACTION_CQ, "CALL" to Controls.ACTION_CALL, "REPLY" to Controls.ACTION_REPLY, "END" to Controls.ACTION_END)))
        section(col, s(R.string.act_sec_beacon))
        col.addView(actionRow(listOf(s(R.string.act_beacon_on) to Controls.ACTION_BEACON_START, s(R.string.act_beacon_off) to Controls.ACTION_BEACON_STOP)))
    }

    private fun buildTextsTab(col: LinearLayout) {
        section(col, s(R.string.txt_sec), s(R.string.txt_sec_h))
        val ascii = InputFilter { src, s, e, _, _, _ -> if ((s until e).all { src[it].code in 32..126 }) null else "" }
        for ((i, f) in Controls.TEXT_FIELDS.withIndex()) {
            val (name, max) = f
            val edit = EditText(this).apply {
                setSingleLine(); filters = arrayOf(InputFilter.LengthFilter(max), ascii); setText(texts[i] ?: ""); hint = name
                setTextColor(kit.text); setHintTextColor(kit.dim); textSize = 16f
                background = kit.rounded(Color.rgb(10, 20, 36), 12); setPadding(px(12), 0, px(12), 0)
            }
            textEdits[i] = edit
            col.addView(kit.label(s(R.string.txt_max, name, max), 13f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(edit, kit.lp(0, kit.h(52), 1f))
                addView(kit.pill(s(R.string.txt_send), kit.amber, kit.dark, 15f).apply {
                    setOnClickListener { link?.text(i, edit.text.toString()); edit.clearFocus(); toast(s(R.string.toast_txt_sent, name)) }
                }, kit.lp(kit.h(84), kit.h(52), l = px(8)))
            })
        }
    }

    private fun refreshControls(now: Double, force: Boolean = false) {
        val v = model.values ?: return
        for (r in rows) {
            val pending = model.settingPending[r.base.id]
            if (!force && (r.touching() || (pending != null && pending > now))) continue
            r.apply(v[r.base.id])
        }
    }

    // ------------------------------------------------------------------ schermata FT8
    private fun buildFt8Views() {
        ft8Back = kit.pill(s(R.string.ft8_back), kit.panel, kit.text, 15f).apply { setOnClickListener { leaveFt8() } }
        ft8Sync = kit.bigButton(s(R.string.ft8_sync_t), s(R.string.ft8_sync_s), Color.rgb(24, 72, 120)) { startSync() }
        ft8Download = kit.bigButton(s(R.string.ft8_dl_t), s(R.string.ft8_dl_s), kit.green) { startDownload() }
        ft8Delete = kit.bigButton(s(R.string.ft8_del_t), s(R.string.ft8_del_s), kit.red) { confirmDelete() }
        ft8Status = kit.label("", 14f, kit.dim)
        ft8FolderView = kit.label("", 13f, kit.dim)
        ft8FolderBtn = kit.pill(s(R.string.ft8_change), kit.panel, kit.cyan, 14f).apply { setOnClickListener { pickFolder() } }
    }

    private fun showFt8() { inFt8 = true; refreshFolderLabel(); arrange(); enableControls() }

    private fun leaveFt8() { inFt8 = false; arrange(); enableControls() }

    private fun arrangeFt8() = with(kit) {
        val gap = px(8)
        val land = landscape
        val btnH = h(if (land) (if (compact) 104 else 130) else 96)
        val root = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(gap, gap, gap, gap) }
        root.addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(ft8Back.free(), lp(h(130), h(46)))
            addView(badge.free(), lp(0, MATCH, 1f, l = gap, r = gap))
            addView(connectBtn.free(), lp(h(120), h(46)))
        }, lp(MATCH, WRAP))

        val content = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(label(s(R.string.ft8_title), 26f, text, true), lp(MATCH, WRAP, t = gap))
        content.addView(label(s(R.string.ft8_intro), 13f, dim),
            lp(MATCH, WRAP, b = gap))
        if (land) {
            content.addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(ft8Sync.free(), lp(0, btnH, 1f, r = gap)); addView(ft8Download.free(), lp(0, btnH, 1f, r = gap)); addView(ft8Delete.free(), lp(0, btnH, 1f))
            }, lp(MATCH, WRAP))
        } else {
            content.addView(ft8Sync.free(), lp(MATCH, btnH))
            content.addView(ft8Download.free(), lp(MATCH, btnH, t = gap + px(4)))
            content.addView(ft8Delete.free(), lp(MATCH, btnH, t = gap + px(4)))
        }
        content.addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(ft8FolderView.free(), lp(0, WRAP, 1f, r = gap)); addView(ft8FolderBtn.free(), lp(h(96), h(44)))
        }, lp(MATCH, WRAP, t = gap + px(4)))
        content.addView(ft8Status.free(), lp(MATCH, WRAP, t = gap))

        // sui tablet il contenuto resta di larghezza comoda e centrato
        val width = minOf(screenW - 2 * gap, h(760))
        root.addView(ScrollView(this@MainActivity).apply {
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(width, WRAP, Gravity.CENTER_HORIZONTAL))
        }, lp(MATCH, 0, 1f))
        setContentView(root)
    }

    private fun ft8Say(text: String, color: Int) { ft8Status.text = text; ft8Status.setTextColor(color) }

    private fun updateFt8Buttons() {
        val idle = !model.journalBusy
        kit.setOn(ft8Sync, idle); kit.setOn(ft8Download, idle); kit.setOn(ft8Delete, idle); kit.setOn(ft8FolderBtn, idle)
    }

    // ---- avvio delle operazioni
    private fun requireRadio(): Boolean {
        if (link == null || !model.connected) {
            kit.notice(UiKit.Kind.WARN, s(R.string.nolink_t), null,
                s(R.string.nolink_m)).button(s(R.string.btn_ok), kit.amber, kit.dark).show()
            return false
        }
        if (model.transmitting) {
            kit.notice(UiKit.Kind.WARN, s(R.string.intx_t), null,
                s(R.string.intx_m)).button(s(R.string.btn_ok), kit.amber, kit.dark).show()
            return false
        }
        if (model.journalBusy) { toast(s(R.string.toast_busy)); return false }
        return true
    }

    private fun startJournal(job: JournalJob, what: String) {
        val l = link ?: return
        journalAction = job.action
        model.journalBusy = true
        ft8Say(s(R.string.job_running, what), kit.amber)
        updateFt8Buttons()
        if (!l.requestJournal(job)) {
            journalAction = null; model.journalBusy = false; updateFt8Buttons()
            ft8Say(s(R.string.busy_say), kit.amber)
        }
    }

    private fun startSync() { if (requireRadio()) startJournal(JournalJob(JournalAction.SYNC), s(R.string.job_sync)) }

    private fun startDownload() {
        if (!requireRadio()) return
        // Eseguito sul thread UART: salva backup JSON + ADIF nella memoria dell'app (copia di sicurezza). Se la scrittura
        // fallisce il giornale NON risulta salvato (l'eccezione è riportata come errore) e la cancellazione resta sconsigliata.
        startJournal(JournalJob(JournalAction.DOWNLOAD) { j ->
            val dir = getExternalFilesDir("journal") ?: File(filesDir, "journal")
            if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException(s(R.string.dl_dir_fail, dir.toString()))
            val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val stamp = fmt.format(Date())
            val adif = Ft8Log.toAdif(j)
            val json = File(dir, "g106-ft8-$stamp.json").apply { writeText(Ft8Log.toJson(j), Charsets.UTF_8) }
            val adi = File(dir, "g106-ft8-$stamp.adi").apply { writeText(adif.text, Charsets.UTF_8) }
            lastFiles = listOf(adi, json); downloaded = j.records.size
            ft8Merge.capture(j)                       // solo memorizza il giornale per la proposta di unione nel Logbook
            buildString {
                append(s(R.string.dl_count, j.records.size))
                if (adif.missing > 0) append("\n").append(s(R.string.dl_missing, adif.missing))
                if (adif.estimated > 0) append("\n").append(s(R.string.dl_estimated, adif.estimated))
            }
        }, s(R.string.job_dl))
    }

    private fun confirmDelete() {
        if (!requireRadio()) return
        val saved = downloaded >= 0 && pendingExport == null
        val state = when {
            downloaded < 0 -> s(R.string.del_nodl)
            pendingExport != null -> s(R.string.del_pending, downloaded)
            else -> s(R.string.del_saved, downloaded)
        }
        kit.Card(s(R.string.del_t), s(R.string.del_sub), titleColor = kit.amber)
            .add(kit.label(s(R.string.del_m, state), 15f, kit.text))
            .button(s(R.string.btn_cancel))
            .button(s(if (saved) R.string.del_btn else R.string.del_btn_anyway), kit.red, Color.WHITE) {
                if (requireRadio()) startJournal(JournalJob(JournalAction.CLEAR), s(R.string.job_clear))
            }.show()
    }

    // ---- esito delle operazioni
    private fun journalFinished(ok: Boolean, message: String) {
        val act = journalAction; journalAction = null
        model.journalBusy = false
        updateFt8Buttons()
        if (!ok) {
            val title = when (act) {
                JournalAction.SYNC -> s(R.string.j_sync_fail)
                JournalAction.DOWNLOAD -> s(R.string.j_dl_fail)
                JournalAction.CLEAR -> s(R.string.j_clear_fail)
                null -> s(R.string.j_op_fail)
            }
            ft8Say(s(R.string.j_error, message), kit.errColor)
            if (act != null) kit.notice(UiKit.Kind.ERROR, title, null, message).button(s(R.string.btn_close), kit.amber, kit.dark).show()
            return
        }
        when (act) {
            JournalAction.SYNC -> {
                ft8Say(message, kit.okColor)
                kit.notice(UiKit.Kind.OK, s(R.string.j_sync_ok), s(R.string.sub_sync_ok).ifEmpty { null }, message).button(s(R.string.btn_ok), kit.amber, kit.dark).show()
            }
            JournalAction.CLEAR -> {
                downloaded = -1; lastFiles = emptyList(); pendingExport = null
                ft8Say(s(R.string.j_cleared_say), kit.okColor)
                kit.notice(UiKit.Kind.OK, s(R.string.j_cleared_t), s(R.string.sub_cleared).ifEmpty { null }, s(R.string.j_cleared_m))
                    .button(s(R.string.btn_ok), kit.amber, kit.dark).show()
            }
            JournalAction.DOWNLOAD -> finishDownload(message)
            null -> {}
        }
    }

    private fun finishDownload(message: String) {
        val n = downloaded
        if (n <= 0) {
            ft8Say(s(R.string.dl_empty_say), kit.dim)
            kit.notice(UiKit.Kind.INFO, s(R.string.dl_empty_t), null, s(R.string.dl_empty_m))
                .button(s(R.string.btn_ok), kit.amber, kit.dark).show()
            return
        }
        ft8Merge.offer()                              // proposta di unione nel Logbook (non cambia il salvataggio dei file)
        ft8Say(s(R.string.dl_saving, message), kit.cyan)
        val tree = savedTree()
        if (tree != null) { saveToTree(tree, lastFiles); return }
        // nessuna cartella scelta: la si chiede subito, con una breve spiegazione
        pendingExport = lastFiles
        kit.Card(s(R.string.pick_t), s(R.string.pick_sub, n))
            .add(kit.label(s(R.string.pick_m), 15f, kit.text))
            .button(s(R.string.pick_later)) { ft8Say(s(R.string.pending_say), kit.amber) }
            .button(s(R.string.pick_btn), kit.amber, kit.dark) { pickFolder() }.show()
    }

    // ---- scelta cartella e salvataggio (Storage Access Framework)
    private fun savedTree(): Uri? {
        val s = prefs.getString("ft8_dir", null) ?: return null
        val uri = Uri.parse(s)
        val ok = try { contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission } } catch (_: Exception) { false }
        return if (ok) uri else null
    }

    private fun folderName(uri: Uri): String {
        val id = try { Uri.decode(DocumentsContract.getTreeDocumentId(uri)) } catch (_: Exception) { return uri.toString() }
        val vol = id.substringBefore(':'); val path = id.substringAfter(':', "")
        val base = s(if (vol == "primary") R.string.folder_internal else R.string.folder_sd)
        return if (path.isEmpty()) base else "$base/$path"
    }

    private fun refreshFolderLabel() {
        val t = savedTree()
        ft8FolderView.text = if (t != null) s(R.string.folder_label, folderName(t)) else s(R.string.folder_none)
        ft8FolderBtn.text = s(if (t != null) R.string.ft8_change else R.string.ft8_choose)
    }

    private fun pickFolder() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        try { startActivityForResult(i, REQ_FOLDER) }
        catch (e: Exception) {
            kit.notice(UiKit.Kind.ERROR, s(R.string.folder_picker_na), null, s(R.string.folder_picker_m, e.message ?: e.toString()))
                .button(s(R.string.btn_close), kit.amber, kit.dark).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (logbook.onResult(requestCode, resultCode, data)) return
        if (requestCode != REQ_FOLDER) return
        val uri = if (resultCode == RESULT_OK) data?.data else null
        if (uri == null) {
            val files = pendingExport
            if (files != null) {
                ft8Say(s(R.string.pending_say), kit.amber)
                kit.notice(UiKit.Kind.WARN, s(R.string.nofolder_t), null,
                    s(R.string.nofolder_m, files.firstOrNull()?.parent ?: ""))
                    .button(s(R.string.pick_later)).button(s(R.string.pick_btn), kit.amber, kit.dark) { pickFolder() }.show()
            }
            return
        }
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (e: Exception) { log("Permesso cartella non persistente: ${e.message}") }
        prefs.edit().putString("ft8_dir", uri.toString()).apply()
        refreshFolderLabel()
        val files = pendingExport
        if (files != null) saveToTree(uri, files) else toast(s(R.string.toast_folder_set, folderName(uri)))
    }

    private fun saveToTree(tree: Uri, files: List<File>) {
        ft8Say(s(R.string.save_progress), kit.cyan)
        Thread {
            var names: List<String> = emptyList(); var error: String? = null
            try { names = copyToTree(tree, files) } catch (e: Exception) { error = e.message ?: e.toString() }
            ui.post {
                if (error == null) {
                    pendingExport = null
                    val n = downloaded
                    log("Download salvato in ${folderName(tree)}: ${names.joinToString()}")
                    ft8Say(s(R.string.dl_done_say, n), kit.okColor)
                    kit.notice(UiKit.Kind.OK, s(R.string.dl_done_t), s(R.string.sub_dl_ok).ifEmpty { null },
                        s(R.string.dl_done_m, n, folderName(tree), names.joinToString("\n") { "• $it" }))
                        .button(s(R.string.btn_ok), kit.amber, kit.dark).show()
                } else {
                    pendingExport = files
                    log("Salvataggio nella cartella non riuscito: $error")
                    ft8Say(s(R.string.save_fail_say), kit.errColor)
                    kit.notice(UiKit.Kind.ERROR, s(R.string.save_fail_t), null,
                        s(R.string.save_fail_m, error ?: "", files.firstOrNull()?.parent ?: ""))
                        .button(s(R.string.btn_close)).button(s(R.string.btn_other_folder), kit.amber, kit.dark) { pickFolder() }.show()
                }
            }
        }.start()
    }

    private fun copyToTree(tree: Uri, files: List<File>): List<String> {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val names = ArrayList<String>()
        for (f in files) {
            val mime = if (f.name.endsWith(".json")) "application/json" else "application/octet-stream"
            val doc = DocumentsContract.createDocument(contentResolver, parent, mime, f.name)
                ?: throw java.io.IOException(s(R.string.io_create_fail, f.name))
            contentResolver.openOutputStream(doc)?.use { it.write(f.readBytes()) }
                ?: throw java.io.IOException(s(R.string.io_write_fail, f.name))
            names.add(f.name)
        }
        return names
    }

    private companion object {
        private class Tr(val rx: Regex, val id: Int)
        /** Messaggi italiani che arrivano dal core o dal DX-Cluster: nella lingua scelta si mostrano tradotti (la logica non cambia). */
        val TR = listOf(
        Tr(Regex("^rete non disponibile$", RegexOption.DOT_MATCHES_ALL), R.string.e_net),
        Tr(Regex("^il server non risponde \\(timeout\\)$", RegexOption.DOT_MATCHES_ALL), R.string.e_timeout),
        Tr(Regex("^risposta in formato non riconosciuto$", RegexOption.DOT_MATCHES_ALL), R.string.e_format),
        Tr(Regex("^errore di rete$", RegexOption.DOT_MATCHES_ALL), R.string.e_neterr),
        Tr(Regex("^Coda comandi piena\\. Ripetere il comando\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_queue_full),
        Tr(Regex("^Negoziazione velocita' G106…$", RegexOption.DOT_MATCHES_ALL), R.string.c_negotiate),
        Tr(Regex("^Firmware senza accelerazione automatica: resto a 115200\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_autospeed),
        Tr(Regex("^Verifica firmware…$", RegexOption.DOT_MATCHES_ALL), R.string.c_check_fw),
        Tr(Regex("^Firmware vecchio: disponibili panorama e frequenza\\. Per il controllo completo installare PC CONTROL\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_old_fw),
        Tr(Regex("^Comando (.+?) rifiutato: controllare modo e stato della radio\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_cmd_rejected),
        Tr(Regex("^Sintonia non disponibile: fermare TX, beacon o FT8 interno\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_tune_na),
        Tr(Regex("^Risposta UART non valida\\. Controllare la velocita' seriale\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_uart_invalid),
        Tr(Regex("^Risposta UART corrotta$", RegexOption.DOT_MATCHES_ALL), R.string.c_uart_corrupt),
        Tr(Regex("^Timeout risposta radio\\. Controllare porta/CAT SPEED e uscire da FT8\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_radio_timeout),
        Tr(Regex("^Uscire da FT8 / FT8 MESSAGE e fermare la trasmissione, poi riprovare\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_ft8_busy),
        Tr(Regex("^Nessuna conferma dell'ora$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_time_ack),
        Tr(Regex("^Record FT8 non valido \\((.+?)\\); scaricare di nuovo\\. Nessun log e' stato cancellato\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_bad_record),
        Tr(Regex("^Intestazione giornale ripetuta$", RegexOption.DOT_MATCHES_ALL), R.string.c_hdr_repeated),
        Tr(Regex("^Protocollo giornale radio non supportato$", RegexOption.DOT_MATCHES_ALL), R.string.c_proto_unsupported),
        Tr(Regex("^Intestazione giornale non valida$", RegexOption.DOT_MATCHES_ALL), R.string.c_hdr_invalid),
        Tr(Regex("^Intestazione giornale mancante$", RegexOption.DOT_MATCHES_ALL), R.string.c_hdr_missing),
        Tr(Regex("^Record duplicato$", RegexOption.DOT_MATCHES_ALL), R.string.c_rec_dup),
        Tr(Regex("^Numero record incoerente$", RegexOption.DOT_MATCHES_ALL), R.string.c_rec_count),
        Tr(Regex("^Scaricamento incompleto; riprovare$", RegexOption.DOT_MATCHES_ALL), R.string.c_dl_incomplete),
        Tr(Regex("^Scaricamento interrotto$", RegexOption.DOT_MATCHES_ALL), R.string.c_dl_interrupted),
        Tr(Regex("^errore$", RegexOption.DOT_MATCHES_ALL), R.string.c_error),
        Tr(Regex("^Nessuna risposta CAT a 115200\\. Controllare CAT ON, velocita' e collegamento\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_cat),
        Tr(Regex("^La radio non ha confermato il passaggio a 230400\\. Riconnettersi\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_230400),
        Tr(Regex("^Nessuna conferma a 230400\\. La radio tornera' da sola a 115200\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_230400_ack),
        Tr(Regex("^La radio non ha confermato la pausa del panorama\\. Riconnettersi\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_pause),
        Tr(Regex("^Protocollo panorama incompatibile \\((.+?)\\)$", RegexOption.DOT_MATCHES_ALL), R.string.c_proto_incompat),
        Tr(Regex("^Nessuna risposta del panorama\\. Serve il firmware PC CONTROL, CAT ON e la stessa velocita'\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_pan),
        Tr(Regex("^Nessuna risposta valida dalla radio da (.+?) s\\. Controllare cavo, alimentazione e CAT\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_silence),
        Tr(Regex("^Nessuno stato di frequenza dalla radio\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_no_freq),
        Tr(Regex("^Ora impostata: (.+?) UTC\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_time_set),
        Tr(Regex("^Giornale cancellato\\. Reimpostare l'UTC prima dei prossimi QSO\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_cleared),
        Tr(Regex("^Il firmware riporta (.+?) valori di controllo, la mappa dell'app ne prevede (.+?): controlli radio non aggiornati per sicurezza \\(dettagli: Menu › Log\\)\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_values_mismatch),
        Tr(Regex("^Passare in ricezione e ripetere l'operazione\\.$", RegexOption.DOT_MATCHES_ALL), R.string.c_to_rx),
        )
        const val ACTION_USB_PERMISSION = "it.g106.scope.USB_PERMISSION"
        const val BASE_BAUD = RadioLink.BASE_BAUD
        const val REQ_FOLDER = 2
        const val MAX_LOG_LINES = 400
        const val GAP_LOG_SECONDS = 0.5
        const val MAX_LOG_FILE = 300_000L
        const val SPLASH_HOLD_MS = 750L   // logo fermo; + SPLASH_EXIT_MS di uscita ≈ 1,2 s in tutto
        const val SPLASH_EXIT_MS = 450L
        const val SPLASH_SCALE = 0.06f    // ingrandimento finale del logo (+6 %)
        const val SPLASH_LOGO_DP = 240
        /** Raggio d'aggancio sullo schermo (Preciso / Normale / Largo), in dp. */
        val DX_RADIUS_DP = intArrayOf(6, 10, 16)
        val DX_AGES = listOf(10, 30, 60)
    }
}
