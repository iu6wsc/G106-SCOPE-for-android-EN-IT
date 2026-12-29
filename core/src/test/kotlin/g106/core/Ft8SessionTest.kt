package g106.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Ft8SessionTest {
    private val F = 7_074_000
    private val T0 = 1_800_000_000_000L          // ms UTC qualunque

    /** Simula [seconds] secondi a passi di 100 ms con frequenza e TX dati; ritorna l'ora finale. */
    private fun run(t: Ft8SessionTracker, from: Long, seconds: Int, hz: Int, tx: Boolean): Long {
        var now = from
        repeat(seconds * 10) { now += 100; t.update(now, hz, tx) }
        return now
    }

    @Test fun channels() {
        assertEquals(7_074_000, Ft8Channels.near(7_074_000, 3000))
        assertEquals(7_074_000, Ft8Channels.near(7_075_500, 3000))
        assertNull(Ft8Channels.near(7_078_500, 3000))
        assertNull(Ft8Channels.near(0, 3000))
        assertEquals(14_074_000, Ft8Channels.near(14_073_000, 3000))
        assertNull(Ft8Channels.near(14_200_000, 3000))
    }

    @Test fun configIsClamped() {
        val c = Ft8Config(dwellMs = 10, timeoutMs = 1, graceMs = 1, toleranceHz = 1, reopenMs = 1).normalized()
        assertEquals(1_000, c.dwellMs); assertEquals(60_000, c.timeoutMs); assertEquals(5_000, c.graceMs)
        assertEquals(500, c.toleranceHz); assertEquals(5_000, c.reopenMs)
        assertEquals(5_000, Ft8Config(dwellMs = 99_000).normalized().dwellMs)
    }

    @Test fun firstTxAfterDwellStartsAutomatically() {
        val t = Ft8SessionTracker()
        var now = run(t, T0, 3, F, false)              // 3 s sul canale, dwell 2 s
        assertFalse(t.active)
        now += 100; t.update(now, F, true)             // primo TX
        assertTrue(t.active)
        assertEquals(now, t.state(now).startUtcMs)
        now = run(t, now, 12, F, true)                 // TX continuo: lastTx segue
        assertEquals(now, t.state(now).lastTxUtcMs)
        assertEquals(1, t.windows().size)
        assertTrue(t.windows()[0].open)
    }

    @Test fun txBeforeDwellDoesNotStart() {
        val t = Ft8SessionTracker()
        var now = T0 + 100; t.update(now, F, false)
        now += 500; t.update(now, F, true)             // dopo 0,5 s: troppo presto
        assertFalse(t.active)
        now = run(t, now, 1, F, true)                  // TX continuo, mai un nuovo "fronte" di salita
        assertFalse(t.active)
        now = run(t, now, 3, F, false)
        now += 100; t.update(now, F, true)             // nuovo TX dopo la permanenza
        assertTrue(t.active)
    }

    @Test fun txOffChannelNeverStarts() {
        val t = Ft8SessionTracker()
        val now = run(t, T0, 5, 14_200_000, false)
        t.update(now + 100, 14_200_000, true)
        assertFalse(t.active)
        t.update(now + 200, 0, true)                   // radio non collegata
        assertFalse(t.active)
    }

    @Test fun timeoutClosesAtLastTx() {
        val t = Ft8SessionTracker()
        var now = run(t, T0, 3, F, false)
        now += 100; t.update(now, F, true)
        val start = now
        now = run(t, now, 13, F, true)
        val lastTx = now
        now = run(t, now, 9 * 60, F, false)            // 9 min senza TX: ancora aperta
        assertTrue(t.active)
        now = run(t, now, 2 * 60, F, false)            // oltre 10 min
        assertFalse(t.active)
        val w = t.windows().single()
        assertEquals(start, w.startUtcMs); assertEquals(lastTx, w.endUtcMs)
        assertEquals(Ft8CloseReason.TIMEOUT, w.reason); assertFalse(w.open)
    }

    @Test fun configurableTimeout() {
        val t = Ft8SessionTracker(Ft8Config(timeoutMs = 120_000))
        var now = run(t, T0, 3, F, false)
        now += 100; t.update(now, F, true)
        now = run(t, now, 100, F, false)
        assertTrue(t.active)
        run(t, now, 30, F, false)
        assertFalse(t.active)
    }

    @Test fun txOutsideWindowClosesAtPreviousTx() {
        val t = Ft8SessionTracker()
        var now = run(t, T0, 3, F, false)
        now += 100; t.update(now, F, true)
        now = run(t, now, 13, F, true)
        val lastGood = now
        now = run(t, now, 5, F, false)
        now = run(t, now, 2, 14_250_000, false)        // sposta la sintonia (SSB)
        assertTrue(t.active)                           // entro il grace
        now += 100; t.update(now, 14_250_000, true)    // TX fuori da FT8
        assertFalse(t.active)
        val w = t.windows().single()
        assertEquals(lastGood, w.endUtcMs); assertEquals(Ft8CloseReason.TX_OUT_OF_WINDOW, w.reason)
    }

    @Test fun leavingWindowClosesAfterGraceOnly() {
        val t = Ft8SessionTracker()
        var now = run(t, T0, 3, F, false)
        now += 100; t.update(now, F, true)
        now = run(t, now, 13, F, true)
        val lastTx = now
        now = run(t, now, 20, 14_200_000, false)       // 20 s fuori: sotto il grace (30 s)
        assertTrue(t.active)
        now = run(t, now, 5, 14_074_000, false)        // salto rapido su un altro canale FT8: la sessione continua
        assertTrue(t.active)
        now = run(t, now, 40, 14_200_000, false)       // 40 s fuori: chiusa
        assertFalse(t.active)
        assertEquals(Ft8CloseReason.LEFT_WINDOW, t.windows().single().reason)
        assertEquals(lastTx, t.windows().single().endUtcMs)
    }

    @Test fun radioDisconnectedCountsAsLeaving() {
        val t = Ft8SessionTracker()
        var now = run(t, T0, 3, F, false)
        now += 100; t.update(now, F, true)
        now = run(t, now, 40, 0, false)
        assertFalse(t.active)
    }

    @Test fun manualStartStopAndUndo() {
        val t = Ft8SessionTracker()
        assertFalse(t.forceStop(T0))                   // niente da fermare
        assertTrue(t.forceStart(T0))
        assertFalse(t.forceStart(T0 + 1))              // già attiva
        assertEquals(Ft8Origin.MANUAL, t.windows().single().startOrigin)
        assertTrue(t.forceStop(T0 + 60_000))
        val w = t.windows().single()
        assertEquals(T0, w.startUtcMs); assertEquals(T0 + 60_000, w.endUtcMs); assertEquals(Ft8CloseReason.MANUAL, w.reason)
        // chiusura accidentale: si riprende entro 20 s
        assertTrue(t.canReopen(T0 + 70_000))
        assertTrue(t.state(T0 + 70_000).reopenLeftMs in 1..20_000)
        assertTrue(t.reopen(T0 + 70_000))
        assertTrue(t.active)
        assertEquals(T0, t.windows().single().startUtcMs)   // stessa sessione, stesso inizio
        assertTrue(t.windows().single().open)
    }

    @Test fun reopenExpires() {
        val t = Ft8SessionTracker()
        t.forceStart(T0); t.forceStop(T0 + 1000)
        assertFalse(t.canReopen(T0 + 1000 + 21_000))
        assertFalse(t.reopen(T0 + 1000 + 21_000))
        assertFalse(t.active)
    }

    @Test fun reopenAfterTimeoutDoesNotCloseAgainAtOnce() {
        val t = Ft8SessionTracker(Ft8Config(timeoutMs = 60_000))
        var now = run(t, T0, 3, F, false)
        now += 100; t.update(now, F, true)
        now = run(t, now, 70, F, false)                // chiusa dal timeout
        assertFalse(t.active)
        now += 1000
        assertTrue(t.reopen(now))
        now = run(t, now, 10, F, false)                // il timeout riparte da adesso
        assertTrue(t.active)
    }

    @Test fun historyIsBoundedAndSorted() {
        val t = Ft8SessionTracker()
        var now = T0
        repeat(12) { t.forceStart(now); now += 1000; t.forceStop(now); now += 30_000 }
        val w = t.windows()
        assertEquals(Ft8SessionTracker.MAX_HISTORY, w.size)
        assertEquals(w.sortedBy { it.startUtcMs }, w)
        t.clear()
        assertTrue(t.windows().isEmpty()); assertNull(t.last()); assertFalse(t.active)
    }

    @Test fun lastReturnsOpenSession() {
        val t = Ft8SessionTracker()
        t.forceStart(T0)
        assertNotNull(t.last()); assertTrue(t.last()!!.open)
    }
}
