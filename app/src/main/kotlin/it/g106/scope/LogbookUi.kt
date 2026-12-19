package it.g106.scope

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import g106.core.Adif
import g106.core.Bands
import g106.core.LogModes
import g106.core.Logbook
import g106.core.ModeSel
import g106.core.Operation
import g106.core.Protocol
import g106.core.Qso
import g106.core.QsoDraft
import g106.core.QsoRole
import g106.core.RstKind
import g106.core.Spot
import g106.core.SpotTag
import java.io.File
import java.util.Locale

/**
 * Logbook di campo: pannello rapido in basso (apertura automatica in TX su uno spot o a mano con «＋ Log»), schermata
 * «Logbook» del menu (TX trigger, Mia attivazione / Hunter, operazioni, elenco QSO con modifica ed eliminazione) ed
 * esportazione ADIF (condivisione Android o salvataggio su file). Le regole sono nel core ([Logbook], [Adif]):
 * qui ci sono solo viste e file. Tutto gira sul thread UI.
 */
class LogbookUi(private val a: Activity, private val kit: UiKit, private val host: Host) {

    /** Quello che serve sapere dalla schermata principale. */
    interface Host {
        /** Frequenza della radio in Hz; 0 se la radio non è collegata. */
        fun dialHz(): Int
        /** Modo della radio come testo (USB, LSB, CW, L-D…); vuoto se non noto. */
        fun radioMode(): String
        /** Spot del DX-Cluster su cui la radio è sintonizzata adesso (stessa tolleranza dell'aggancio), o null. */
        fun spotAtDial(): Spot?
        fun dxOn(): Boolean
        fun toast(text: String)
        fun log(text: String)
    }

    // ------------------------------------------------------------------ dati
    private val file = File(a.filesDir, "logbook.json")
    private val lb: Logbook = load()
    private var dirty = false

    private fun now() = System.currentTimeMillis() / 1000
    private fun px(v: Int) = kit.px(v)

