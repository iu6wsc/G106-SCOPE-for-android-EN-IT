package g106.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Esclusione del proprio nominativo dagli spot mostrati (mai dal self-spot). */
class OwnCallTest {
    private fun sp(call: String, f: Int = 14_074_000) =
        Spot(call, f, SpotTag.POTA, "I-0001", "", "FT8", "", 1_797_426_000L, SpotSource.POTA)

    @Test fun normalization() {
        assertEquals("IU6WSC", Spots.ownKey("  iu6wsc "))
        assertEquals("IU6WSC", Spots.ownKey("IU6WSC/P"))
        assertEquals("IU6WSC", Spots.ownKey("iu6wsc/qrp"))
        assertEquals("IU6WSC", Spots.ownKey("EA8/IU6WSC"))
        assertEquals("IU6WSC", Spots.ownKey("IU6WSC/7"))
        assertEquals("", Spots.ownKey(""))            // campo non compilato
        assertEquals("", Spots.ownKey("   "))
        assertEquals("", Spots.ownKey("ABC"))         // senza cifre: non è un nominativo
        assertEquals("", Spots.ownKey("12"))
    }

    @Test fun ownMatches() {
        assertTrue(Spots.isOwn("IU6WSC", "IU6WSC"))
        assertTrue(Spots.isOwn("iu6wsc", " IU6WSC "))
        assertTrue(Spots.isOwn("IU6WSC/P", "IU6WSC"))
        assertTrue(Spots.isOwn("IU6WSC", "IU6WSC/P"))        // anche con il suffisso scritto nel menu
        assertTrue(Spots.isOwn("EA/IU6WSC", "IU6WSC"))
    }

    @Test fun othersAreKept() {
        assertFalse(Spots.isOwn("IU6WSB", "IU6WSC"))
        assertFalse(Spots.isOwn("IK6WSC", "IU6WSC"))
        assertFalse(Spots.isOwn("IU6WS", "IU6WSC"))
        assertFalse(Spots.isOwn("IU6WSCX", "IU6WSC"))        // nessun confronto "a prefisso"
        assertFalse(Spots.isOwn("K1ABC", ""))                // senza nominativo valido non si esclude nulla
        assertFalse(Spots.isOwn("K1ABC", "  "))
    }

    @Test fun listFilter() {
        val all = listOf(sp("K1ABC"), sp("IU6WSC", 14_074_500), sp("IU6WSC/P", 7_074_000), sp("DL1XX"))
        val r = Spots.withoutOwn(all, "iu6wsc")
        assertEquals(listOf("K1ABC", "DL1XX"), r.map { it.call })
        assertSame(all, Spots.withoutOwn(all, ""))            // niente nominativo: stessa lista, nessuna copia
        assertSame(all, Spots.withoutOwn(all, "??"))
        assertEquals(emptyList<Spot>(), Spots.withoutOwn(emptyList(), "IU6WSC"))
    }

    @Test fun ownSpotCannotBeSnappedOrSuggested() {
        // dopo il filtro lo spot proprio non è più agganciabile né proposto come «spot sotto la sintonia»
        val all = listOf(sp("IU6WSC", 14_074_000), sp("K1ABC", 14_074_300))
        val shown = Spots.withoutOwn(all, "IU6WSC")
        assertEquals("K1ABC", Spots.nearest(shown, 14_074_000, 500)!!.call)
        assertEquals(null, Spots.nearest(shown, 14_074_000, 200))
    }
}

/** Sostituzione pulita del valore suggerito alla prima digitazione (campi precompilati del log rapido). */
class SuggestedTextTest {
    @Test fun appendedCharReplacesEverything() {
        // tastiera che inserisce solo il carattere digitato, cursore in fondo: «IU6WSC» + «X» → «X»
        assertEquals("X", Spots.replaceSuggested("IU6WSC", "IU6WSCX", "X"))
    }
    @Test fun keyboardRewritesWholeWord() {
        assertEquals("X", Spots.replaceSuggested("IU6WSC", "IU6WSCX", "IU6WSCX"))   // parola riscritta con il carattere in coda
        assertEquals("X", Spots.replaceSuggested("IU6WSC", "XIU6WSC", "XIU6WSC"))   // carattere in testa
    }
    @Test fun selectionReplaced() {
        assertEquals("K", Spots.replaceSuggested("IU6WSC", "K", "K"))              // tutto selezionato e sostituito
        assertEquals("K1ABC", Spots.replaceSuggested("IU6WSC", "K1ABC", "K1ABC"))  // incolla su tutto selezionato
    }
    @Test fun insertInTheMiddle() {
        assertEquals("X", Spots.replaceSuggested("IU6WSC", "IU6XWSC", "X"))
    }
    @Test fun backspaceClearsTheSuggestion() {
        assertEquals("", Spots.replaceSuggested("IU6WSC", "IU6WS", ""))
        assertEquals("", Spots.replaceSuggested("IU6WSC", "", ""))
    }
    @Test fun emptyProposalIsPlainTyping() {
        assertEquals("K", Spots.replaceSuggested("", "K", "K"))
    }
}
