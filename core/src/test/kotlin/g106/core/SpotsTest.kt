package g106.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spot DX-Cluster: JSON, classificazione dai commenti, tempi, unione, filtri, aggancio. */
class SpotsTest {
    // 2026-12-16 13:10:00 UTC
    private val now = 1_797_426_600L

    @Test fun jsonBasics() {
        val v = JsonLite.parse("""{"a":[1,2.5,"x\u00e8\n",true,null],"b":{"c":"d"}}""") as Map<*, *>
        assertEquals(listOf(1.0, 2.5, "xè\n", true, null), v["a"])
        assertEquals("d", (v["b"] as Map<*, *>)["c"])
        assertEquals(emptyList<Any?>(), JsonLite.parse("  [ ] "))
        try { JsonLite.parse("{\"a\":"); throw AssertionError("doveva fallire") } catch (_: IllegalArgumentException) {}
        try { JsonLite.parse("[1,2"); throw AssertionError("doveva fallire") } catch (_: IllegalArgumentException) {}
    }

    @Test fun classifyKeywordsAndReferences() {
        assertEquals(SpotTag.POTA, Spots.classify("POTA I-1234 FT8").tags)
        assertEquals("I-1234", Spots.classify("pota i-1234").ref)
        assertEquals(SpotTag.POTA, Spots.classify("K-0001 qrp").tags)
        assertEquals(SpotTag.SOTA, Spots.classify("SOTA I/LO-123 cw").tags)
        assertEquals("I/LO-123", Spots.classify("I/LO-123").ref)
        assertEquals(SpotTag.WWFF, Spots.classify("WWFF IFF-0123").tags)       // non deve diventare anche POTA
        assertEquals("IFF-0123", Spots.classify("IFF-0123").ref)
        assertEquals(SpotTag.IOTA, Spots.classify("IOTA EU-023").tags)
        assertEquals(SpotTag.IOTA, Spots.classify("EU-023").tags)
        assertEquals(SpotTag.POTA or SpotTag.WWFF, Spots.classify("POTA I-0999 WWFF IFF-0123").tags)
        assertEquals(0, Spots.classify("CQ DX up 2 TNX").tags)
        assertEquals(0, Spots.classify("FT8 -12 dB").tags)
        assertEquals(0, Spots.classify("QSL via LOTW").tags)
        assertEquals("FT8", Spots.guessMode("cq ft8 loud"))
        assertEquals("", Spots.guessMode("tnx"))
    }

    @Test fun timeParsing() {
        assertEquals(now - 10 * 60, Spots.parseTime("2026-12-16T13:00:00", now))
        assertEquals(now - 10 * 60, Spots.parseTime("2026-12-16 13:00:00.123Z", now))
        assertEquals(now - 10 * 60, Spots.parseTime("2026-12-16T13:00", now))
        assertEquals(now - 10 * 60, Spots.parseTime("1300", now))
        assertEquals(now - 10 * 60, Spots.parseTime("13:00", now))
        assertEquals(now - 10 * 60, Spots.parseTime("1300 2026-12-16", now))
        assertEquals(1_797_426_000L, Spots.parseTime("1797426000", now))
        assertEquals(1_797_426_000L, Spots.parseTime("1797426000000", now))
        assertEquals(now + 900 - 86400, Spots.parseTime("1325", now))           // ora nel futuro (oltre 10 min) = ieri
        assertEquals(now + 300, Spots.parseTime("1315", now))                   // pochi minuti avanti = oggi (orologi sfasati)
        assertNull(Spots.parseTime("boh", now))
        assertNull(Spots.parseTime("", now))
        assertNull(Spots.parseTime("2026-13-45 99:99", now))
    }

    @Test fun hamqthJson() {
        val j = """[
          {"spotter":"IK1XYZ","dxcall":"JA1ABC","freq":"14074.0","band":"20m","mode":"FT8","comment":"CQ POTA JA-0123","time":"2026-12-16 13:05:30","country":"Japan"},
          {"spotter":"IZ0AAA","dxcall":"W1AW","freq":7032.5,"comment":"QRT","time":"1301"},
          {"spotter":"IZ0AAA","dxcall":"???","freq":7032.5,"comment":"x"},
          {"spotter":"IZ0AAA","dxcall":"DL1XX","freq":"abc","comment":"x"}
        ]"""
        val s = Spots.parseHamQth(j, now)
        assertEquals(1, s.size)                                      // QRT, nominativo e frequenza non validi scartati
        assertEquals("JA1ABC", s[0].call); assertEquals(14_074_000, s[0].freqHz)
        assertEquals("FT8", s[0].mode); assertEquals(SpotTag.POTA, s[0].tags); assertEquals("JA-0123", s[0].ref)
        assertEquals(now - 270, s[0].timeSec)
        // racchiuso in un oggetto
        assertEquals(1, Spots.parseHamQth("""{"spots":[{"dxcall":"EA8XX","freq":"21295.5","comment":"tnx","time":"1305"}]}""", now).size)
        assertEquals(21_295_500, Spots.parseHamQth("""{"spots":[{"dxcall":"EA8XX","freq":"21295.5","comment":"tnx","time":"1305"}]}""", now)[0].freqHz)
        assertTrue(Spots.parseHamQth("[]", now).isEmpty())
    }

