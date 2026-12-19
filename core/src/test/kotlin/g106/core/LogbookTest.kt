package g106.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logbook: regole delle operazioni, ruolo non retroattivo, salvataggio JSON, bande, modi, RST ed esportazione ADIF. */
class LogbookTest {
    // 2026-12-17 10:00:00 UTC
    private val d1 = 1_797_501_600L
    private val h = 3600L

    private fun draft(call: String = "IK1ABC", hz: Int = 7_074_000, mode: ModeSel = LogModes.of("USB"), ref: String = "", prog: String = "") =
        QsoDraft(call, hz, mode, "59", "59", prog, ref)

    @Test fun oneOperationPerDayCreatedAtFirstQso() {
        val lb = Logbook()
        assertNull(lb.current(d1))
        assertTrue(lb.operations.isEmpty())
        val (op, _) = lb.save(d1, draft())
        assertEquals("Operazione 2026-12-17", op.name)
        lb.save(d1 + h, draft("DL1XYZ")); lb.save(d1 + 5 * h, draft("F5ABC"))
        assertEquals(1, lb.operations.size)
        assertEquals(3, lb.operations[0].qsos.size)
        // il giorno dopo (UTC) ne nasce una sola nuova
        val next = d1 + 24 * h
        lb.save(next, draft()); lb.save(next + 60, draft())
        assertEquals(2, lb.operations.size)
        assertEquals("Operazione 2026-12-18", lb.operations[1].name)
        assertEquals(2, lb.operations[1].qsos.size)
    }

    @Test fun dayChangesAtUtcMidnight() {
        val lb = Logbook()
        val before = 1_797_551_999L      // 2026-12-17 23:59:59 UTC
        lb.save(before, draft()); lb.save(before + 1, draft())
        assertEquals(listOf("2026-12-17", "2026-12-18"), lb.operations.map { it.day })
    }

    @Test fun manualOperationIsExplicitAndOnlyForThatDay() {
        val lb = Logbook()
        lb.save(d1, draft())
        val extra = lb.newOperation(d1 + h)
        assertEquals("Operazione 2026-12-17 (2)", extra.name)
        lb.save(d1 + 2 * h, draft("DL1XYZ"))
        assertEquals(1, extra.qsos.size)
        assertEquals(1, lb.operations[0].qsos.size)
        assertEquals(extra.id, lb.current(d1 + 3 * h)!!.id)
        // la terza operazione dello stesso giorno è numerata (3)
        assertEquals("Operazione 2026-12-17 (3)", lb.newOperation(d1 + 4 * h).name)
        // si torna a quella automatica scegliendola a mano
        assertTrue(lb.select(lb.operations[0].id, d1 + 5 * h))
        lb.save(d1 + 6 * h, draft("F5ABC"))
        assertEquals(2, lb.operations[0].qsos.size)
        // il giorno dopo la scelta manuale non vale più: si usa l'operazione del nuovo giorno, senza crearne altre
        lb.select(extra.id, d1 + 6 * h)
        lb.save(d1 + 24 * h, draft()); lb.save(d1 + 25 * h, draft())
        assertEquals(4, lb.operations.size)
        assertEquals("2026-12-18", lb.operations[3].day)
        assertEquals(2, lb.operations[3].qsos.size)
        assertEquals(1, extra.qsos.size)
    }

    @Test fun deletingCurrentOperationFallsBackToDailyOne() {
        val lb = Logbook()
        lb.save(d1, draft())
        val extra = lb.newOperation(d1 + h)
        lb.save(d1 + h, draft("DL1XYZ"))
        lb.deleteOperation(extra.id)
        lb.save(d1 + 2 * h, draft("F5ABC"))
        assertEquals(1, lb.operations.size)
        assertEquals(2, lb.operations[0].qsos.size)
        lb.deleteOperation(lb.operations[0].id)
        assertTrue(lb.operations.isEmpty())
        assertNull(lb.current(d1 + 3 * h))
    }

