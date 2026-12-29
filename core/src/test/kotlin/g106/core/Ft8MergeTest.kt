package g106.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Ft8MergeTest {
    private val ACQ = 1_800_020_000L                 // acquisizione (s)
    private val S = 1_800_010_000L                   // inizio sessione osservata (s)
    private val E = S + 3_600                        // fine: 1 ora dopo

    private fun rec(seq: Long, call: String = "IZ1ABC", utc: Long = 0, session: Long = 5, startedMs: Long = seq * 60_000, durMs: Long = 50_000,
                    freq: Long = 14_074_000, sent: String = "-10", rcvd: String = "-12") =
        Ft8Record(seq, utc, freq, "IK1XYZ", call, "JN35", "JN45", sent, rcvd, session, startedMs, durMs)

    private fun journal(vararg r: Ft8Record, session: Long = 9, uptimeMs: Long = 10_000_000) =
        Ft8Journal(Ft8Snapshot(r.size, session, uptimeMs, 0, ACQ.toDouble()), r.toList())

    private fun win(s: Long = S, e: Long = E, open: Boolean = false) =
        Ft8Window(s * 1000, e * 1000, open, Ft8Origin.AUTO, if (open) null else Ft8CloseReason.TIMEOUT)

    private fun qso(call: String, epoch: Long, hz: Int = 14_074_000, mode: String = "FT8") =
        Qso(1, epoch, call, hz, ModeSel(mode), "-10", "-10", QsoRole.HUNTER)

    // ------------------------------------------------------------------ ora UTC
    @Test fun radioTimeIsKeptUntouched() {
        val r = rec(1, utc = 1_790_000_000)
        val it = Ft8Merge.resolve(journal(r), listOf(win())).single()
        assertEquals(Ft8Merge.TimeSource.RADIO, it.source)
        assertEquals(1_790_000_000L, it.startEpoch); assertEquals(1_790_000_050L, it.endEpoch)
        assertFalse(it.estimated)
    }

    @Test fun uptimeEstimateUsesSameRuleAsAdif() {
        // stessa sessione della radio: ora ricostruita dall'uptime (stessa formula di Ft8Log.utcStart)
        val r = rec(1, session = 9, startedMs = 9_000_000)
        val j = journal(r, session = 9, uptimeMs = 10_000_000)
        val it = Ft8Merge.resolve(j, listOf(win())).single()
        assertEquals(Ft8Merge.TimeSource.UPTIME, it.source)
        assertEquals((ACQ - 1000), it.startEpoch)
        assertEquals(Ft8Log.utcStart(r, j.snapshot).first, it.startEpoch)
    }

    @Test fun implausibleRadioTimeCountsAsMissing() {
        val r = rec(1, utc = 12345)                   // orologio non sincronizzato (1970)
        val it = Ft8Merge.resolve(journal(r), listOf(win())).single()
        assertEquals(Ft8Merge.TimeSource.SESSION, it.source)
    }

    @Test fun onlyMissingRecordsAreEstimated() {
        val a = rec(1, utc = 1_790_000_000)
        val b = rec(2)                                // senza ora
        val items = Ft8Merge.resolve(journal(a, b), listOf(win()))
        assertEquals(Ft8Merge.TimeSource.RADIO, items[0].source)
        assertEquals(1_790_000_000L, items[0].startEpoch)
        assertEquals(Ft8Merge.TimeSource.SESSION, items[1].source)
    }

    @Test fun sessionEstimateKeepsRealSpacingAndStaysInWindow() {
        // 3 QSO a 0, 4 e 10 min dall'inizio nell'uptime della radio, durata 50 s: span ≈ 10 min 50 s, finestra 1 h
        val rs = arrayOf(rec(1, startedMs = 1_000_000), rec(2, startedMs = 1_240_000), rec(3, startedMs = 1_600_000))
        val items = Ft8Merge.resolve(journal(*rs), listOf(win()))
        assertTrue(items.all { it.source == Ft8Merge.TimeSource.SESSION && it.estimated })
        assertEquals(240L, items[1].startEpoch - items[0].startEpoch)
        assertEquals(360L, items[2].startEpoch - items[1].startEpoch)
        assertTrue(items.all { it.startEpoch >= S && it.endEpoch <= E })
        // centrato nella finestra
        val slack = (E - S) - (600L + 50L)
        assertEquals(S + slack / 2, items[0].startEpoch)
    }

    @Test fun sessionEstimateNeverExceedsTolerance() {
        // blocco di 70 min in una finestra di 1 h: sfora di 5 min al massimo per parte
        val rs = arrayOf(rec(1, startedMs = 0), rec(2, startedMs = 4_150_000))
        val items = Ft8Merge.resolve(journal(*rs), listOf(win()))
        assertTrue(items.first().startEpoch >= S - Ft8Merge.TOLERANCE_S)
        assertTrue(items.last().endEpoch <= E + Ft8Merge.TOLERANCE_S)
        assertEquals(4150L, items[1].startEpoch - items[0].startEpoch)
    }

    @Test fun veryLongBlockIsCompressedIntoWindow() {
        val rs = arrayOf(rec(1, startedMs = 0), rec(2, startedMs = 3_000_000), rec(3, startedMs = 36_000_000))   // 10 h di uptime
        val items = Ft8Merge.resolve(journal(*rs), listOf(win()))
        assertTrue(items.all { it.startEpoch >= S && it.startEpoch <= E })
        assertTrue(items[0].startEpoch < items[1].startEpoch && items[1].startEpoch < items[2].startEpoch)
        assertEquals(S, items[0].startEpoch)
    }

    @Test fun differentRadioSessionsAreSpreadEvenly() {
        val items = Ft8Merge.resolve(journal(rec(1, session = 3), rec(2, session = 4), rec(3, session = 4)), listOf(win()))
        assertTrue(items.all { it.startEpoch in S..E })
        assertTrue(items[0].startEpoch < items[1].startEpoch && items[1].startEpoch < items[2].startEpoch)
    }

    @Test fun singleRecordInWindow() {
        val it = Ft8Merge.resolve(journal(rec(1)), listOf(win())).single()
        assertTrue(it.startEpoch in S..E)
    }

    @Test fun noSessionFallsBackToAcquisitionTime() {
        val a = Ft8Merge.resolve(journal(rec(1, session = 3), rec(2, session = 4)), emptyList())
        assertTrue(a.all { it.source == Ft8Merge.TimeSource.ACQUISITION && it.startEpoch == ACQ })
        // stessa sessione della radio: gli intervalli veri restano, il blocco finisce all'acquisizione
        val b = Ft8Merge.resolve(journal(rec(1, startedMs = 1_000_000), rec(2, startedMs = 1_300_000)), emptyList())
        assertTrue(b.all { it.source == Ft8Merge.TimeSource.ACQUISITION })
        assertEquals(300L, b[1].startEpoch - b[0].startEpoch)
        assertEquals(ACQ, b[1].endEpoch)
    }

    @Test fun sessionsStartedAfterAcquisitionAreIgnored() {
        val future = win(ACQ + 4000, ACQ + 5000)
        val items = Ft8Merge.resolve(journal(rec(1)), listOf(future))
        assertEquals(Ft8Merge.TimeSource.ACQUISITION, items.single().source)
    }

    @Test fun envelopeJoinsCloseSessionsAndStopsAtBigGap() {
        val w1 = win(1_000_000, 1_000_600)
        val w2 = win(1_001_000, 1_001_900)             // 400 s dopo la prima: stessa attività
        val w3 = win(1_100_000, 1_100_500)             // molto dopo
        assertEquals(1_000_000L to 1_001_900L, Ft8Merge.envelope(listOf(w1, w2), 1_200_000))
        assertEquals(1_100_000L to 1_100_500L, Ft8Merge.envelope(listOf(w1, w2, w3), 1_200_000))
        assertNull(Ft8Merge.envelope(emptyList(), 1))
        // sessione in corso con fine = ultimo TX
        assertNotNull(Ft8Merge.envelope(listOf(win(S, S, open = true)), ACQ))
    }

    // ------------------------------------------------------------------ piano e deduplica
    @Test fun planAddsEverythingWhenLogbookIsEmpty() {
        val p = Ft8Merge.plan(journal(rec(1, utc = 1_790_000_000), rec(2, "DL1ABC", utc = 1_790_000_300)), emptyList(), emptyList())
        assertEquals(2, p.toAdd.size); assertEquals(0, p.duplicates); assertEquals(0, p.invalid)
        assertEquals(2, p.fromRadio); assertEquals(0, p.estimated)
        assertNull(p.windowStartS)
    }

    @Test fun duplicatesAreSkippedOnlyWhenSameCallBandModeAndCloseInTime() {
        val t = 1_790_000_000L
        val j = journal(rec(1, "IZ1ABC", utc = t), rec(2, "IZ1ABC", utc = t + 3600), rec(3, "DL1ABC", utc = t), rec(4, "IZ1ABC", utc = t, freq = 7_074_000))
        val existing = listOf(qso("IZ1ABC", t + 120))                     // 20 m, FT8, 2 min dopo
        val p = Ft8Merge.plan(j, emptyList(), existing)
        assertEquals(1, p.duplicates)                                    // solo il primo
        assertEquals(listOf(2L, 3L, 4L), p.toAdd.map { it.record.sequence })
    }

    @Test fun differentModeOrBandIsNotDuplicate() {
        val t = 1_790_000_000L
        val j = journal(rec(1, utc = t))
        assertEquals(1, Ft8Merge.plan(j, emptyList(), listOf(qso("IZ1ABC", t, mode = "SSB"))).toAdd.size)
        assertEquals(1, Ft8Merge.plan(j, emptyList(), listOf(qso("IZ1ABC", t, hz = 7_074_000))).toAdd.size)
        assertEquals(1, Ft8Merge.plan(j, emptyList(), listOf(qso("IZ1ABD", t))).toAdd.size)
    }

    @Test fun mergingTwiceAddsNothingTheSecondTime() {
        val t = 1_790_000_000L
        val j = journal(rec(1, utc = t), rec(2, "DL1ABC", utc = t + 200), rec(3, "OE1ABC", utc = t + 400))
        val lb = Logbook()
        val p1 = Ft8Merge.plan(j, emptyList(), lb.operations.flatMap { it.qsos })
        for (i in p1.toAdd) lb.save(t + 1000, Ft8Merge.draft(i))
        assertEquals(3, lb.operations.flatMap { it.qsos }.size)
        val p2 = Ft8Merge.plan(j, emptyList(), lb.operations.flatMap { it.qsos })
        assertEquals(0, p2.toAdd.size); assertEquals(3, p2.duplicates)
    }

    @Test fun estimatedTimesUseWiderDedupeWindow() {
        val j = journal(rec(1))                                          // senza ora → stimata nella finestra
        val est = Ft8Merge.resolve(j, listOf(win())).single().startEpoch
        val near = listOf(qso("IZ1ABC", est + 900))                      // 15 min: > 10 ma < 20
        assertEquals(0, Ft8Merge.plan(j, listOf(win()), near).toAdd.size)
        val far = listOf(qso("IZ1ABC", est + 1500))
        assertEquals(1, Ft8Merge.plan(j, listOf(win()), far).toAdd.size)
        val p = Ft8Merge.plan(j, listOf(win()), emptyList())
        assertEquals(1, p.estimatedBySession); assertEquals(S, p.windowStartS); assertEquals(E, p.windowEndS)
    }

    @Test fun identicalRecordsInSameDownloadCountOnce() {
        val t = 1_790_000_000L
        val p = Ft8Merge.plan(journal(rec(1, utc = t), rec(2, utc = t)), emptyList(), emptyList())
        assertEquals(1, p.toAdd.size); assertEquals(1, p.duplicates)
    }

    @Test fun invalidCallOrFrequencyIsSkipped() {
        val t = 1_790_000_000L
        val p = Ft8Merge.plan(journal(rec(1, "ABCDEF", utc = t), rec(2, "123456", utc = t), rec(3, "IZ1ABC", utc = t)), emptyList(), emptyList())
        assertEquals(1, p.toAdd.size); assertEquals(2, p.invalid)
    }

    @Test fun draftBecomesFt8QsoAtItsOwnTime() {
        val t = 1_790_000_000L
        val i = Ft8Merge.resolve(journal(rec(1, "iz1abc", utc = t, sent = "-07", rcvd = "+02")), emptyList()).single()
        val d = Ft8Merge.draft(i)
        assertEquals("FT8", d.mode.mode); assertEquals(14_074_000, d.freqHz); assertEquals(t, d.epochSec)
        val lb = Logbook()
        val (op, q) = lb.save(t + 5 * 86_400, d)                         // oggi è un altro giorno: finisce nell'operazione odierna
        assertEquals(Logbook.dayOf(t + 5 * 86_400), op.day)
        assertEquals("IZ1ABC", q.call); assertEquals(t, q.epochSec); assertEquals("-07", q.rstSent); assertEquals("+02", q.rstRcvd)
        assertEquals("20M", q.band)
    }

    @Test fun mergedQsosExportAsNormalAdif() {
        val t = 1_790_000_000L
        val lb = Logbook(); lb.myCall = "IK1XYZ"
        for (i in Ft8Merge.plan(journal(rec(1, utc = t)), emptyList(), emptyList()).toAdd) lb.save(t + 10, Ft8Merge.draft(i))
        val adi = Adif.toAdif(lb.operations.single(), lb.myCall, t + 20)
        assertTrue(adi.contains("<CALL:6>IZ1ABC"))
        assertTrue(adi.contains("<MODE:3>FT8"))
        assertTrue(adi.contains("<QSO_DATE:8>"))
        assertTrue(adi.contains("<TIME_ON:6>"))
    }
}