    @Test fun hamqthCsv() {
        val c = "DL1ABC^14074.0^1305 2026-12-16^IK1XYZ^POTA DL-0001 cw^0^0^EU^20M^Germany^230\n" +
            "\n" +
            "bad line\n" +
            "OH2XX^7032.0^1300 2026-12-16^IK1XYZ^SOTA OH/UL-001^1^0^EU^40M^Finland^224"
        val s = Spots.parseHamQthCsv(c, now)
        assertEquals(2, s.size)
        assertEquals(SpotTag.POTA, s[0].tags); assertEquals("DL-0001", s[0].ref); assertEquals("CW", s[0].mode)
        assertEquals(now - 300, s[0].timeSec)
        assertEquals(SpotTag.SOTA, s[1].tags); assertEquals(7_032_000, s[1].freqHz)
    }

    @Test fun potaJson() {
        val j = """[{"spotId":1,"activator":"K1ABC","frequency":"14285","mode":"SSB","reference":"US-1234","parkName":"Bosco",
            "name":"Parco Uno","spotTime":"2026-12-16T13:08:10","spotter":"W1XX","comments":"loud QRP","invalid":null},
            {"activator":"K2QQ","frequency":"7200","mode":"SSB","reference":"US-0002","spotTime":"2026-12-16T13:00:00","comments":"QRT"}]"""
        val s = Spots.parsePota(j, now)
        assertEquals(1, s.size)
        assertEquals("K1ABC", s[0].call); assertEquals(14_285_000, s[0].freqHz); assertEquals("US-1234", s[0].ref)
        assertEquals(SpotTag.POTA, s[0].tags); assertEquals("SSB", s[0].mode); assertEquals("Parco Uno", s[0].place)
        assertEquals(now - 110, s[0].timeSec)
        assertEquals(SpotSource.POTA, s[0].source)
    }

    @Test fun sotaJson() {
        val j = """[{"id":1,"timeStamp":"2026-12-16T13:07:00.123","comments":"CQ SOTA","callsign":"IZ0SPOT","associationCode":"I",
            "summitCode":"LO-123","activatorCallsign":"IK2ABC/P","frequency":"14.062","mode":"cw","summitDetails":"Monte X, 2000m"},
            {"timeStamp":"2026-12-16T13:07:00","comments":"x","activatorCallsign":"IK2DEF","associationCode":"I","summitCode":"PI-001","frequency":"7.032","mode":"SSB","type":"QRT"}]"""
        val s = Spots.parseSota(j, now)
        assertEquals(1, s.size)
        assertEquals("IK2ABC/P", s[0].call); assertEquals(14_062_000, s[0].freqHz)
        assertEquals("I/LO-123", s[0].ref); assertEquals(SpotTag.SOTA, s[0].tags); assertEquals("CW", s[0].mode)
        assertEquals(now - 180, s[0].timeSec)
        assertEquals("IK2ABC", Spots.baseCall("IK2ABC/P"))
        assertEquals("DL1ABC", Spots.baseCall("HB9/DL1ABC"))
    }

    private fun sp(call: String, hz: Int, tags: Int = 0, t: Long = now, ref: String = "", src: SpotSource = SpotSource.HAMQTH) =
        Spot(call, hz, tags, ref, "", "", "", t, src)

    @Test fun mergeDuplicates() {
        val cluster = listOf(sp("K1ABC", 14_285_100, 0, now - 60), sp("K1ABC", 14_285_000, 0, now - 400), sp("DL1XX", 14_074_000, 0, now - 30))
        val pota = listOf(sp("K1ABC/P", 14_285_000, SpotTag.POTA, now - 200, "US-1234", SpotSource.POTA))
        val m = Spots.merge(listOf(cluster, pota))
        assertEquals(2, m.size)                                       // K1ABC/P e K1ABC sono la stessa stazione
        val k = m.first { Spots.baseCall(it.call) == "K1ABC" }
        assertEquals(14_285_100, k.freqHz)                            // vince lo spot più recente
        assertEquals(SpotTag.POTA, k.tags); assertEquals("US-1234", k.ref)   // ma eredita attività e riferimento
        // stessa stazione, frequenza molto diversa = spot distinti
        assertEquals(2, Spots.merge(listOf(listOf(sp("K1ABC", 7_100_000), sp("K1ABC", 14_100_000)))).size)
    }