    @Test fun roleChangeIsNotRetroactive() {
        val lb = Logbook()
        lb.save(d1, draft("A1AAA"))                                     // Hunter (predefinito)
        lb.activation = true; lb.myPota = "I-0123"; lb.mySota = "I/LO-123"
        lb.save(d1 + 60, draft("B2BBB"))
        lb.myPota = "I-0999"                                            // cambiare referenza dopo non tocca i QSO salvati
        lb.save(d1 + 120, draft("C3CCC"))
        lb.activation = false
        lb.save(d1 + 180, draft("D4DDD", ref = "K-1234", prog = "POTA"))
        val q = lb.operations[0].qsos
        assertEquals(listOf(QsoRole.HUNTER, QsoRole.ACTIVATION, QsoRole.ACTIVATION, QsoRole.HUNTER), q.map { it.role })
        assertEquals("", q[0].myPota)
        assertEquals("I-0123", q[1].myPota); assertEquals("I/LO-123", q[1].mySota)
        assertEquals("I-0999", q[2].myPota)
        assertEquals("", q[3].myPota); assertEquals("", q[3].mySota)
        assertEquals("K-1234", q[3].theirRef)
        assertEquals(1, lb.operations.size)                              // nessuna nuova operazione
    }

    @Test fun editAndDeleteQso() {
        val lb = Logbook()
        val (op, q1) = lb.save(d1, draft("A1AAA"))
        val (_, q2) = lb.save(d1 + 60, draft("B2BBB"))
        assertTrue(lb.update(op.id, q2.copy(call = "B2BBC", epochSec = d1 - 60)))
        assertEquals(listOf("B2BBC", "A1AAA"), op.qsos.map { it.call })          // riordinati per ora
        assertTrue(lb.deleteQso(op.id, q1.id))
        assertEquals(1, op.qsos.size)
        assertFalse(lb.deleteQso(op.id, 9999))
        assertFalse(lb.update(9999, q2))
    }

    @Test fun jsonRoundTrip() {
        val lb = Logbook()
        lb.txTrigger = true; lb.myCall = "IZ1TEST"; lb.activation = true; lb.myPota = "I-0123,I-0456"; lb.mySota = "I/LO-123"
        lb.save(d1, draft("IK1ABC/P", ref = "K-1234", prog = "POTA", mode = LogModes.of("FT4")))
        lb.newOperation(d1 + h)
        lb.save(d1 + 2 * h, QsoDraft("DL1XYZ", 14_074_000, LogModes.of("CW"), "599", "579", "SOTA", "DM/BM-001"))
        val back = Logbook.fromJson(lb.toJson())
        assertEquals(lb.toJson(), back.toJson())
        assertTrue(back.txTrigger); assertTrue(back.activation)
        assertEquals("IZ1TEST", back.myCall); assertEquals("I-0123,I-0456", back.myPota)
        assertEquals(2, back.operations.size)
        val q = back.operations[0].qsos[0]
        assertEquals("IK1ABC/P", q.call); assertEquals("FT4", q.mode.label); assertEquals("MFSK", q.mode.mode)
        // dopo il ricaricamento le regole continuano: il QSO successivo va nell'operazione scelta a mano
        back.save(d1 + 3 * h, draft("F5ABC"))
        assertEquals(2, back.operations[1].qsos.size)
        // gli id non si ripetono
        val ids = back.operations.flatMap { op -> op.qsos.map { it.id } } + back.operations.map { it.id }
        assertEquals(ids.size, ids.toSet().size - 0)
    }

    @Test fun jsonToleratesGarbage() {
        val lb = Logbook.fromJson("{}")
        assertTrue(lb.operations.isEmpty())
        try { Logbook.fromJson("{non json"); throw AssertionError("doveva fallire") } catch (_: IllegalArgumentException) {}
        val odd = Logbook()
        odd.save(d1, draft("A1AAA"))
        odd.operations[0].name = "Prova \"x\" \\ \n è"
        assertEquals(odd.operations[0].name, Logbook.fromJson(odd.toJson()).operations[0].name)
    }

    @Test fun bands() {
        assertEquals("40M", Bands.of(7_074_000)); assertEquals("20M", Bands.of(14_074_000))
        assertEquals("160M", Bands.of(1_840_000)); assertEquals("10M", Bands.of(28_500_000))
        assertEquals("30M", Bands.of(10_136_000)); assertEquals("6M", Bands.of(50_313_000))
        assertEquals("", Bands.of(0)); assertEquals("", Bands.of(9_000_000))
    }

