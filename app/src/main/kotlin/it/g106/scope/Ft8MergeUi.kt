package it.g106.scope

import android.app.Activity
import g106.core.Ft8Journal
import g106.core.Ft8Merge
import g106.core.Qso
import g106.core.QsoDraft
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Dopo un Download FT8 riuscito propone di accodare i QSO scaricati al Logbook dell'operazione odierna.
 * Il file .adi (e il JSON) scaricati sono già salvati dal Download esistente e qui non si toccano: se l'utente
 * risponde «Non ora» non cambia nulla. I conti (ora UTC, doppioni) sono in [Ft8Merge]; qui solo il dialogo.
 */
class Ft8MergeUi(private val a: Activity, private val kit: UiKit, private val lang: Lang, private val host: Host) {
    interface Host {
        /** Tutti i QSO già nel Logbook (per riconoscere i doppioni). */
        fun existing(): List<Qso>
        /** Nome dell'operazione odierna nella lingua scelta. */
        fun targetTitle(): String
        /** Ruolo con cui verranno salvati i QSO (quello attivo nel Logbook). */
        fun roleLabel(): String
        /** Aggiunge i QSO al Logbook odierno; ritorna quanti. */
        fun add(drafts: List<QsoDraft>): Int
        fun log(text: String)
        fun toast(text: String)
    }

    private fun s(id: Int, vararg args: Any): String = lang.s(id, *args)

    @Volatile private var journal: Ft8Journal? = null

    /** Chiamato dal thread del Download subito dopo il salvataggio dei file: ricorda solo il giornale scaricato. */
    fun capture(j: Ft8Journal) { journal = j }

    private val hm = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private val hms = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    /** Mostra la proposta (thread UI). Una proposta per download. */
    fun offer() {
        try { offerInner() } catch (e: Exception) { host.log("FT8: proposta di unione non mostrata: ${e.message}") }   // il Download resta comunque completo
    }

    private fun offerInner() {
        val j = journal ?: return
        journal = null
        if (j.records.isEmpty()) return
        val plan = Ft8Merge.plan(j, Ft8SessionHolder.tracker.windows(), host.existing())
        val add = plan.toAdd
        val bySession = add.count { it.source == Ft8Merge.TimeSource.SESSION }
        val byAcq = add.count { it.source == Ft8Merge.TimeSource.ACQUISITION }
        val fromUptime = add.count { it.source == Ft8Merge.TimeSource.UPTIME }

        val card = kit.Card(s(R.string.ftm_title), s(R.string.ftm_sub))
        fun line(text: String, color: Int = kit.text, size: Float = 14f) =
            card.add(kit.label(text, size, color), kit.lp(kit.MATCH, kit.WRAP, t = kit.px(6)))
        line(s(R.string.ftm_intro, j.records.size))
        line(s(R.string.ftm_target, host.targetTitle()), kit.cyan)
        if (add.isEmpty()) {
            if (plan.duplicates > 0) line(s(R.string.ftm_all_dup), kit.amber)
        } else {
            line(s(R.string.ftm_counts, add.size, plan.duplicates))
            line(s(R.string.ftm_role, host.roleLabel()), kit.dim, 12f)
        }
        if (plan.invalid > 0) line(s(R.string.ftm_invalid, plan.invalid), kit.dim, 12f)
        if (fromUptime > 0) line(s(R.string.ftm_uptime, fromUptime), kit.dim, 12f)
        if (bySession > 0) {
            val st = plan.windowStartS; val en = plan.windowEndS
            if (st != null && en != null) line(s(R.string.ftm_est_session, bySession, hm.format(Date(st * 1000)), hm.format(Date(en * 1000))), kit.amber, 13f)
        }
        if (byAcq > 0) line(s(R.string.ftm_est_acq, byAcq, hms.format(Date((j.snapshot.hostEpoch * 1000).toLong()))), kit.amber, 13f)
        line(s(R.string.ftm_grid_note), kit.dim, 11f)

        if (add.isEmpty()) {
            card.button(s(R.string.btn_ok), kit.amber, kit.dark).show()
            return
        }
        card.button(s(R.string.ftm_later))
            .button(s(R.string.ftm_add, add.size), kit.amber, kit.dark) {
                val n = host.add(add.map { Ft8Merge.draft(it) })
                val est = bySession + byAcq
                host.toast(if (est > 0) s(R.string.ftm_done_est, n, est) else s(R.string.ftm_done, n))
                host.log("FT8: $n QSO aggiunti al Logbook (ora stimata: $est, doppioni saltati: ${plan.duplicates})")
            }.show()
    }
}