    @Test fun filtersAndAge() {
        val all = listOf(
            sp("A1AAA", 7_000_000, SpotTag.POTA, now - 60), sp("B2BBB", 7_010_000, SpotTag.SOTA, now - 60),
            sp("C3CCC", 7_020_000, SpotTag.POTA or SpotTag.WWFF, now - 60), sp("D4DDD", 7_030_000, 0, now - 60),
            sp("E5EEE", 7_040_000, SpotTag.IOTA, now - 5000))
        assertEquals(4, Spots.visible(all, SpotFilter.ALL, 1800, now).size)       // E è troppo vecchio
        assertEquals(listOf("A1AAA", "C3CCC"), Spots.visible(all, SpotFilter.POTA, 1800, now).map { it.call })
        assertEquals(listOf("B2BBB"), Spots.visible(all, SpotFilter.SOTA, 1800, now).map { it.call })
        assertEquals(listOf("C3CCC"), Spots.visible(all, SpotFilter.WWFF, 1800, now).map { it.call })
        assertEquals(listOf("E5EEE"), Spots.visible(all, SpotFilter.IOTA, 9000, now).map { it.call })
        assertEquals(SpotFilter.SOTA, SpotFilter.fromKey("sota")); assertEquals(SpotFilter.ALL, SpotFilter.fromKey("???"))
        assertFalse(SpotSource.POTA in SpotFilter.SOTA.sources); assertEquals(1, SpotFilter.WWFF.sources.size)
    }

    @Test fun nearestSpot() {
        val s = listOf(sp("A1AAA", 14_074_000, t = now - 100), sp("B2BBB", 14_074_100, t = now - 50), sp("C3CCC", 14_080_000))
        assertEquals("A1AAA", Spots.nearest(s, 14_074_020, 150)!!.call)
        assertEquals("B2BBB", Spots.nearest(s, 14_074_080, 150)!!.call)
        assertEquals("B2BBB", Spots.nearest(s, 14_074_050, 150)!!.call)   // a pari distanza il più recente
        assertNull(Spots.nearest(s, 14_076_000, 150))
        assertNotNull(Spots.nearest(s, 14_076_000, 2500))
        assertNull(Spots.nearest(emptyList(), 14_074_000, 150))
        assertTrue(Spots.same(s[0], s[0].copy(timeSec = 1))); assertFalse(Spots.same(s[0], s[1]))
    }

    /** Simula un dito che scorre: conta quante volte "scatta" un nuovo aggancio (= quante vibrazioni). */
    private fun drag(spots: List<Spot>, path: List<Int>, tol: Int, loose: Int = tol): Pair<Int, List<String?>> {
        var cur: Spot? = null; var locks = 0; val seen = ArrayList<String?>()
        for (f in path) {
            val p = Spots.pick(spots, f, tol, cur, loose)
            if (p != null && !Spots.same(p, cur)) locks++
            cur = p; seen.add(p?.call)
        }
        return locks to seen
    }

    @Test fun lockHysteresisNoRepeatedBuzz() {
        val s = listOf(sp("A1AAA", 14_074_000), sp("B2BBB", 14_075_000))
        // dito fermo (con tremolio) sullo stesso spot: una sola vibrazione
        assertEquals(1, drag(s, listOf(14_074_050, 14_073_950, 14_074_100, 14_073_900, 14_074_000), 300).first)
        // il dito esce un poco dalla zona (entro 1,4 x raggio) e rientra: nessuna nuova vibrazione
        assertEquals(1, drag(s, listOf(14_074_000, 14_074_380, 14_074_000), 300).first)
        // esce del tutto e rientra: nuova vibrazione
        assertEquals(2, drag(s, listOf(14_074_000, 14_073_000, 14_074_000), 300).first)
        // passaggio da uno spot all'altro: una vibrazione per ciascuno, nell'ordine
        val (n, seen) = drag(s, listOf(14_073_900, 14_074_100, 14_074_500, 14_074_900, 14_075_100), 600)
        assertEquals(2, n); assertEquals("A1AAA", seen.first()); assertEquals("B2BBB", seen.last())
        // a metà strada tra due spot non rimbalza avanti e indietro
        val mid = drag(s, listOf(14_074_000, 14_074_480, 14_074_520, 14_074_480, 14_074_520, 14_074_500), 600)
        assertEquals(1, mid.first)
        // nessuno spot nei dintorni: nessun aggancio
        assertEquals(0, drag(s, listOf(14_070_000, 14_071_000, 14_080_000), 300).first)
        assertNull(Spots.pick(emptyList(), 14_074_000, 300, null))
    }

