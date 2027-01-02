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
import g106.core.Dupe
import g106.core.LogModes
import g106.core.Logbook
import g106.core.ModeSel
import g106.core.NameBook
import g106.core.Operation
import g106.core.Protocol
import g106.core.Qso
import g106.core.QsoDraft
import g106.core.QsoRole
import g106.core.RstKind
import g106.core.Spot
import g106.core.SpotTag
import g106.core.Spots
import java.io.File
import java.util.Locale

/**
 * Logbook di campo: pannello rapido in basso (apertura automatica in TX su uno spot o a mano con «＋ Log»), schermata
 * «Logbook» del menu (TX trigger, Mia attivazione / Hunter, operazioni, elenco QSO con modifica ed eliminazione) ed
 * esportazione ADIF (condivisione Android o salvataggio su file). Le regole sono nel core ([Logbook], [Adif]):
 * qui ci sono solo viste e file. Tutto gira sul thread UI. I testi vengono da [Lang] (italiano / inglese).
 *
 * Il nome dell'operatore è solo un'etichetta di supporto: sta in una cache a parte ([NameBook], names.json) e non entra mai
 * nel QSO, nel file del Logbook né nell'ADIF.
 */
class LogbookUi(private val a: Activity, private val kit: UiKit, private val host: Host, private val lang: Lang) {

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
        /** Il «Mio nominativo» è stato modificato: chi mostra gli spot deve rifare il filtro (default: niente). */
        fun ownCallChanged() {}
    }

    private fun s(id: Int): String = lang.s(id)
    private fun s(id: Int, vararg args: Any): String = lang.s(id, *args)

    // ------------------------------------------------------------------ dati
    private val file = File(a.filesDir, "logbook.json")
    private val nameFile = File(a.filesDir, "names.json")
    private val lb: Logbook = load()
    private val names: NameBook = loadNames()
    private val prefs = a.getSharedPreferences("g106scope", Context.MODE_PRIVATE)
    private val lookup = NameLookup(prefs)
    private var dirty = false

    /** Auto self-spot sul DX-Cluster Telnet (impostazioni nelle preferenze; il Logbook non ne sa niente). */
    private var statusRefresh: (() -> Unit)? = null
    private val autoSpot = AutoSpotController(prefs, { host.log(it) }, { r -> a.runOnUiThread(r) }) { statusRefresh?.invoke() }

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

    private fun loadNames(): NameBook = try {
        if (nameFile.exists()) NameBook.fromJson(nameFile.readText(Charsets.UTF_8)) else NameBook()
    } catch (_: Exception) {
        NameBook()   // la rubrica dei nomi è solo una comodità: se è rovinata si riparte vuoti
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw java.io.IOException("rinomina non riuscita")
        }
    }

    private fun persist() {
        dirty = false
        try {
            writeAtomic(file, lb.toJson())
        } catch (e: Exception) {
            host.log("Logbook: salvataggio non riuscito: ${e.message}")
            host.toast(s(R.string.lb_persist_fail))
        }
    }

    private fun persistNames() {
        try { writeAtomic(nameFile, names.toJson()) } catch (e: Exception) { host.log("Rubrica nomi: salvataggio non riuscito: ${e.message}") }
    }

    /** Scrive su disco le modifiche rimaste in memoria (campi di testo): chiamato quando l'app va in background. */
    fun flush() { if (dirty) persist() }

    // ------------------------------------------------------------------ testi derivati dal core
    private fun roleLabel(r: QsoRole) = s(if (r == QsoRole.ACTIVATION) R.string.lb_role_act else R.string.lb_role_hunt)

    /** Nome dell'operazione nella lingua scelta («Operazione 2026-12-17 (2)» / «Session 2026-12-17 (2)»). */
    private fun opTitle(op: Operation): String {
        val p = Logbook.parseOpName(op.name) ?: return op.name
        return s(R.string.lb_op_name, p.first) + if (p.second > 1) " (${p.second})" else ""
    }

    /** Riga per la voce di menu: ruolo, trigger e QSO di oggi. */
    fun summary(): String {
        val n = lb.current(now())?.qsos?.size ?: 0
        return s(R.string.lb_summary, roleLabel(if (lb.activation) QsoRole.ACTIVATION else QsoRole.HUNTER),
            s(if (lb.txTrigger) R.string.on_label else R.string.off_label), n)
    }

    /** «Mio nominativo» configurato nel menu (già pulito: maiuscolo, solo lettere/cifre/«/»). Serve a non mostrare i propri spot. */
    fun myCall(): String = lb.myCall

    // ================================================================== UNIONE QSO FT8 (solo aggiunte, usate da Ft8MergeUi)
    /** Tutti i QSO di tutte le operazioni (copia per riconoscere i doppioni). */
    fun allQsos(): List<Qso> = lb.operations.flatMap { it.qsos }

    /** Nome dell'operazione odierna nella lingua scelta (si crea da sola al primo QSO, come sempre). */
    fun todayTitle(): String = lb.current(now())?.let { opTitle(it) } ?: s(R.string.lb_op_name, Logbook.dayOf(now()))

    /** Ruolo con cui verrebbe salvato un QSO adesso (Mia attivazione / Hunter). */
    fun roleNow(): String = roleLabel(if (lb.activation) QsoRole.ACTIVATION else QsoRole.HUNTER)

    /** Aggiunge QSO importati all'operazione odierna con le stesse regole di un QSO a mano. Niente auto self-spot. Ritorna quanti. */
    fun addImported(drafts: List<QsoDraft>): Int {
        if (drafts.isEmpty()) return 0
        for (d in drafts) lb.save(now(), d)
        persist()
        changed()
        return drafts.size
    }

    // ================================================================== PANNELLO RAPIDO
    val panel = LinearLayout(a)
    /** Tastino discreto per aprire a mano il log rapido (va nella riga sotto lo scope). */
    val quickButton: Button = kit.pill(s(R.string.lb_quick_btn), kit.panel, kit.cyan, 12f).apply { setOnClickListener { openManual() } }

    private val callEdit = EditText(a)
    private val refEdit = EditText(a)
    private val nameView = TextView(a)
    private val dupeView = TextView(a)
    private val nameRow = LinearLayout(a)
    private val infoView = TextView(a)
    private val sentBox = TextView(a)
    private val rcvdBox = TextView(a)
    private val chips = ArrayList<Button>()
    private val saveBtn: Button = kit.pill(s(R.string.lb_save), kit.amber, kit.dark, 16f)
    private val closeBtn: Button = kit.pill("✕", kit.panel, kit.text, 16f)

    private var quickOpen = false
    private var quickSpot: Spot? = null
    private var settingText = false
    private lateinit var callField: SuggestedField
    private lateinit var refField: SuggestedField
    private var modeOverride: ModeSel? = null
    private var rstSent = "59"
    private var rstRcvd = "59"
    private var rstTouched = false
    private var rstTarget = 0
    private var shownKind = RstKind.PHONE
    // nome dell'operatore mostrato sotto il nominativo (solo visualizzazione)
    private var nameKey = ""
    private var nameText = ""
    private var nameUser = false
    private var nameBusy = false
    private val nameDebounce = Runnable { syncName() }
    private val sized = ArrayList<Triple<View, Int, Int>>()

    /**
     * Campo precompilato da uno spot (nominativo, referenza). [isSuggested] è vero finché il valore è quello proposto:
     * si azzera quando l'utente lo conferma (tasto Fatto) o inizia a scrivere. Alla prima modifica da tastiera il valore
     * suggerito sparisce del tutto e resta solo ciò che l'utente ha digitato (mai «IU6WSC» + «X» = «IU6WSCX»);
     * anche un Backspace su un valore suggerito lo svuota per intero. Le impostazioni da codice ([set]) non contano.
     */
    private inner class SuggestedField(val edit: EditText) {
        var isSuggested = false
            private set
        private var proposed = ""
        private var userEdit = false
        private var typed = ""

        init {
            // registrato per primo: gli altri ascoltatori del campo vedono già il testo corretto
            edit.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    userEdit = isSuggested && !settingText
                }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!userEdit) return
                    typed = if (count > 0 && s != null) s.subSequence(start, start + count).toString() else ""
                }
                override fun afterTextChanged(e: Editable?) {
                    if (!userEdit || e == null) return
                    userEdit = false
                    val t = e.toString()
                    // solo ciò che l'utente ha scritto; se la tastiera ha riscritto tutta la parola, si toglie il valore suggerito
                    val user = Spots.replaceSuggested(proposed, t, typed)
                    isSuggested = false
                    edit.setTextColor(kit.text)
                    if (user != t) {
                        settingText = true
                        try { edit.setText(user); edit.setSelection(user.length) } finally { settingText = false }
                    }
                }
            })
            // il tocco seleziona il valore suggerito: è chiaro che si sta per sostituirlo (il testo però viene svuotato comunque)
            edit.setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_UP && isSuggested) edit.post { if (isSuggested) edit.selectAll() }
                false
            }
            edit.setOnEditorActionListener { _, _, _ -> accept(); false }
        }

        /** Imposta il valore da codice. [suggested]: è una proposta dello spot (grigia) e non ancora confermata. */
        fun set(text: String, suggested: Boolean) {
            settingText = true
            try { edit.setText(text) } finally { settingText = false }
            proposed = text; userEdit = false; typed = ""
            isSuggested = suggested && text.isNotEmpty()
            edit.setTextColor(if (isSuggested) kit.dim else kit.text)
        }

        /** L'utente accetta il valore proposto così com'è. */
        fun accept() {
            if (!isSuggested) return
            isSuggested = false
            edit.setTextColor(kit.text)
        }
    }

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
        styleEdit(callEdit, s(R.string.lb_hint_call), 18f).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        styleEdit(refEdit, s(R.string.lb_hint_ref), 13f).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        // nominativo e referenza proposti da uno spot restano grigi (isSuggested) finché non si conferma o si scrive:
        // il primo carattere sostituisce del tutto il valore proposto
        callField = SuggestedField(callEdit)
        refField = SuggestedField(refEdit)
        callEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (settingText) return
                updateDupe()
                // il nome si cerca quando ci si ferma di scrivere, non a ogni tasto
                callEdit.removeCallbacks(nameDebounce); callEdit.postDelayed(nameDebounce, 700)
            }
        })

        saveBtn.setOnClickListener { saveQuick() }
        closeBtn.setOnClickListener { closeQuick() }
        nameView.textSize = 11f; nameView.maxLines = 1; nameView.isClickable = true
        nameView.setPadding(px(10), 0, px(10), 0); nameView.gravity = Gravity.CENTER_VERTICAL
        nameView.setOnClickListener { askName() }
        dupeView.textSize = 10.5f; dupeView.typeface = Typeface.DEFAULT_BOLD; dupeView.maxLines = 1; dupeView.gravity = Gravity.CENTER
        dupeView.setPadding(px(7), 0, px(7), 0); dupeView.visibility = View.GONE
        dupeView.setTooltipText(s(R.string.lb_dupe_tip))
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
            addView(sentBox.sz(38, 34), kit.lp(kit.h(76), kit.h(38), r = gap))
            addView(rcvdBox.sz(38, 34), kit.lp(kit.h(76), kit.h(38), r = gap))
            for ((i, c) in chips.withIndex()) addView(c.sz(38, 34), kit.lp(0, kit.h(38), 1f, r = if (i == chips.size - 1) 0 else gap))
        }
        panel.addView(row1, kit.lp(kit.MATCH, kit.WRAP))
        // sotto il nominativo: a sinistra il nome (piccolo), a destra l'eventuale avviso «già collegato» (compatto, solo informativo)
        nameRow.orientation = LinearLayout.HORIZONTAL; nameRow.gravity = Gravity.CENTER_VERTICAL
        nameRow.addView(nameView, kit.lp(0, kit.MATCH, 1f)); nameRow.addView(dupeView, kit.lp(kit.WRAP, kit.h(15)))
        panel.addView(nameRow.sz(18, 16), kit.lp(kit.MATCH, kit.h(18)))
        panel.addView(row2, kit.lp(kit.MATCH, kit.WRAP, t = px(2)))
        panel.addView(row3, kit.lp(kit.MATCH, kit.WRAP, t = gap))
        quickButton.sz(34, 30)
        applyKind(); updateBoxes(); renderName()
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
        paint(sentBox, s(R.string.lb_rst_sent), rstSent, rstTarget == 0)
        paint(rcvdBox, s(R.string.lb_rst_rcvd), rstRcvd, rstTarget == 1)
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

    private fun smallInput(initial: String, caps: Boolean): EditText = EditText(a).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or (if (caps) InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS else 0)
        setSingleLine(); textSize = 24f; typeface = Typeface.MONOSPACE
        setTextColor(kit.amber); gravity = Gravity.CENTER; background = kit.rounded(kit.rowBg, 14)
        setText(initial); selectAll()
    }

    private fun askRst(which: Int) {
        val input = smallInput(if (which == 0) rstSent else rstRcvd, true)
        val card = kit.Card(s(if (which == 0) R.string.lb_rst_sent_title else R.string.lb_rst_rcvd_title), s(R.string.lb_rst_examples))
        card.add(input, kit.lp(kit.MATCH, kit.h(60)))
        card.button(s(R.string.btn_cancel)).button(s(R.string.btn_ok), kit.amber, kit.dark) {
            val v = Logbook.cleanRst(input.text.toString(), shownKind.default)
            rstTouched = true
            if (which == 0) rstSent = v else rstRcvd = v
            updateBoxes()
        }.show()
        input.requestFocus()
    }

    private fun chooseMode() {
        val cur = currentMode().label
        kit.chooser(s(R.string.lb_mode_title), LogModes.LABELS, LogModes.LABELS.indexOf(cur)) {
            modeOverride = LogModes.of(LogModes.LABELS[it]); tick()
        }
    }

    // ---- nome dell'operatore (solo visualizzazione)
    private fun renderName() {
        if (nameText.isEmpty() && nameBusy) {
            nameView.text = s(R.string.lb_name_searching); nameView.setTextColor(Color.argb(120, 150, 170, 195))
        } else if (nameText.isEmpty()) {
            nameView.text = s(R.string.lb_name_add); nameView.setTextColor(Color.argb(150, 150, 170, 195))
        } else {
            nameView.text = nameText; nameView.setTextColor(Color.rgb(176, 196, 220))
        }
    }

    private fun callOf(edit: EditText) = Logbook.cleanCall(edit.text.toString())

    /** Allinea il nome mostrato al nominativo scritto: dalla rubrica se già noto, altrimenti (se permesso) con una ricerca discreta. */
    private fun syncName() {
        val call = callOf(callEdit)
        val key = if (Logbook.isValidCall(call)) Spots.baseCall(call) else ""
        if (key == nameKey) return
        nameKey = key; nameUser = false; nameBusy = false
        nameText = if (key.isEmpty()) "" else names.get(call) ?: ""
        // il cluster a volte dichiara il nome nel commento («op Mario»): se c'è si usa subito, senza rete
        if (key.isNotEmpty() && nameText.isEmpty()) {
            val sp = quickSpot
            if (sp != null && NameLookup.keyOf(sp.call) == key) NameBook.fromComment(sp.comment)?.let { c ->
                nameText = c; names.put(call, c, now()); persistNames()
            }
        }
        renderName()
        if (key.isNotEmpty() && nameText.isEmpty() && lb.nameLookup) {
            nameBusy = lookup.fetch(key) { found ->
                if (found != null) { names.put(call, found, now()); persistNames() }
                if (key == nameKey) {
                    nameBusy = false
                    if (found != null && !nameUser) nameText = found
                    renderName()
                }
            }
            if (nameBusy) renderName()
        }
    }

    // ---- avviso «già collegato» (solo informativo, mai blocca il salvataggio)
    private fun bandText(b: String) = b.lowercase()

    /** Testo compatto dell'avviso: «DUPE 20m» (stessa banda) oppure «Già 40m,15m» / «WKD 40m,15m» (altre bande). */
    private fun dupeText(d: Dupe, band: String): String = when {
        d.sameBand -> s(R.string.lb_dupe_same, bandText(band))
        d.otherBands.isEmpty() -> s(R.string.lb_dupe_any)
        else -> s(R.string.lb_dupe_other, d.otherBands.take(2).joinToString(",") { bandText(it) } +
            if (d.otherBands.size > 2) " +${d.otherBands.size - 2}" else "")
    }

    /** Colori dell'avviso: stessa banda = ambra ben visibile, altra banda = grigio-azzurro discreto. */
    private fun styleDupe(tv: TextView, d: Dupe?, band: String) {
        if (d == null) { tv.visibility = View.GONE; return }
        val txt = dupeText(d, band)
        if (tv.visibility == View.VISIBLE && tv.text.toString() == txt) return   // invariato: niente lavoro a 10 Hz
        tv.text = txt
        if (d.sameBand) { tv.setTextColor(kit.dark); tv.background = kit.rounded(kit.amber, 6) }
        else { tv.setTextColor(Color.rgb(150, 190, 215)); tv.background = kit.rounded(kit.rowBg, 6, kit.panelHi) }
        tv.visibility = View.VISIBLE
    }

    private fun updateDupe() {
        val call = callOf(callEdit)
        val band = Bands.of(host.dialHz())
        styleDupe(dupeView, if (Logbook.isValidCall(call)) lb.dupe(now(), call, band) else null, band)
    }

    private fun askName() {
        val call = callOf(callEdit)
        val input = smallInput(nameText, false).apply { textSize = 20f; typeface = Typeface.DEFAULT; hint = s(R.string.lb_name_hint); setHintTextColor(kit.dim) }
        val card = kit.Card(s(R.string.lb_name_title) + if (call.isNotEmpty()) " · $call" else "", s(R.string.lb_name_sub))
        card.add(input, kit.lp(kit.MATCH, kit.h(56)))
        card.button(s(R.string.btn_cancel)).button(s(R.string.btn_ok), kit.amber, kit.dark) {
            nameText = NameBook.clean(input.text.toString()); nameUser = true; renderName()
        }.show()
        input.requestFocus()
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
        val t = if (hz <= 0) s(R.string.lb_info_nolink)
        else s(R.string.lb_info_fmt, Logbook.mhzText(hz), m.label, Bands.of(hz).ifEmpty { "—" })
        if (infoView.text.toString() != t) infoView.text = t
        updateDupe()
        infoView.setTextColor(if (hz <= 0) kit.amber else kit.dim)
    }

    /** Spot su cui è la radio, da proporre nel pannello: mai il proprio nominativo (l'elenco mostrato è già filtrato, qui si ricontrolla). */
    private fun spotToSuggest(): Spot? = host.spotAtDial()?.takeUnless { Spots.isOwn(it.call, lb.myCall) }

    private fun openQuick(spot: Spot?, focusCall: Boolean) {
        if (quickOpen) { if (focusCall) focusCallField(); return }   // mai due pannelli: se è già aperto non si tocca
        quickSpot = spot; modeOverride = null; rstTouched = false; rstTarget = 0
        callField.set(spot?.call ?: "", spot != null)
        refField.set(spot?.ref ?: "", spot != null)
        shownKind = LogModes.rstKind(currentMode())
        rstSent = shownKind.default; rstRcvd = shownKind.default
        applyKind(); updateBoxes()
        nameKey = ""; nameText = ""; nameUser = false; nameBusy = false; renderName(); syncName(); updateDupe()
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
        callEdit.removeCallbacks(nameDebounce)
        hideKeyboard()
        callEdit.clearFocus(); refEdit.clearFocus()
        panel.visibility = View.GONE
    }

    /** Tastino «＋ Log»: apre il pannello (se la radio è su uno spot lo propone in grigio, altrimenti nominativo da scrivere). */
    private fun openManual() = openQuick(spotToSuggest(), focusCall = true)

    /** La radio è passata da RX a TX: con «TX trigger» attivo e la radio su uno spot si apre il pannello (una sola volta). */
    fun onTxStart() {
        if (!lb.txTrigger || quickOpen) return
        val spot = spotToSuggest() ?: return
        openQuick(spot, focusCall = false)
    }

    /** Attività e referenza della stazione chiamata: se non si è toccata la referenza dello spot vale l'attività dello spot. */
    private fun programFor(refText: String): Pair<String, String> {
        val t = refText.trim().uppercase().replace(" ", "")
        val sp = quickSpot
        if (sp != null && t.isNotEmpty() && t == sp.ref.uppercase()) {
            val p = SpotTag.primary(sp.tags)
            if (p != 0) return SpotTag.label(p) to t
        }
        return Logbook.parseRef(t)
    }

    /** Ricorda nella rubrica il nome mostrato (o lo dimentica se l'utente l'ha svuotato). Mai nel QSO né nell'ADIF. */
    private fun rememberName(call: String, name: String, userEdited: Boolean) {
        val changed = if (userEdited || name.isNotEmpty()) names.put(call, name, now()) else false
        if (changed || name.isNotEmpty()) persistNames()
    }

    private fun saveQuick() {
        val call = Logbook.cleanCall(callEdit.text.toString())
        if (!Logbook.isValidCall(call)) { host.toast(s(R.string.lb_err_call)); focusCallField(); return }
        val hz = host.dialHz()
        if (hz <= 0) { host.toast(s(R.string.lb_err_nofreq)); return }
        val (prog, ref) = programFor(refEdit.text.toString())
        val mode = currentMode()
        val saved = lb.save(now(), QsoDraft(call, hz, mode, rstSent, rstRcvd, prog, ref)).second
        persist()
        autoSpot.onQsoSaved(saved, lb.myCall)          // dopo il salvataggio; l'invio gira in un thread a parte
        if (nameKey.isNotEmpty() && nameKey == Spots.baseCall(call)) rememberName(call, nameText, nameUser)
        host.toast(s(R.string.lb_saved, call, Bands.of(hz).ifEmpty { Logbook.mhzText(hz) }, mode.label))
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
            text = s(if (on) R.string.on_label else R.string.off_label); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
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

    /** Sezione «Auto self-spot» (solo in Mia attivazione): interruttore, soglia 1/3/5, nodo Telnet e micro-stato. */
    private fun autoSpotSection(card: UiKit.Card, refill: () -> Unit) {
        section(card, s(R.string.as_title), s(R.string.as_hint))
        card.add(switchRow(s(R.string.as_toggle_t), s(R.string.as_toggle_s), autoSpot.enabled) {
            autoSpot.enabled = !autoSpot.enabled; refill()
        }, kit.lp(kit.MATCH, kit.h(72), t = px(4)))
        if (!autoSpot.enabled) { statusRefresh = null; return }

        card.add(kit.label(s(R.string.as_after), 13f, kit.text), kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
        val (seg, select) = kit.segmented(AutoSpotController.THRESHOLDS.map { it.toString() }) { i ->
            autoSpot.threshold = AutoSpotController.THRESHOLDS[i]; refill()
        }
        card.add(seg, kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
        select(AutoSpotController.THRESHOLDS.indexOf(autoSpot.threshold).coerceAtLeast(0))

        card.add(kit.label(s(R.string.as_node), 13f, kit.text), kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
        val hostF = field(s(R.string.as_host_h), autoSpot.host, false) { autoSpot.host = it }
        hostF.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        val portF = field(s(R.string.as_port_h), autoSpot.portText, false) { autoSpot.portText = it }
        portF.inputType = InputType.TYPE_CLASS_NUMBER
        card.add(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(hostF, kit.lp(0, kit.h(46), 2.4f, r = px(6)))
            addView(portF, kit.lp(0, kit.h(46), 1f))
        }, kit.lp(kit.MATCH, kit.WRAP, t = px(4)))

        val st = kit.label(autoSpot.statusText(lang), 12f, kit.cyan)
        card.add(st, kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        statusRefresh = { st.text = autoSpot.statusText(lang) }
        card.add(kit.label(s(R.string.as_note), 11f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
    }

    fun showScreen() {
        val card = kit.Card(s(R.string.lb_title), s(R.string.lb_sub), tall = true)
        fun fill() {
            card.body.removeAllViews()
            card.add(switchRow(s(R.string.lb_trigger_t), s(R.string.lb_trigger_s), lb.txTrigger) {
                lb.txTrigger = !lb.txTrigger; persist(); fill()
            }, kit.lp(kit.MATCH, kit.h(72), t = px(4)))
            if (lb.txTrigger && !host.dxOn()) {
                card.add(kit.label(s(R.string.lb_trigger_warn), 12f, kit.amber), kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
            }

            section(card, s(R.string.lb_how_t), s(R.string.lb_how_h))
            val (seg, select) = kit.segmented(listOf(s(R.string.lb_role_act), s(R.string.lb_role_hunt))) { i ->
                lb.activation = i == 0; persist(); fill()
            }
            select(if (lb.activation) 0 else 1)
            card.add(seg, kit.lp(kit.MATCH, kit.WRAP))
            if (lb.activation) {
                val warn = kit.label("", 12f, kit.amber)
                fun check() {
                    warn.text = when {
                        !Logbook.looksLikePota(lb.myPota) -> s(R.string.lb_warn_pota)
                        !Logbook.looksLikeSota(lb.mySota) -> s(R.string.lb_warn_sota)
                        else -> ""
                    }
                }
                card.add(labeled(s(R.string.lb_pota_l), field(s(R.string.lb_pota_h), lb.myPota, true) {
                    lb.myPota = Logbook.cleanRefList(it); dirty = true; check()
                }), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
                card.add(labeled(s(R.string.lb_sota_l), field(s(R.string.lb_sota_h), lb.mySota, true) {
                    lb.mySota = Logbook.cleanRefList(it).replace(",", ""); dirty = true; check()
                }), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
                card.add(kit.label(s(R.string.lb_act_note), 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
                card.add(warn, kit.lp(kit.MATCH, kit.WRAP))
                check()
                autoSpotSection(card) { fill() }
            } else {
                statusRefresh = null
                card.add(kit.label(s(R.string.lb_hunter_note), 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
            }
            card.add(labeled(s(R.string.lb_mycall_l), field(s(R.string.lb_mycall_h), lb.myCall, true) {
                lb.myCall = Logbook.cleanCall(it); dirty = true
                host.ownCallChanged()          // gli spot mostrati si rifiltrano subito (l'auto self-spot legge lb.myCall da sé)
            }), kit.lp(kit.MATCH, kit.WRAP, t = px(12)))

            section(card, s(R.string.lb_names_t), s(R.string.lb_names_h))
            val (nseg, nselect) = kit.segmented(listOf(s(R.string.off_label), s(R.string.on_label))) { i ->
                lb.nameLookup = i == 1; persist(); fill()
            }
            card.add(kit.label(s(R.string.lb_names_online), 13f, kit.text), kit.lp(kit.MATCH, kit.WRAP))
            card.add(nseg, kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
            nselect(if (lb.nameLookup) 1 else 0)
            if (lb.nameLookup) card.add(kit.label(s(R.string.lb_names_note), 11f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
            if (lb.nameLookup) {
                card.add(kit.label(s(R.string.lb_cb_t), 13f, kit.text), kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
                val prov = prefs.getString(NameLookup.PREF_PROVIDER, "") ?: ""
                val (cseg, cselect) = kit.segmented(listOf(s(R.string.lb_cb_none), s(R.string.lb_cb_qrz), s(R.string.lb_cb_hamqth))) { i ->
                    prefs.edit().putString(NameLookup.PREF_PROVIDER, listOf(NameLookup.PROV_NONE, NameLookup.PROV_QRZ, NameLookup.PROV_HAMQTH)[i]).apply()
                    lookup.reset(); fill()
                }
                card.add(cseg, kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
                cselect(when (prov) { NameLookup.PROV_QRZ -> 1; NameLookup.PROV_HAMQTH -> 2; else -> 0 })
                if (prov == NameLookup.PROV_QRZ || prov == NameLookup.PROV_HAMQTH) {
                    val u = field(s(R.string.lb_cb_user), prefs.getString(NameLookup.PREF_USER, "") ?: "", false) {
                        prefs.edit().putString(NameLookup.PREF_USER, it.trim()).apply(); lookup.reset()
                    }
                    u.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    val pw = field(s(R.string.lb_cb_pass), prefs.getString(NameLookup.PREF_PASS, "") ?: "", false) {
                        prefs.edit().putString(NameLookup.PREF_PASS, it).apply(); lookup.reset()
                    }
                    pw.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    card.add(u, kit.lp(kit.MATCH, kit.h(46), t = px(6)))
                    card.add(pw, kit.lp(kit.MATCH, kit.h(46), t = px(6)))
                    card.add(kit.label(s(R.string.lb_cb_note), 11f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
                }
            }
            card.add(kit.pill(s(R.string.lb_names_clear, names.size), kit.rowBg, kit.text, 14f).apply {
                setOnClickListener { names.clear(); persistNames(); host.toast(s(R.string.lb_names_cleared)); fill() }
            }, kit.lp(kit.MATCH, kit.h(44), t = px(8)))

            section(card, s(R.string.lb_ops_t), s(R.string.lb_ops_h))
            card.add(kit.pill(s(R.string.lb_add_qso), kit.panel, kit.cyan, 15f).apply {
                setOnClickListener { showEditor(null) }
            }, kit.lp(kit.MATCH, kit.h(48)))
            val cur = lb.current(now())
            if (cur == null) {
                card.add(opRow(s(R.string.lb_op_name, Logbook.dayOf(now())), s(R.string.lb_op_none), true, kit.panel, null),
                    kit.lp(kit.MATCH, kit.h(58), t = px(8)))
            }
            for (op in lb.operations.sortedWith(compareByDescending<Operation> { it.day }.thenByDescending { it.id })) {
                val isCur = cur != null && cur.id == op.id
                card.add(opRow(opTitle(op), s(R.string.lb_op_sub, op.qsos.size, op.greenCount, op.day), isCur,
                    if (isCur) kit.panelHi else kit.panel) { showOperation(op.id) }, kit.lp(kit.MATCH, kit.h(58), t = px(8)))
            }
            card.add(kit.pill(s(R.string.lb_new_op), kit.rowBg, kit.text, 14f).apply {
                setOnClickListener { confirmNewOperation() }
            }, kit.lp(kit.MATCH, kit.h(44), t = px(10)))
        }
        mainFill = { fill() }
        fill()
        card.button(s(R.string.btn_close), kit.amber, kit.dark).onDismiss { mainFill = null; flush() }.show()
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
        kit.Card(s(R.string.lb_newop_t), null, titleColor = kit.amber)
            .add(kit.label(s(R.string.lb_newop_m), 15f, kit.text))
            .button(s(R.string.btn_cancel)).button(s(R.string.lb_create), kit.amber, kit.dark) {
                val op = lb.newOperation(now()); persist(); host.log("Logbook: creata ${op.name}"); changed()
            }.show()
    }

    // ------------------------------------------------------------------ una operazione
    private fun showOperation(opId: Long) {
        val first = lb.operation(opId) ?: return
        val card = kit.Card(opTitle(first), null, tall = true)
        fun fill() {
            val op = lb.operation(opId)
            if (op == null) { card.dismiss(); return }
            card.body.removeAllViews()
            val isCur = lb.current(now())?.id == op.id
            card.add(kit.label(s(R.string.lb_op_head, op.qsos.size, op.greenCount, op.day) +
                (if (isCur) " " + s(R.string.lb_op_current) else ""), 13f, kit.dim))
            val actions = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(kit.pill(s(R.string.lb_save_adi), kit.panel, kit.text, 14f).apply { setOnClickListener { saveAdifToDevice(op) } }, kit.lp(0, kit.h(46), 1f, r = px(6)))
                if (!isCur) addView(kit.pill(s(R.string.lb_make_current), kit.panel, kit.text, 14f).apply {
                    setOnClickListener { lb.select(op.id, now()); persist(); changed() }
                }, kit.lp(0, kit.h(46), 1f, r = px(6)))
                addView(kit.pill(s(R.string.lb_delete), kit.red, Color.WHITE, 14f).apply { setOnClickListener { confirmDeleteOperation(op, card) } }, kit.lp(0, kit.h(46), 1f))
            }
            card.add(actions, kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
            if (op.qsos.isEmpty()) {
                card.add(kit.label(s(R.string.lb_op_empty), 14f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(16)))
            } else {
                card.add(kit.label(s(R.string.lb_op_legend), 11f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(10)))
            }
            for (q in op.qsos.asReversed()) card.add(qsoRow(op, q), kit.lp(kit.MATCH, kit.WRAP, t = px(6)))
        }
        opFill = { fill() }
        fill()
        card.button(s(R.string.btn_close)).button(s(R.string.lb_share), kit.amber, kit.dark, dismiss = false) {
            lb.operation(opId)?.let { shareAdif(it) }
        }.onDismiss { opFill = null }.show()
    }

    private fun qsoRow(op: Operation, q: Qso): View {
        val act = q.role == QsoRole.ACTIVATION
        val ref = if (q.theirRef.isNotEmpty()) " · " + s(R.string.lb_row_ref, q.theirProgram.ifEmpty { s(R.string.lb_ref_word) }, q.theirRef) else ""
        val name = names.get(q.call)
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            background = kit.shape(if (act) Color.rgb(20, 80, 52) else Color.rgb(46, 60, 84), 12); isClickable = true
            setPadding(px(12), px(6), px(12), px(6))
            addView(kit.label("${Logbook.timeText(q.epochSec)}  ${q.call}", 16f, if (act) Color.rgb(196, 248, 214) else Color.WHITE, true))
            // il nome (se noto) sta subito sotto il nominativo, piccolo e in secondo piano
            if (name != null) addView(kit.label(name, 10f, if (act) Color.rgb(150, 196, 170) else Color.rgb(160, 176, 200)))
            addView(kit.label(s(R.string.lb_row_detail, Logbook.mhzText(q.freqHz), q.band, q.mode.label, q.rstSent, q.rstRcvd, ref),
                12f, if (act) Color.rgb(170, 214, 188) else Color.rgb(200, 212, 230)))
            setOnClickListener { showEditor(q, op.id) }
        }
    }

    private fun confirmDeleteOperation(op: Operation, opCard: UiKit.Card) {
        kit.Card(s(R.string.lb_delop_t), null, titleColor = kit.errColor)
            .add(kit.label(s(R.string.lb_delop_m, opTitle(op), op.qsos.size), 15f, kit.text))
            .button(s(R.string.btn_cancel)).button(s(R.string.lb_delete), kit.red, Color.WHITE) {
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
        val callF = field(s(R.string.lb_ed_call_h), existing?.call ?: "", true)
        val nameF = field(s(R.string.lb_name_hint), existing?.let { names.get(it.call) } ?: "", false)
        val freqF = field(s(R.string.lb_ed_freq_h), if (hz0 > 0) String.format(Locale.US, "%.6f", hz0 / 1e6) else "", false)
        freqF.inputType = InputType.TYPE_CLASS_PHONE
        val rsF = field("RST", existing?.rstSent ?: kind0.default, true)
        val rrF = field("RST", existing?.rstRcvd ?: kind0.default, true)
        val refF = field(s(R.string.lb_ed_ref_h), existing?.theirRef ?: "", true)
        val dateF = field(s(R.string.lb_ed_date_h), Logbook.dateText(t0), false)
        val timeF = field(s(R.string.lb_ed_time_h), Logbook.timeText(t0), false)
        val modeBtn = kit.pill("${mode.label} ▾", kit.rowBg, kit.text, 15f)
        modeBtn.setOnClickListener {
            kit.chooser(s(R.string.lb_mode_title), LogModes.LABELS, LogModes.LABELS.indexOf(mode.label)) { i ->
                val old = LogModes.rstKind(mode); mode = LogModes.of(LogModes.LABELS[i]); modeBtn.text = "${mode.label} ▾"
                val nk = LogModes.rstKind(mode)
                // se i rapporti erano ancora quelli predefiniti del modo precedente, seguono il nuovo modo
                if (rsF.text.toString() == old.default) rsF.setText(nk.default)
                if (rrF.text.toString() == old.default) rrF.setText(nk.default)
            }
        }
        // nome operatore: dalla rubrica o con la ricerca discreta quando ci si ferma di scrivere il nominativo; sempre modificabile
        var nameTyped = existing != null && nameF.text.isNotEmpty()
        var settingName = false
        nameF.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { if (!settingName) nameTyped = true }
        })
        val dupeLbl = TextView(a).apply { textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setPadding(px(8), px(1), px(8), px(1)); visibility = View.GONE }
        fun editDupe() {
            val call = Logbook.cleanCall(callF.text.toString())
            val hz = try { Protocol.parseFrequency(freqF.text.toString().trim()) } catch (_: Exception) { 0 }
            val band = Bands.of(hz)
            styleDupe(dupeLbl, if (Logbook.isValidCall(call)) lb.dupe(now(), call, band, opId, existing?.id ?: 0L) else null, band)
        }
        var lastKey = ""
        val nameCheck = Runnable {
            val call = Logbook.cleanCall(callF.text.toString())
            val key = if (Logbook.isValidCall(call)) Spots.baseCall(call) else ""
            if (key != lastKey && !nameTyped) {
                lastKey = key
                val known = if (key.isEmpty()) null else names.get(call)
                settingName = true; nameF.setText(known ?: ""); settingName = false
                if (key.isNotEmpty() && known == null && lb.nameLookup) {
                    if (lookup.fetch(key) { found ->
                        if (found != null) { names.put(call, found, now()); persistNames() }
                        nameF.hint = s(R.string.lb_name_hint)
                        if (found != null && !nameTyped && nameF.text.isEmpty() && key == lastKey) { settingName = true; nameF.setText(found); settingName = false }
                    }) nameF.hint = s(R.string.lb_name_searching)
                }
            }
        }
        callF.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { editDupe(); callF.removeCallbacks(nameCheck); callF.postDelayed(nameCheck, 700) }
        })
        freqF.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { editDupe() }
        })

        fun pair(l1: String, v1: View, l2: String, v2: View) = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(labeled(l1, v1), kit.lp(0, kit.WRAP, 1f, r = px(8))); addView(labeled(l2, v2), kit.lp(0, kit.WRAP, 1f))
        }
        val card = kit.Card(s(if (existing == null) R.string.lb_ed_new else R.string.lb_ed_edit), s(R.string.lb_ed_sub))
        card.add(labeled(s(R.string.lb_ed_call), callF), kit.lp(kit.MATCH, kit.WRAP, t = px(4)))
        card.add(dupeLbl, kit.lp(kit.WRAP, kit.WRAP, t = px(3)))
        card.add(labeled(s(R.string.lb_ed_name), nameF), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.add(pair(s(R.string.lb_ed_freq), freqF, s(R.string.lb_ed_mode), modeBtn), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.add(pair(s(R.string.lb_ed_rs), rsF, s(R.string.lb_ed_rr), rrF), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.add(labeled(s(R.string.lb_ed_ref), refF), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        card.add(pair(s(R.string.lb_ed_date), dateF, s(R.string.lb_ed_time), timeF), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))
        if (existing != null) card.add(kit.label(s(R.string.lb_ed_role, roleLabel(existing.role)), 12f, kit.dim), kit.lp(kit.MATCH, kit.WRAP, t = px(8)))

        editDupe()
        card.button(s(R.string.btn_cancel))
        if (existing != null) card.button(s(R.string.lb_delete), kit.red, Color.WHITE, dismiss = false) {
            lb.deleteQso(opId, existing.id); persist(); card.dismiss(); changed()
        }
        card.button(s(R.string.lb_save), kit.amber, kit.dark, dismiss = false) {
            val call = Logbook.cleanCall(callF.text.toString())
            if (!Logbook.isValidCall(call)) { host.toast(s(R.string.lb_err_call)); return@button }
            val fText = freqF.text.toString().trim()
            val hz = if (fText.isEmpty()) 0 else try { Protocol.parseFrequency(fText) } catch (e: IllegalArgumentException) { host.toast(s(R.string.err_freq)); return@button }
            val epoch = Logbook.parseDateTime(dateF.text.toString(), timeF.text.toString())
            if (epoch == null) { host.toast(s(R.string.lb_err_dt)); return@button }
            val refText = refF.text.toString()
            val (prog, ref) = if (existing != null && refText.trim().uppercase() == existing.theirRef) existing.theirProgram to existing.theirRef else Logbook.parseRef(refText)
            val kind = LogModes.rstKind(mode)
            var added: Qso? = null
            if (existing == null) {
                added = lb.save(now, QsoDraft(call, hz, mode, rsF.text.toString(), rrF.text.toString(), prog, ref, epoch)).second
            } else {
                lb.update(opId, existing.copy(
                    call = call, freqHz = hz, mode = mode, epochSec = epoch,
                    rstSent = Logbook.cleanRst(rsF.text.toString(), kind.default), rstRcvd = Logbook.cleanRst(rrF.text.toString(), kind.default),
                    theirProgram = prog, theirRef = ref))
            }
            persist()
            added?.let { autoSpot.onQsoSaved(it, lb.myCall) }      // i QSO con data nel passato non contano (vedi AutoSpotController)
            // il nome resta solo nella rubrica dell'app (mai nel QSO né nell'ADIF)
            rememberName(call, NameBook.clean(nameF.text.toString()), nameTyped)
            card.dismiss(); changed()
        }
        card.show()
    }

    // ================================================================== ESPORTAZIONE ADIF
    private var pendingSave: ByteArray? = null

    private fun adifBytes(op: Operation): ByteArray = Adif.toAdif(op, lb.myCall, now(), opTitle(op)).toByteArray(Charsets.UTF_8)

    private fun shareAdif(op: Operation) {
        if (op.qsos.isEmpty()) { host.toast(s(R.string.lb_noqso)); return }
        if (lb.myCall.isEmpty()) {
            kit.Card(s(R.string.lb_nocall_t), null, titleColor = kit.amber)
                .add(kit.label(s(R.string.lb_nocall_m), 15f, kit.text))
                .button(s(R.string.lb_back)).button(s(R.string.lb_share_anyway), kit.amber, kit.dark) { doShare(op) }.show()
            return
        }
        doShare(op)
    }

    private fun doShare(op: Operation) {
        try {
            val dir = File(a.filesDir, AdifProvider.DIR); dir.mkdirs()
            val name = Logbook.fileName(op, opTitle(op))
            File(dir, name).writeBytes(adifBytes(op))
            val uri = Uri.parse("content://${AdifProvider.AUTHORITY}/${Uri.encode(name)}")
            val send = Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, "${opTitle(op)} (ADIF)")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(name, uri)
            host.log("Logbook: condivido $name (${op.qsos.size} QSO)")
            a.startActivity(Intent.createChooser(send, s(R.string.lb_share_chooser)))
        } catch (e: Exception) {
            host.log("Logbook: condivisione non riuscita: ${e.message}")
            kit.notice(UiKit.Kind.ERROR, s(R.string.lb_share_fail), null, e.message ?: e.toString()).button(s(R.string.btn_close), kit.amber, kit.dark).show()
        }
    }

    private fun saveAdifToDevice(op: Operation) {
        if (op.qsos.isEmpty()) { host.toast(s(R.string.lb_noqso)); return }
        pendingSave = adifBytes(op)
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, Logbook.fileName(op, opTitle(op)))
        try { a.startActivityForResult(i, REQ_SAVE_ADIF) }
        catch (e: Exception) {
            pendingSave = null
            kit.notice(UiKit.Kind.ERROR, s(R.string.lb_picker_na), null, s(R.string.lb_picker_m, e.message ?: e.toString()))
                .button(s(R.string.btn_close), kit.amber, kit.dark).show()
        }
    }

    /** Risultato del selettore file: scrive il .adi dove l'utente ha scelto. Ritorna true se il codice era il nostro. */
    fun onResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_SAVE_ADIF) return false
        val bytes = pendingSave; pendingSave = null
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (bytes == null || uri == null) return true
        try {
            a.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw java.io.IOException(s(R.string.lb_save_fail))
            host.toast(s(R.string.lb_saved_adi))
            host.log("Logbook: file ADIF salvato (${bytes.size} byte)")
        } catch (e: Exception) {
            host.log("Logbook: salvataggio ADIF non riuscito: ${e.message}")
            kit.notice(UiKit.Kind.ERROR, s(R.string.lb_save_fail), null, e.message ?: e.toString()).button(s(R.string.btn_close), kit.amber, kit.dark).show()
        }
        return true
    }

    private companion object {
        const val REQ_SAVE_ADIF = 3
    }
}
