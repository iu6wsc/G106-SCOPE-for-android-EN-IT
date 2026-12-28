package it.g106.scope

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

/**
 * Lingua dell'app (Italiano / English / Русский), indipendente da quella del telefono e cambiabile al volo dal menu.
 * Le stringhe stanno in res/values (italiano), res/values-en (inglese) e res/values-ru (russo); qui si legge sempre dalla lingua scelta.
 * La scelta è salvata nelle preferenze («lang»); la prima volta si segue la lingua del telefono (inglese → English, russo → Русский, altrimenti Italiano).
 */
class Lang(private val a: Activity, private val prefs: SharedPreferences) {
    var code: String = prefs.getString(KEY, null)?.takeIf { it == IT || it == EN || it == RU } ?: default()
        private set
    private var res: Resources = build(code)

    private fun default() = when (Locale.getDefault().language) { EN -> EN; RU -> RU; else -> IT }

    private fun build(c: String): Resources {
        val cfg = Configuration(a.resources.configuration)
        cfg.setLocale(Locale(c))
        return a.createConfigurationContext(cfg).resources
    }

    /** Imposta la lingua («it», «en» o «ru») e la ricorda. */
    fun set(c: String) {
        code = when (c) { EN -> EN; RU -> RU; else -> IT }
        prefs.edit().putString(KEY, code).apply()
        res = build(code)
    }

    val isItalian get() = code == IT

    fun s(id: Int): String = res.getString(id)
    fun s(id: Int, vararg args: Any): String = res.getString(id, *args)

    companion object {
        const val KEY = "lang"
        const val IT = "it"
        const val EN = "en"
        const val RU = "ru"
    }
}