    @Test fun denseSpotsFollowTheFinger() {
        // 6 spot a 60 Hz l'uno dall'altro, raggio 300 Hz: l'aggancio deve seguire il dito verso destra senza restare indietro
        val s = (0..5).map { sp("S${it}AAA", 14_074_000 + it * 60) }
        var cur: Spot? = null
        var last = -1
        for (f in 14_074_000..14_074_300 step 10) {
            cur = Spots.pick(s, f, 300, cur)
            val idx = cur!!.call.substring(1, 2).toInt()
            assertTrue("non torna indietro", idx >= last)
            last = idx
            val nearestIdx = s.indices.minByOrNull { Math.abs(s[it].freqHz - f) }!!
            assertTrue("a $f Hz agganciato S$idx, il più vicino è S$nearestIdx", Math.abs(idx - nearestIdx) <= 1)
        }
        assertEquals("S5AAA", cur!!.call)
        // e verso sinistra
        for (f in 14_074_300 downTo 14_074_000 step 10) cur = Spots.pick(s, f, 300, cur)
        assertEquals("S0AAA", cur!!.call)
    }

    @Test fun denseSpotsNoFlickerAtMidpoint() {
        val s = listOf(sp("A1AAA", 14_074_000), sp("B2BBB", 14_074_100))
        // il dito trema di +-8 Hz attorno al punto di mezzo (50 Hz): al massimo uno o due agganci in tutto
        val path = listOf(14_074_000, 14_074_030, 14_074_058, 14_074_042, 14_074_058, 14_074_042, 14_074_050, 14_074_058, 14_074_042)
        assertTrue(drag(s, path, 300).first <= 2)
        // il dito arriva davvero sul secondo spot: deve agganciarlo
        assertEquals("B2BBB", drag(s, listOf(14_074_000, 14_074_060, 14_074_100), 300).second.last())
    }

    @Test fun expiredSpotDoesNotStayLocked() {
        val a = sp("A1AAA", 14_074_000); val b = sp("B2BBB", 14_074_200)
        assertEquals("A1AAA", Spots.pick(listOf(a, b), 14_074_000, 300, a)!!.call)
        // lo spot agganciato non c'è più nella lista: non resta agganciato, il dito è vicino a B
        assertEquals("B2BBB", Spots.pick(listOf(b), 14_074_100, 300, a)!!.call)
        assertNull(Spots.pick(listOf(b), 14_074_000 - 900, 300, a))
    }

    @Test fun preciseModeFallbackIsControlled() {
        val tol = 100; val loose = 200
        // finestra stretta vuota ma un candidato netto nell'intorno: si aggancia
        val one = listOf(sp("A1AAA", 14_074_150))
        assertNull(Spots.pick(one, 14_074_000, tol, null))
        assertEquals("A1AAA", Spots.pick(one, 14_074_000, tol, null, loose)!!.call)
        // oltre l'intorno: nessun aggancio
        assertNull(Spots.pick(one, 14_073_900, tol, null, loose))
        // due spot quasi equidistanti nell'intorno: nessuna scelta a caso
        val two = listOf(sp("A1AAA", 14_074_150), sp("B2BBB", 14_073_840))
        assertNull(Spots.pick(two, 14_074_000, tol, null, loose))
        // ... ma se uno è nettamente più vicino, vince
        val clear = listOf(sp("A1AAA", 14_074_120), sp("B2BBB", 14_073_810))
        assertEquals("A1AAA", Spots.pick(clear, 14_074_000, tol, null, loose)!!.call)
        // il bersaglio esatto ha sempre la priorità sul fallback
        val both = listOf(sp("A1AAA", 14_074_080), sp("B2BBB", 14_073_860))
        assertEquals("A1AAA", Spots.pick(both, 14_074_000, tol, null, loose)!!.call)
        // rilascio pulito: una volta agganciato si resta fino a 1,4 x raggio largo, poi nessun rimbalzo
        val path = listOf(14_074_000, 14_074_050, 14_074_150, 14_074_300, 14_074_440, 14_074_460, 14_074_440, 14_074_460)
        val r = drag(one, path, tol, loose)
        assertEquals(1, r.first)
        assertEquals("A1AAA", r.second[2]); assertNull(r.second[4]); assertNull(r.second[7])
    }

    @Test fun detailLine() {
        val x = Spot("K1ABC", 14_285_000, SpotTag.POTA or SpotTag.WWFF, "US-1234", "", "SSB", "", now - 180, SpotSource.POTA)
        assertEquals("POTA+WWFF US-1234 · SSB · 14.285", x.detail())
        assertEquals("POTA+WWFF US-1234 · SSB · 14.285 · 3 min fa", x.detail(now))
        assertEquals("14.074", sp("DL1XX", 14_074_000).detail())
    }
}