    private fun load(): Logbook {
        if (!file.exists()) return Logbook()
        return try {
            Logbook.fromJson(file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            // un file illeggibile non si sovrascrive: si conserva a parte e si riparte da zero
            try { file.renameTo(File(a.filesDir, "logbook-illeggibile.json")) } catch (_: Exception) {}
            host.log("Logbook illeggibile (${e.message}): copia conservata in logbook-illeggibile.json")
            Logbook()
        }
    }

    private fun persist() {
        dirty = false
        try {
            val tmp = File(a.filesDir, "logbook.json.tmp")
            tmp.writeText(lb.toJson(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) throw java.io.IOException("rinomina non riuscita")
            }
        } catch (e: Exception) {
            host.log("Logbook: salvataggio non riuscito: ${e.message}")
            host.toast("Logbook: salvataggio non riuscito")
        }
    }

    /** Scrive su disco le modifiche rimaste in memoria (campi di testo): chiamato quando l'app va in background. */
    fun flush() { if (dirty) persist() }

    /** Testo per la voce di menu. */
    fun summary(): String = lb.summary(now())

    // ================================================================== PANNELLO RAPIDO
    val panel = LinearLayout(a)
    /** Tastino discreto per aprire a mano il log rapido (va nella riga sotto lo scope). */
    val quickButton: Button = kit.pill("＋ Log", kit.panel, kit.cyan, 12f).apply { setOnClickListener { openManual() } }

    private val callEdit = EditText(a)
    private val refEdit = EditText(a)
    private val infoView = TextView(a)
    private val sentBox = TextView(a)
    private val rcvdBox = TextView(a)
    private val chips = ArrayList<Button>()
    private val saveBtn: Button = kit.pill("Salva", kit.amber, kit.dark, 16f)
    private val closeBtn: Button = kit.pill("✕", kit.panel, kit.text, 16f)

    private var quickOpen = false
    private var quickSpot: Spot? = null
    private var suggestion = false
    private var settingText = false
    private var modeOverride: ModeSel? = null
    private var rstSent = "59"
    private var rstRcvd = "59"
    private var rstTouched = false
    private var rstTarget = 0
    private var shownKind = RstKind.PHONE
    private val sized = ArrayList<Triple<View, Int, Int>>()

    init { buildPanel() }

    private fun <T : View> T.sz(normal: Int, compact: Int): T { sized.add(Triple(this, normal, compact)); return this }

    private fun styleEdit(e: EditText, hint: String, sizeSp: Float): EditText {
        e.hint = hint; e.setHintTextColor(kit.dim); e.textSize = sizeSp; e.setTextColor(kit.text); e.setSingleLine()
        e.background = kit.rounded(kit.rowBg, 10, kit.panelHi); e.setPadding(px(10), 0, px(10), 0)
        e.gravity = Gravity.CENTER_VERTICAL
        e.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return e
    }

    private fun buildPanel() {
        val gap = px(6)
        styleEdit(callEdit, "Nominativo", 18f).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        styleEdit(refEdit, "Referenza stazione (opz.)", 13f).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        // il nominativo suggerito resta grigio finché non lo si tocca: il primo tocco lo seleziona, così si può riscrivere o correggere
        callEdit.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && suggestion) {
                suggestion = false; callEdit.setTextColor(kit.text); callEdit.post { callEdit.selectAll() }
            }
            false
        }
        callEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!settingText && suggestion) { suggestion = false; callEdit.setTextColor(kit.text) }
            }
        })

        saveBtn.setOnClickListener { saveQuick() }
        closeBtn.setOnClickListener { closeQuick() }
        infoView.textSize = 12f; infoView.setTextColor(kit.dim); infoView.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        infoView.setPadding(px(6), 0, px(2), 0); infoView.isClickable = true
        infoView.setOnClickListener { chooseMode() }

        for (b in listOf(sentBox, rcvdBox)) {
            b.textSize = 13f; b.typeface = Typeface.DEFAULT_BOLD; b.gravity = Gravity.CENTER; b.isClickable = true
        }
        sentBox.setOnClickListener { tapBox(0) }
        rcvdBox.setOnClickListener { tapBox(1) }
        for (i in 0 until 4) {
            chips += kit.pill("", kit.panel, kit.text, 13f).apply {
                setOnClickListener { pickRst(text.toString()) }
            }
        }

        panel.orientation = LinearLayout.VERTICAL
        panel.background = kit.rounded(kit.card, 14, kit.panelHi)
        panel.setPadding(gap, gap, gap, gap)
        panel.visibility = View.GONE

        val row1 = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(callEdit.sz(44, 38), kit.lp(0, kit.h(44), 1f, r = gap))
            addView(saveBtn.sz(44, 38), kit.lp(kit.h(88), kit.h(44), r = gap))
            addView(closeBtn.sz(44, 38), kit.lp(kit.h(44), kit.h(44)))
        }
        val row2 = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(refEdit.sz(36, 32), kit.lp(0, kit.h(36), 1f))
            addView(infoView.sz(36, 32), kit.lp(kit.WRAP, kit.h(36)))
        }
        val row3 = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(sentBox.sz(38, 34), kit.lp(kit.h(70), kit.h(38), r = gap))
            addView(rcvdBox.sz(38, 34), kit.lp(kit.h(70), kit.h(38), r = gap))
            for ((i, c) in chips.withIndex()) addView(c.sz(38, 34), kit.lp(0, kit.h(38), 1f, r = if (i == chips.size - 1) 0 else gap))
        }
        panel.addView(row1, kit.lp(kit.MATCH, kit.WRAP))
        panel.addView(row2, kit.lp(kit.MATCH, kit.WRAP, t = gap))
        panel.addView(row3, kit.lp(kit.MATCH, kit.WRAP, t = gap))
        quickButton.sz(34, 30)
        applyKind(); updateBoxes()
    }

    /** Adatta le altezze all'orientamento (telefono in orizzontale = più compatto). Chiamato a ogni disposizione della schermata. */
    fun relayout() {
        for ((v, n, c) in sized) {
            val p = v.layoutParams ?: continue
            p.height = kit.h(if (kit.compact) c else n)
            v.layoutParams = p
        }
    }

    private fun currentMode(): ModeSel = modeOverride ?: LogModes.fromRadio(host.radioMode(), quickSpot?.mode ?: "")

    private fun applyKind() {
        for ((i, c) in chips.withIndex()) c.text = shownKind.presets[i]
    }

    private fun updateBoxes() {
        fun paint(b: TextView, label: String, value: String, selected: Boolean) {
            b.text = "$label $value"
            b.background = kit.shape(if (selected) kit.amber else kit.panel, 10)
            b.setTextColor(if (selected) kit.dark else kit.text)
        }
        paint(sentBox, "INV", rstSent, rstTarget == 0)
        paint(rcvdBox, "RIC", rstRcvd, rstTarget == 1)
    }

    private fun tapBox(which: Int) {
        if (rstTarget != which) { rstTarget = which; updateBoxes(); return }
        askRst(which)   // secondo tocco sul rapporto già selezionato: valore personalizzato
    }

    private fun pickRst(value: String) {
        rstTouched = true
        if (rstTarget == 0) { rstSent = value; rstTarget = 1 } else rstRcvd = value
        updateBoxes()
    }

    private fun askRst(which: Int) {
        val input = EditText(a).apply {
            inputType = InputType.TYPE_CLASS_TEXT; setSingleLine(); textSize = 24f; typeface = Typeface.MONOSPACE
            setTextColor(kit.amber); gravity = Gravity.CENTER; background = kit.rounded(kit.rowBg, 14)
            setText(if (which == 0) rstSent else rstRcvd); selectAll()
        }
        val card = kit.Card(if (which == 0) "RST inviato" else "RST ricevuto", "Es. 59, 599, 57, -10")
        card.add(input, kit.lp(kit.MATCH, kit.h(60)))
        card.button("Annulla").button("OK", kit.amber, kit.dark) {
            val v = Logbook.cleanRst(input.text.toString(), shownKind.default)
            rstTouched = true
            if (which == 0) rstSent = v else rstRcvd = v
            updateBoxes()
        }.show()
        input.requestFocus()
    }

    private fun chooseMode() {
        val cur = currentMode().label
        kit.chooser("Modo del QSO", LogModes.LABELS, LogModes.LABELS.indexOf(cur)) {
            modeOverride = LogModes.of(LogModes.LABELS[it]); tick()
        }
    }

    /** Aggiorna frequenza e modo mostrati (la radio può essere ritoccata mentre il pannello è aperto). Chiamato ~10 volte al secondo. */
    fun tick() {
        if (!quickOpen) return
        val hz = host.dialHz()
        val m = currentMode()
        val kind = LogModes.rstKind(m)
        if (kind != shownKind) {
            shownKind = kind; applyKind()
            if (!rstTouched) { rstSent = kind.default; rstRcvd = kind.default; updateBoxes() }
        }
        val t = if (hz <= 0) "Radio non collegata" else "${Logbook.mhzText(hz)} MHz · ${m.label} · ${Bands.of(hz).ifEmpty { "—" }} ▾"
        if (infoView.text.toString() != t) infoView.text = t
        infoView.setTextColor(if (hz <= 0) kit.amber else kit.dim)
    }

    private fun setCall(text: String, asSuggestion: Boolean) {
        settingText = true
        callEdit.setText(text)
        settingText = false
        suggestion = asSuggestion
        callEdit.setTextColor(if (asSuggestion) kit.dim else kit.text)
    }

    private fun openQuick(spot: Spot?, focusCall: Boolean) {
        if (quickOpen) { if (focusCall) focusCallField(); return }   // mai due pannelli: se è già aperto non si tocca
        quickSpot = spot; modeOverride = null; rstTouched = false; rstTarget = 0
        setCall(spot?.call ?: "", spot != null)
        settingText = true; refEdit.setText(spot?.ref ?: ""); settingText = false
        shownKind = LogModes.rstKind(currentMode())
        rstSent = shownKind.default; rstRcvd = shownKind.default
        applyKind(); updateBoxes()
        quickOpen = true
        panel.visibility = View.VISIBLE
        tick()
        if (focusCall) focusCallField()
    }

    private fun focusCallField() {
        callEdit.requestFocus()
        callEdit.post {
            try { (a.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(callEdit, 0) } catch (_: Exception) {}
        }
    }

    private fun hideKeyboard() {
        try { (a.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(panel.windowToken, 0) } catch (_: Exception) {}
    }

    private fun closeQuick() {
        quickOpen = false; quickSpot = null
        hideKeyboard()
        callEdit.clearFocus(); refEdit.clearFocus()
        panel.visibility = View.GONE
    }

    /** Tastino «＋ Log»: apre il pannello (se la radio è su uno spot lo propone in grigio, altrimenti nominativo da scrivere). */
    private fun openManual() = openQuick(host.spotAtDial(), focusCall = true)

    /** La radio è passata da RX a TX: con «TX trigger» attivo e la radio su uno spot si apre il pannello (una sola volta). */
    fun onTxStart() {
        if (!lb.txTrigger || quickOpen) return
        val spot = host.spotAtDial() ?: return
        openQuick(spot, focusCall = false)
    }

    /** Attività e referenza della stazione chiamata: se non si è toccata la referenza dello spot vale l'attività dello spot. */
    private fun programFor(refText: String): Pair<String, String> {
        val t = refText.trim().uppercase().replace(" ", "")
        val s = quickSpot
        if (s != null && t.isNotEmpty() && t == s.ref.uppercase()) {
            val p = SpotTag.primary(s.tags)
            if (p != 0) return SpotTag.label(p) to t
        }
        return Logbook.parseRef(t)
    }

    private fun saveQuick() {
        val call = Logbook.cleanCall(callEdit.text.toString())
        if (!Logbook.isValidCall(call)) { host.toast("Scrivi un nominativo valido"); focusCallField(); return }
        val hz = host.dialHz()
        if (hz <= 0) { host.toast("Radio non collegata: frequenza non disponibile. Usa «＋ QSO» nel Logbook."); return }
        val (prog, ref) = programFor(refEdit.text.toString())
        val mode = currentMode()
        lb.save(now(), QsoDraft(call, hz, mode, rstSent, rstRcvd, prog, ref))
        persist()
        host.toast("Salvato · $call · ${Bands.of(hz).ifEmpty { Logbook.mhzText(hz) }} ${mode.label}")
        host.log("Logbook: salvato $call ${Logbook.mhzText(hz)} MHz ${mode.label}")
        closeQuick()
        changed()
    }

    // ================================================================== SCHERMATA LOGBOOK
    private var mainFill: (() -> Unit)? = null
    private var opFill: (() -> Unit)? = null

    private fun changed() { mainFill?.invoke(); opFill?.invoke() }

    private fun section(card: UiKit.Card, title: String, hint: String? = null) {
        card.add(kit.label(title, 16f, kit.cyan, true), kit.lp(kit.MATCH, kit.WRAP, t = px(14), b = px(4)))
        if (hint != null) card.add(kit.label(hint, 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, b = px(6)))
    }

    private fun switchRow(title: String, sub: String, on: Boolean, onToggle: () -> Unit): View = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = kit.shape(if (on) kit.green else kit.rowBg, 18); isClickable = true
        setPadding(px(18), px(8), px(14), px(8))
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(kit.label(title, 20f, Color.WHITE, true))
            addView(kit.label(sub, 12f, if (on) Color.rgb(205, 230, 215) else kit.dim))
        }, kit.lp(0, kit.WRAP, 1f))
        addView(TextView(a).apply {
            text = if (on) "ON" else "OFF"; textSize = 18f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setTextColor(if (on) kit.dark else kit.dim)
            background = kit.rounded(if (on) kit.okColor else kit.panel, 24, if (on) 0 else kit.panelHi)
        }, kit.lp(kit.h(80), kit.h(44)))
        setOnClickListener { onToggle() }
    }

    /** Campo di testo del Logbook; [onChange] riceve il testo a ogni modifica. */
    private fun field(hint: String, initial: String, caps: Boolean, onChange: ((String) -> Unit)? = null): EditText {
        val e = EditText(a)
        styleEdit(e, hint, 15f)
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or (if (caps) InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS else 0)
        e.setText(initial)
        if (onChange != null) e.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { onChange(s?.toString() ?: "") }
        })
        return e
    }

    private fun labeled(label: String, v: View): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        addView(kit.label(label, 12f, kit.dim))
        addView(v, kit.lp(kit.MATCH, kit.h(46), t = px(2)))
    }

    fun showScreen() {
        val card = kit.Card("Logbook", "Operazioni di campo e file ADIF", tall = true)
        fun fill() {
            card.body.removeAllViews()
            card.add(switchRow("TX trigger", "Apre il log rapido quando trasmetti su uno spot", lb.txTrigger) {
                lb.txTrigger = !lb.txTrigger; persist(); fill()
            }, kit.lp(kit.MATCH, kit.h(72), t = px(4)))
            if (lb.txTrigger && !host.dxOn()) {
                card.add(kit.label("Il DX-Cluster è OFF: il trigger scatta solo con il DX-Cluster attivo.", 12f, kit.amber), kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
            }

            section(card, "Come stai operando", "Vale dai prossimi QSO: quelli già salvati non cambiano.")
            val (seg, select) = kit.segmented(listOf("Mia attivazione", "Hunter")) { i ->
                lb.activation = i == 0; persist(); fill()
            }
            select(if (lb.activation) 0 else 1)
            card.add(seg, kit.lp(kit.MATCH, kit.WRAP))
            if (lb.activation) {
                val warn = kit.label("", 12f, kit.amber)
                fun check() {
                    warn.text = when {
                        !Logbook.looksLikePota(lb.myPota) -> "La referenza POTA ha un formato insolito (es. I-0123)."
                        !Logbook.looksLikeSota(lb.mySota) -> "La referenza SOTA ha un formato insolito (es. I/LO-123)."
                        else -> ""
                    }
                }
                card.add(labeled("Mia referenza POTA (anche più, separate da virgola)", field("es. I-0123", lb.myPota, true) {
                    lb.myPota = Logbook.cleanRefList(it); dirty = true; check()
                }), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
                card.add(labeled("Mia referenza SOTA", field("es. I/LO-123", lb.mySota, true) {
                    lb.mySota = Logbook.cleanRefList(it).replace(",", ""); dirty = true; check()
                }), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
                card.add(kit.label("Se non fai POTA né SOTA lascia vuoto: i QSO saranno «Mia attivazione» senza referenza.", 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
                card.add(warn, kit.lp(kit.MATCH, kit.WRAP))
                check()
            } else {
                card.add(kit.label("Da ora i QSO si salvano come Hunter, senza le tue referenze.", 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
            }
            card.add(labeled("Mio nominativo (nel file ADIF, serve a QRZ)", field("es. IZ1ABC", lb.myCall, true) {
                lb.myCall = Logbook.cleanCall(it); dirty = true
            }), kit.lp(kit.MATCH, kit.WRAP, t = px(12)))

            section(card, "Operazioni", "Ogni giorno UTC ha una sola operazione, creata dal primo QSO. Ne crei un'altra solo se serve.")
            card.add(kit.pill("＋ Aggiungi QSO a mano", kit.panel, kit.cyan, 15f).apply {
                setOnClickListener { showEditor(null) }
            }, kit.lp(kit.MATCH, kit.h(48)))
            val cur = lb.current(now())
            if (cur == null) {
                card.add(opRow("Operazione ${Logbook.dayOf(now())}", "Nessun QSO oggi: si crea al primo salvataggio", true, kit.panel, null),
                    kit.lp(kit.MATCH, kit.h(58), t = px(8)))
            }
            for (op in lb.operations.sortedWith(compareByDescending<Operation> { it.day }.thenByDescending { it.id })) {
                val isCur = cur != null && cur.id == op.id
                card.add(opRow(op.name, "${op.qsos.size} QSO · ${op.greenCount} in attivazione · ${op.day} UTC", isCur,
                    if (isCur) kit.panelHi else kit.panel) { showOperation(op.id) }, kit.lp(kit.MATCH, kit.h(58), t = px(8)))
            }
            card.add(kit.pill("Nuova operazione (oggi)", kit.rowBg, kit.text, 14f).apply {
                setOnClickListener { confirmNewOperation() }
            }, kit.lp(kit.MATCH, kit.h(44), t = px(10)))
        }
        mainFill = { fill() }
        fill()
        card.button("Chiudi", kit.amber, kit.dark).onDismiss { mainFill = null; flush() }.show()
    }

    private fun opRow(name: String, sub: String, current: Boolean, fill: Int, onClick: (() -> Unit)?): View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
        background = kit.shape(fill, 14); isClickable = onClick != null
        setPadding(px(14), px(6), px(14), px(6))
        addView(kit.label(if (current) "● $name" else name, 16f, if (current) kit.amber else kit.text, true))
        addView(kit.label(sub, 12f, kit.dim))
        if (onClick != null) setOnClickListener { onClick() }
    }

    private fun confirmNewOperation() {
        kit.Card("Nuova operazione", null, titleColor = kit.amber)
            .add(kit.label("Creo una seconda operazione per oggi: da adesso i QSO finiscono lì, fino a domani (UTC) o finché non scegli un'altra operazione.", 15f, kit.text))
            .button("Annulla").button("Crea", kit.amber, kit.dark) {
                val op = lb.newOperation(now()); persist(); host.log("Logbook: creata ${op.name}"); changed()
            }.show()
    }

    // ------------------------------------------------------------------ una operazione
    private fun showOperation(opId: Long) {
        val first = lb.operation(opId) ?: return
        val card = kit.Card(first.name, null, tall = true)
        fun fill() {
            val op = lb.operation(opId)
            if (op == null) { card.dismiss(); return }
            card.body.removeAllViews()
            val isCur = lb.current(now())?.id == op.id
            card.add(kit.label("${op.qsos.size} QSO · ${op.greenCount} in attivazione · giorno UTC ${op.day}" +
                (if (isCur) " · operazione corrente" else ""), 13f, kit.dim))
            val actions = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(kit.pill("Salva .adi", kit.panel, kit.text, 14f).apply { setOnClickListener { saveAdifToDevice(op) } }, kit.lp(0, kit.h(46), 1f, r = px(6)))
                if (!isCur) addView(kit.pill("Rendi corrente", kit.panel, kit.text, 14f).apply {
                    setOnClickListener { lb.select(op.id, now()); persist(); changed() }
                }, kit.lp(0, kit.h(46), 1f, r = px(6)))
                addView(kit.pill("Elimina", kit.red, Color.WHITE, 14f).apply { setOnClickListener { confirmDeleteOperation(op, card) } }, kit.lp(0, kit.h(46), 1f))
            }
            card.add(actions, kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
            if (op.qsos.isEmpty()) {
                card.add(kit.label("Nessun QSO in questa operazione.", 14f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(16)))
            } else {
                card.add(kit.label("Verde = Mia attivazione · chiaro = Hunter · tocca un QSO per modificarlo o eliminarlo", 11f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
            }
            for (q in op.qsos.asReversed()) card.add(qsoRow(op, q), kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
        }
        opFill = { fill() }
        fill()
        card.button("Chiudi").button("Condividi .adi", kit.amber, kit.dark, dismiss = false) {
            lb.operation(opId)?.let { shareAdif(it) }
        }.onDismiss { opFill = null }.show()
    }

    private fun qsoRow(op: Operation, q: Qso): View {
        val act = q.role == QsoRole.ACTIVATION
        val ref = if (q.theirRef.isNotEmpty()) " · ${q.theirProgram.ifEmpty { "Ref" }} ${q.theirRef}" else ""
        val band = q.band.ifEmpty { "" }
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            background = kit.shape(if (act) Color.rgb(20, 80, 52) else Color.rgb(46, 60, 84), 12); isClickable = true
            setPadding(px(12), px(6), px(12), px(6))
            addView(kit.label("${Logbook.timeText(q.epochSec)}  ${q.call}", 16f, if (act) Color.rgb(196, 248, 214) else Color.WHITE, true))
            addView(kit.label("${Logbook.mhzText(q.freqHz)} MHz ${band} · ${q.mode.label} · ${q.rstSent}/${q.rstRcvd}$ref · ${q.role.label}",
                12f, if (act) Color.rgb(170, 214, 188) else Color.rgb(200, 212, 230)))
            setOnClickListener { showEditor(q, op.id) }
        }
    }

    private fun confirmDeleteOperation(op: Operation, opCard: UiKit.Card) {
        kit.Card("Elimina operazione", null, titleColor = kit.errColor)
            .add(kit.label("Elimino «${op.name}» e i suoi ${op.qsos.size} QSO. Non si può annullare: esporta prima il file .adi se ti serve.", 15f, kit.text))
            .button("Annulla").button("Elimina", kit.red, Color.WHITE) {
                lb.deleteOperation(op.id); persist(); host.log("Logbook: eliminata ${op.name}")
                opCard.dismiss(); changed()
            }.show()
    }

    // ------------------------------------------------------------------ editor di un QSO
    /** [existing] = QSO da modificare (con [opId]); null = nuovo QSO nell'operazione corrente. */
    private fun showEditor(existing: Qso?, opId: Long = 0L) {
        val now = now()
        val hz0 = existing?.freqHz ?: host.dialHz()
        val mode0 = existing?.mode ?: if (host.radioMode().isNotEmpty()) LogModes.fromRadio(host.radioMode()) else LogModes.of("USB")
        val t0 = existing?.epochSec ?: now
        var mode = mode0
        val kind0 = LogModes.rstKind(mode0)
        val callF = field("es. IK1ABC", existing?.call ?: "", true)
        val freqF = field("es. 7.074", if (hz0 > 0) String.format(Locale.US, "%.6f", hz0 / 1e6) else "", false)
        freqF.inputType = InputType.TYPE_CLASS_PHONE
        val rsF = field("RST", existing?.rstSent ?: kind0.default, true)
        val rrF = field("RST", existing?.rstRcvd ?: kind0.default, true)
        val refF = field("es. I-1234 (opzionale)", existing?.theirRef ?: "", true)
        val dateF = field("AAAA-MM-GG", Logbook.dateText(t0), false)
        val timeF = field("HH:MM", Logbook.timeText(t0), false)
        val modeBtn = kit.pill("${mode.label} ▾", kit.rowBg, kit.text, 15f)
        modeBtn.setOnClickListener {
            kit.chooser("Modo del QSO", LogModes.LABELS, LogModes.LABELS.indexOf(mode.label)) { i ->
                val old = LogModes.rstKind(mode); mode = LogModes.of(LogModes.LABELS[i]); modeBtn.text = "${mode.label} ▾"
                val nk = LogModes.rstKind(mode)
                // se i rapporti erano ancora quelli predefiniti del modo precedente, seguono il nuovo modo
                if (rsF.text.toString() == old.default) rsF.setText(nk.default)
                if (rrF.text.toString() == old.default) rrF.setText(nk.default)
            }
        }
        fun pair(l1: String, v1: View, l2: String, v2: View) = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(labeled(l1, v1), kit.lp(0, kit.WRAP, 1f, r = px(8))); addView(labeled(l2, v2), kit.lp(0, kit.WRAP, 1f))
        }
        val card = kit.Card(if (existing == null) "Nuovo QSO" else "Modifica QSO", "Data e ora in UTC")
        card.add(labeled("Nominativo", callF), kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
        card.add(pair("Frequenza (MHz)", freqF, "Modo", modeBtn), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.add(pair("RST inviato", rsF, "RST ricevuto", rrF), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.add(labeled("Referenza della stazione (POTA, SOTA, WWFF, IOTA)", refF), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.add(pair("Data UTC", dateF, "Ora UTC", timeF), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        if (existing != null) card.add(kit.label("Registrato come: ${existing.role.label}", 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))

        card.button("Annulla")
        if (existing != null) card.button("Elimina", kit.red, Color.WHITE, dismiss = false) {
            lb.deleteQso(opId, existing.id); persist(); card.dismiss(); changed()
        }
        card.button("Salva", kit.amber, kit.dark, dismiss = false) {
            val call = Logbook.cleanCall(callF.text.toString())
            if (!Logbook.isValidCall(call)) { host.toast("Nominativo non valido"); return@button }
            val fText = freqF.text.toString().trim()
            val hz = if (fText.isEmpty()) 0 else try { Protocol.parseFrequency(fText) } catch (e: IllegalArgumentException) { host.toast(e.message ?: "Frequenza non valida"); return@button }
            val epoch = Logbook.parseDateTime(dateF.text.toString(), timeF.text.toString())
            if (epoch == null) { host.toast("Data o ora non valide (es. 2026-12-17 e 14:05)"); return@button }
            val refText = refF.text.toString()
            val (prog, ref) = if (existing != null && refText.trim().uppercase() == existing.theirRef) existing.theirProgram to existing.theirRef else Logbook.parseRef(refText)
            val kind = LogModes.rstKind(mode)
            if (existing == null) {
                lb.save(now, QsoDraft(call, hz, mode, rsF.text.toString(), rrF.text.toString(), prog, ref, epoch))
            } else {
                lb.update(opId, existing.copy(
                    call = call, freqHz = hz, mode = mode, epochSec = epoch,
                    rstSent = Logbook.cleanRst(rsF.text.toString(), kind.default), rstRcvd = Logbook.cleanRst(rrF.text.toString(), kind.default),
                    theirProgram = prog, theirRef = ref))
            }
            persist(); card.dismiss(); changed()
        }
        card.show()
    }

    // ================================================================== ESPORTAZIONE ADIF
    private var pendingSave: ByteArray? = null

    private fun adifBytes(op: Operation): ByteArray = Adif.toAdif(op, lb.myCall, now()).toByteArray(Charsets.UTF_8)

    private fun shareAdif(op: Operation) {
        if (op.qsos.isEmpty()) { host.toast("Nessun QSO da esportare"); return }
        if (lb.myCall.isEmpty()) {
            kit.Card("Manca il tuo nominativo", null, titleColor = kit.amber)
                .add(kit.label("Nel file ADIF non c'è il tuo nominativo (campo STATION_CALLSIGN). QRZ e altri programmi lo usano per associare i QSO al tuo logbook. " +
                    "Puoi scriverlo nella schermata Logbook, in «Mio nominativo».", 15f, kit.text))
                .button("Indietro").button("Condividi comunque", kit.amber, kit.dark) { doShare(op) }.show()
            return
        }
        doShare(op)
    }

    private fun doShare(op: Operation) {
        try {
            val dir = File(a.filesDir, AdifProvider.DIR); dir.mkdirs()
            val name = Logbook.fileName(op)
            File(dir, name).writeBytes(adifBytes(op))
            val uri = Uri.parse("content://${AdifProvider.AUTHORITY}/${Uri.encode(name)}")
            val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, "${op.name} (ADIF)")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(name, uri)
            host.log("Logbook: condivido $name (${op.qsos.size} QSO)")
            a.startActivity(Intent.createChooser(send, "Condividi il file ADIF"))
        } catch (e: Exception) {
            host.log("Logbook: condivisione non riuscita: ${e.message}")
            kit.notice(UiKit.Kind.ERROR, "Condivisione non riuscita", null, e.message ?: e.toString()).button("Chiudi", kit.amber, kit.dark).show()
        }
    }

    private fun saveAdifToDevice(op: Operation) {
        if (op.qsos.isEmpty()) { host.toast("Nessun QSO da esportare"); return }
        pendingSave = adifBytes(op)
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, Logbook.fileName(op))
        try { a.startActivityForResult(i, REQ_SAVE_ADIF) }
        catch (e: Exception) {
            pendingSave = null
            kit.notice(UiKit.Kind.ERROR, "Selettore file non disponibile", null, "Impossibile aprire il selettore di file: ${e.message}")
                .button("Chiudi", kit.amber, kit.dark).show()
        }
    }

    /** Risultato del selettore file: scrive il .adi dove l'utente ha scelto. Ritorna true se il codice era il nostro. */
    fun onResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_SAVE_ADIF) return false
        val bytes = pendingSave; pendingSave = null
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (bytes == null || uri == null) return true
        try {
            a.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw java.io.IOException("scrittura non riuscita")
            host.toast("File ADIF salvato")
            host.log("Logbook: file ADIF salvato (${bytes.size} byte)")
        } catch (e: Exception) {
            host.log("Logbook: salvataggio ADIF non riuscito: ${e.message}")
            kit.notice(UiKit.Kind.ERROR, "Salvataggio non riuscito", null, e.message ?: e.toString()).button("Chiudi", kit.amber, kit.dark).show()
        }
        return true
    }

    private companion object {
        const val REQ_SAVE_ADIF = 3
    }
}