    @Test fun modesAndRst() {
        assertEquals(ModeSel("SSB", "USB"), LogModes.fromRadio("USB"))
        assertEquals(ModeSel("SSB", "LSB"), LogModes.fromRadio("LSB"))
        assertEquals(ModeSel("CW"), LogModes.fromRadio("CWR"))
        assertEquals(ModeSel("FM"), LogModes.fromRadio("NFM"))
        assertEquals(ModeSel("FM"), LogModes.fromRadio("WFM (88–108)"))
        assertEquals(ModeSel("AM"), LogModes.fromRadio("AM"))
        // modi digitali della radio: vale lo spot, altrimenti FT8
        assertEquals(ModeSel("MFSK", "FT4"), LogModes.fromRadio("U-D", "FT4"))
        assertEquals(ModeSel("FT8"), LogModes.fromRadio("U-D", ""))
        assertEquals(ModeSel("RTTY"), LogModes.fromRadio("L-D", "RTTY"))
        assertEquals(ModeSel("FT8"), LogModes.fromRadio("U-D", "SSB"))
        for (l in LogModes.LABELS) assertEquals(l, LogModes.of(l).label)
        // preset RST
        assertEquals(RstKind.PHONE, LogModes.rstKind(LogModes.of("USB")))
        assertEquals(RstKind.PHONE, LogModes.rstKind(LogModes.of("FM")))
        assertEquals(RstKind.CW, LogModes.rstKind(LogModes.of("CW")))
        assertEquals(RstKind.DIGITAL, LogModes.rstKind(LogModes.of("FT8")))
        assertEquals("59", RstKind.PHONE.default); assertEquals("599", RstKind.CW.default)
        assertEquals(listOf("59", "57", "55", "53"), RstKind.PHONE.presets)
        assertEquals(listOf("599", "579", "559", "539"), RstKind.CW.presets)
    }

    @Test fun cleaningAndParsing() {
        assertEquals("IK1ABC/P", Logbook.cleanCall(" ik1abc/p "))
        assertEquals("IK1ABC", Logbook.cleanCall("ik1 abc!"))
        assertTrue(Logbook.isValidCall("IK1ABC")); assertTrue(Logbook.isValidCall("3A2X")); assertTrue(Logbook.isValidCall("F/IK1ABC"))
        assertFalse(Logbook.isValidCall("AB")); assertFalse(Logbook.isValidCall("ABCDEF")); assertFalse(Logbook.isValidCall("123456"))
        assertFalse(Logbook.isValidCall("IK1ABC/"))
        assertEquals("59", Logbook.cleanRst("", "59")); assertEquals("57", Logbook.cleanRst(" 57 ", "59")); assertEquals("-10", Logbook.cleanRst("-10", "59"))
        assertEquals("I-0123,I-0456", Logbook.cleanRefList("i-0123, i-0456"))
        assertTrue(Logbook.looksLikePota("")); assertTrue(Logbook.looksLikePota("I-0123,K-1234")); assertFalse(Logbook.looksLikePota("I-12"))
        assertTrue(Logbook.looksLikeSota("I/LO-123")); assertFalse(Logbook.looksLikeSota("I-0123"))
        assertEquals("POTA" to "I-1234", Logbook.parseRef("i-1234"))
        assertEquals("SOTA" to "I/LO-123", Logbook.parseRef("I/LO-123"))
        assertEquals("WWFF" to "IFF-0123", Logbook.parseRef("iff-0123"))
        assertEquals("IOTA" to "EU-023", Logbook.parseRef("EU-023"))
        assertEquals("" to "QUALCOSA", Logbook.parseRef("qualcosa"))
        assertEquals("" to "", Logbook.parseRef("  "))
    }

    @Test fun dateTimeParsing() {
        assertEquals(d1, Logbook.parseDateTime("2026-12-17", "10:00"))
        assertEquals(d1, Logbook.parseDateTime("20261217", "1000"))
        assertEquals(d1, Logbook.parseDateTime("17/12/2026", "10:00:00"))
        assertEquals(d1 + 30, Logbook.parseDateTime("2026-12-17", "100030"))
        assertNull(Logbook.parseDateTime("2026-13-17", "10:00"))
        assertNull(Logbook.parseDateTime("2026-12-17", "25:00"))
        assertNull(Logbook.parseDateTime("ieri", "10:00"))
        assertEquals("10:00", Logbook.timeText(d1)); assertEquals("2026-12-17", Logbook.dateText(d1))
        assertEquals("7.074", Logbook.mhzText(7_074_000)); assertEquals("—", Logbook.mhzText(0))
    }

