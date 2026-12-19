package g106.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rubrica dei nomi: solo visualizzazione in app, mai nell'ADIF né nel file del Logbook. */
class NameBookTest {
    private val t0 = 1_797_501_600L

    @Test fun putGetAndBaseCallKey() {
        val b = NameBook()
        assertTrue(b.put("IK1ABC", "Mario", t0))
        assertEquals("Mario", b.get("IK1ABC"))
        assertEquals("Mario", b.get("ik1abc/p"))          // /P, /M… è la stessa persona
        assertEquals("Mario", b.get("F/IK1ABC"))
        assertNull(b.get("DL1XYZ"))
        assertNull(b.get("AB"))
        assertFalse(b.put("IK1ABC", "Mario", t0 + 1))     // identico: nessun cambiamento
        assertTrue(b.put("IK1ABC/P", "Marione", t0 + 2))
        assertEquals("Marione", b.get("IK1ABC"))
        assertEquals(1, b.size)
        assertTrue(b.put("IK1ABC", "", t0 + 3))           // nome vuoto = dimentica
        assertNull(b.get("IK1ABC")); assertEquals(0, b.size)
    }

    @Test fun cleaning() {
        assertEquals("Mario", NameBook.clean("  MARIO "))
        assertEquals("Jean-Pierre", NameBook.clean("jean-pierre"))
        assertEquals("McDonald", NameBook.clean("McDonald"))           // misto: resta com'è
        assertEquals("Anna Maria", NameBook.clean("Anna   Maria"))
        assertEquals("Ab", NameBook.clean("<A>b\u0007"))
        assertEquals("", NameBook.clean("  \t "))
        assertEquals(24, NameBook.clean("A".repeat(10) + "b".repeat(40)).length)
        assertEquals("Thomas", NameBook.firstName("THOMAS WITHERSPOON"))
        assertEquals("Mario", NameBook.firstName("Mario"))
    }

    @Test fun lookupParsing() {
        assertEquals("Thomas", NameBook.parseLookup("""{"callsign":"K4SWL","name":"Thomas Witherspoon","qth":"NC","activator":{"parks":3}}"""))
        assertNull(NameBook.parseLookup("""{"callsign":"K4SWL","name":null}"""))
        assertNull(NameBook.parseLookup("""{"callsign":"K4SWL"}"""))
        assertNull(NameBook.parseLookup("""{"name":"  "}"""))
        assertNull(NameBook.parseLookup("<html>404</html>"))
        assertNull(NameBook.parseLookup("[1,2]"))
    }

    @Test fun limitDropsLeastRecentlyUsed() {
        val b = NameBook(max = 3)
        b.put("A1AAA", "Anna", 1); b.put("B2BBB", "Bruno", 2); b.put("C3CCC", "Carlo", 3)
        b.put("A1AAA", "Anna", 10)                        // riusata di recente
        b.put("D4DDD", "Dario", 11)
        assertEquals(3, b.size)
        assertNull(b.get("B2BBB"))                        // la meno recente esce
        assertEquals("Anna", b.get("A1AAA")); assertEquals("Dario", b.get("D4DDD"))
    }

    @Test fun jsonRoundTripAndGarbage() {
        val b = NameBook()
        b.put("IK1ABC", "Mario", 5); b.put("DL1XYZ", "Jürgen", 6)
        val back = NameBook.fromJson(b.toJson())
        assertEquals("Mario", back.get("IK1ABC")); assertEquals("Jürgen", back.get("DL1XYZ"))
        assertEquals(0, NameBook.fromJson("{}").size)
        assertEquals(0, NameBook.fromJson("[]").size)
        try { NameBook.fromJson("{rotto"); throw AssertionError("doveva fallire") } catch (_: IllegalArgumentException) {}
    }

    @Test fun namesNeverReachAdifOrLogbookFile() {
        val names = NameBook(); names.put("IK1ABC", "Mario", t0)
        val lb = Logbook()
        lb.save(t0, QsoDraft("IK1ABC", 7_074_000, LogModes.of("USB"), "59", "59"))
        val adif = Adif.toAdif(lb.operations[0], "IZ1TEST", t0)
        assertFalse(adif.contains("Mario"))
        assertFalse(adif.uppercase().contains("<NAME"))
        assertFalse(lb.toJson().contains("Mario"))
        assertFalse(lb.toJson().contains("\"name\":\"Mario\""))
    }

    @Test fun otherSourcesParsing() {
        // HamDB: JSON annidato, nome in maiuscolo; non trovato = segnaposto
        assertEquals("Hiram", NameBook.parseHamDb("""{"hamdb":{"version":"1","callsign":{"call":"W1AW","fname":"HIRAM","mi":"P","name":"MAXIM"},"messages":{"status":"OK"}}}"""))
        assertNull(NameBook.parseHamDb("""{"hamdb":{"callsign":{"call":"NOT_FOUND","fname":"NOT_FOUND"},"messages":{"status":"NOT_FOUND"}}}"""))
        assertNull(NameBook.parseHamDb("non json"))
        // QRZ XML
        val qrzLogin = "<QRZDatabase><Session><Key>abc123</Key><Count>5</Count></Session></QRZDatabase>"
        assertEquals("abc123", NameBook.parseQrzKey(qrzLogin))
        assertNull(NameBook.parseQrzKey("<QRZDatabase><Session><Error>Session Timeout</Error></Session></QRZDatabase>"))
        assertEquals("John", NameBook.parseQrzName("<QRZDatabase><Callsign><call>W1AW</call><fname>JOHN A</fname><name>SMITH</name></Callsign></QRZDatabase>"))
        assertNull(NameBook.parseQrzName("<QRZDatabase><Session><Error>Not found: XX1XX</Error></Session></QRZDatabase>"))
        // HamQTH: preferisce il nome d'antenna (nick), poi il nome dell'indirizzo
        assertEquals("s1", NameBook.parseHamQthSession("<HamQTH><session><session_id>s1</session_id></session></HamQTH>"))
        assertEquals("Gigi", NameBook.parseHamQthName("<HamQTH><search><nick>Gigi</nick><adr_name>Luigi Rossi</adr_name></search></HamQTH>"))
        assertEquals("Luigi", NameBook.parseHamQthName("<HamQTH><search><adr_name>Luigi Rossi</adr_name></search></HamQTH>"))
        assertNull(NameBook.parseHamQthName("<HamQTH><session><error>Callsign not found</error></session></HamQTH>"))
        // nomi con cifre o segnaposto non passano
        assertNull(NameBook.parseQrzName("<x><fname>N0NAME1</fname></x>"))
    }

    @Test fun usCallsAndSpotComments() {
        assertTrue(NameBook.isUsCall("W1AW")); assertTrue(NameBook.isUsCall("K4ABC/P")); assertTrue(NameBook.isUsCall("AA1AA")); assertTrue(NameBook.isUsCall("N1AB"))
        assertFalse(NameBook.isUsCall("IK1ABC")); assertFalse(NameBook.isUsCall("DL1XYZ")); assertFalse(NameBook.isUsCall("AM3ABC"))
        assertEquals("Mario", NameBook.fromComment("POTA I-0123 op Mario tnx"))
        assertEquals("Jim", NameBook.fromComment("CQ name: JIM 5/9"))
        assertNull(NameBook.fromComment("CQ POTA tnx for the park, open 20m"))
        assertNull(NameBook.fromComment("operating from the hill"))
    }
}