    // ---------------------------------------------------------------- ADIF
    /** Piccolo lettore ADIF per verificare l'esportazione: (campi di ogni record, campi dell'header). */
    private fun readAdif(text: String): Pair<List<Map<String, String>>, Map<String, String>> {
        val records = ArrayList<Map<String, String>>(); var cur = LinkedHashMap<String, String>(); var header: Map<String, String> = emptyMap()
        var i = 0
        if (text[0] != '<') i = text.indexOf('<')
        while (i < text.length) {
            val lt = text.indexOf('<', i); if (lt < 0) break
            val gt = text.indexOf('>', lt)
            val parts = text.substring(lt + 1, gt).split(':')
            val name = parts[0].uppercase()
            if (name == "EOH") { header = cur; cur = LinkedHashMap(); i = gt + 1; continue }
            if (name == "EOR") { records.add(cur); cur = LinkedHashMap(); i = gt + 1; continue }
            val len = parts[1].toInt()
            val v = text.substring(gt + 1, gt + 1 + len)
            cur[name] = v
            i = gt + 1 + len
        }
        return records to header
    }

    @Test fun adifIsCleanAndLengthsAreExact() {
        val lb = Logbook(); lb.myCall = "iz1test"
        lb.save(d1, draft("IK1ABC", ref = "I-1234", prog = "POTA"))
        lb.activation = true; lb.myPota = "I-0123"; lb.mySota = "I/LO-123"
        lb.save(d1 + 90, QsoDraft("DL1XYZ/P", 14_074_500, LogModes.of("FT4"), "-12", "-08", "SOTA", "DM/BM-001"))
        lb.activation = false
        lb.save(d1 + 150, QsoDraft("F5ABC", 0, LogModes.of("CW"), "", "", "", ""))
        val text = Adif.toAdif(lb.operations[0], lb.myCall, d1 + 1000)
        assertTrue(text.all { it.code < 128 })
        assertTrue(text.startsWith("G106 Scope logbook - Operazione 2026-12-17\n"))
        val (recs, hdr) = readAdif(text)
        assertEquals("3.1.4", hdr["ADIF_VER"]); assertEquals("G106 Scope", hdr["PROGRAMID"])
        assertEquals("20261217 101640", hdr["CREATED_TIMESTAMP"])
        assertEquals(3, recs.size)
        val a = recs[0]
        assertEquals("IZ1TEST", a["STATION_CALLSIGN"]); assertEquals("IK1ABC", a["CALL"])
        assertEquals("20261217", a["QSO_DATE"]); assertEquals("100000", a["TIME_ON"])
        assertEquals("40M", a["BAND"]); assertEquals("7.074000", a["FREQ"])
        assertEquals("SSB", a["MODE"]); assertEquals("USB", a["SUBMODE"])
        assertEquals("59", a["RST_SENT"]); assertEquals("59", a["RST_RCVD"])
        assertEquals("I-1234", a["POTA_REF"])
        assertNull(a["MY_POTA_REF"]); assertNull(a["MY_SOTA_REF"])                 // Hunter: nessuna mia referenza
        val b = recs[1]
        assertEquals("DL1XYZ/P", b["CALL"]); assertEquals("100130", b["TIME_ON"]); assertEquals("20M", b["BAND"])
        assertEquals("14.074500", b["FREQ"]); assertEquals("MFSK", b["MODE"]); assertEquals("FT4", b["SUBMODE"])
        assertEquals("-12", b["RST_SENT"]); assertEquals("-08", b["RST_RCVD"])
        assertEquals("DM/BM-001", b["SOTA_REF"]); assertEquals("I-0123", b["MY_POTA_REF"]); assertEquals("I/LO-123", b["MY_SOTA_REF"])
        val c = recs[2]
        assertNull(c["FREQ"]); assertNull(c["BAND"]); assertEquals("CW", c["MODE"]); assertNull(c["SUBMODE"])
        assertEquals("599", c["RST_SENT"])
        // ogni campo dichiarato ha esattamente la lunghezza scritta (riletto sopra con il lettore): controllo anche a mano
        assertTrue(text.contains("<CALL:6>IK1ABC "))
        assertTrue(text.contains("<FREQ:8>7.074000"))
        assertTrue(text.contains("<POTA_REF:6>I-1234"))
        assertEquals(3, Regex("<EOR>").findAll(text).count())
    }

    @Test fun adifSkipsEmptyActivationRefsAndSanitizes() {
        val lb = Logbook(); lb.activation = true                                    // attivazione senza referenze: nessun campo MY_*
        lb.save(d1, draft())
        val t = Adif.toAdif(lb.operations[0], "", d1)
        assertFalse(t.contains("MY_POTA_REF")); assertFalse(t.contains("MY_SOTA_REF")); assertFalse(t.contains("STATION_CALLSIGN"))
        assertEquals("Citta e", Adif.ascii("Città è\n"))
        assertEquals("", Adif.field("X", "   "))
        assertEquals("<X:3>abc", Adif.field("X", "abc"))
        // nome operazione con caratteri speciali: l'intestazione resta ASCII
        lb.operations[0].name = "Prova città"
        assertTrue(Adif.toAdif(lb.operations[0], "", d1).startsWith("G106 Scope logbook - Prova citta\n"))
        assertEquals("G106_Operazione_2026-12-17_2.adi", Logbook.fileName(Operation(1, "Operazione 2026-12-17 (2)", "2026-12-17", false)))
    }

    @Test fun localizedTitleAndFileName() {
        val lb = Logbook(); lb.save(d1, draft())
        val op = lb.operations[0]
        val t = Adif.toAdif(op, "", d1, "Operation 2026-12-17")
        assertTrue(t.startsWith("G106 Scope logbook - Operation 2026-12-17\n"))
        assertEquals("G106_Operation_2026-12-17_2.adi", Logbook.fileName(op, "Operation 2026-12-17 (2)"))
        assertEquals("2026-12-17" to 1, Logbook.parseOpName("Operazione 2026-12-17"))
        assertEquals("2026-12-17" to 3, Logbook.parseOpName("Operazione 2026-12-17 (3)"))
        assertNull(Logbook.parseOpName("Prova"))
    }

    @Test fun nameLookupSettingPersists() {
        val lb = Logbook()
        assertTrue(lb.nameLookup)                                         // predefinito ON
        assertTrue(Logbook.fromJson("{}").nameLookup)                     // file vecchi senza il campo
        lb.nameLookup = false
        assertFalse(Logbook.fromJson(lb.toJson()).nameLookup)
    }

    @Test fun summaryText() {
        val lb = Logbook()
        assertEquals("Hunter · TX trigger OFF · 0 QSO", lb.summary(d1))
        lb.txTrigger = true; lb.activation = true; lb.save(d1, draft())
        assertEquals("Mia attivazione · TX trigger ON · 1 QSO", lb.summary(d1))
        assertNotNull(lb.current(d1))
    }

    @Test fun dupeCheckSameAndOtherBand() {
        val lb = Logbook()
        assertNull(lb.dupe(d1, "IK1ABC", "40M"))                       // nessuna operazione ancora
        lb.save(d1, draft("IK1ABC", 7_074_000))                         // 40M
        lb.save(d1 + 60, draft("DL1XYZ/P", 14_074_000))                 // 20M
        lb.save(d1 + 120, draft("IK1ABC", 14_200_000))                  // 20M
        val same = lb.dupe(d1 + 200, "ik1abc", "40M")!!
        assertTrue(same.sameBand); assertEquals(listOf("20M"), same.otherBands)
        val other = lb.dupe(d1 + 200, "IK1ABC", "15M")!!
        assertFalse(other.sameBand); assertEquals(listOf("40M", "20M"), other.otherBands)
        assertTrue(lb.dupe(d1 + 200, "DL1XYZ", "20M")!!.sameBand)       // /P e nominativo base coincidono
        assertNull(lb.dupe(d1 + 200, "F5ABC", "20M"))
        assertNull(lb.dupe(d1 + 200, "AB", "20M"))
        assertFalse(lb.dupe(d1 + 200, "IK1ABC", "")!!.sameBand)         // banda ignota: solo elenco delle altre
        // in modifica il QSO stesso non conta
        val q = lb.operations[0].qsos.first { it.call == "DL1XYZ/P" }
        assertNull(lb.dupe(d1 + 200, "DL1XYZ", "20M", lb.operations[0].id, q.id))
        // il giorno dopo l'operazione corrente è un'altra: nessun avviso
        assertNull(lb.dupe(d1 + 24 * h, "IK1ABC", "40M"))
    }
}
