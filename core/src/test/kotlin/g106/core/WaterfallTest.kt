package g106.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Waterfall morbido (interpolazione, filtri, tavolozza, buffer ad anello) e sonda TX. */
class WaterfallTest {
    private fun frame(seq: Int, tx: Boolean, meter: Double = -70.0, fill: (Int) -> Int) = SpectrumFrame(
        seq, 7_099_000, 7_099_000, 48_000, 0, if (tx) 1 else 4, meter, ByteArray(Spectrum.POINTS) { fill(it).toByte() })

    private fun row(fill: (Int) -> Int, blank: Boolean = false, tx: Boolean = false) =
        HistoryRow(ByteArray(Spectrum.POINTS) { fill(it).toByte() }, 7_099_000, 48_000, 7_099_000, blank, tx)

    // ------------------------------------------------------------------ matematica
    @Test fun kernelsSumToOne() {
        for (s in 0..2) assertEquals(1.0, WaterfallMath.kernel(s).sum().toDouble(), 1e-6)
    }

    @Test fun contrastCurveShape() {
        for (c in 0..2) {
            assertEquals(0.0, WaterfallMath.contrastCurve(0.0, c), 1e-9)
            assertEquals(1.0, WaterfallMath.contrastCurve(1.0, c), 1e-9)
            assertEquals(0.5, WaterfallMath.contrastCurve(0.5, c), 1e-9)
            var last = -1.0
            for (i in 0..100) { val v = WaterfallMath.contrastCurve(i / 100.0, c); assertTrue(v >= last); last = v }
        }
        assertEquals(0.25, WaterfallMath.contrastCurve(0.25, 0), 1e-9)       // Normale = retta
        assertTrue(WaterfallMath.contrastCurve(0.25, 2) < 0.2)               // Alto: il rumore si scurisce
        assertTrue(WaterfallMath.contrastCurve(0.75, 2) > 0.8)               // ... e i segnali si accendono
    }

    @Test fun lutEndsAndMonotonicBrightnessOfGray() {
        val l = WaterfallMath.lut("RAINBOW", -120.0, -40.0, 0)
        assertEquals(WaterfallMath.LUT_SIZE, l.size)
        assertEquals(0xFF03071D.toInt(), l[0])                               // primo colore della tavolozza (3,7,29)
        assertEquals(0xFFFF141E.toInt(), l[l.size - 1])                      // ultimo (255,20,30)
        val g = WaterfallMath.lut("GRAY", -120.0, -40.0, 1)
        var last = -1
        for (c in g) { val lum = (c shr 16 and 255) + (c shr 8 and 255) + (c and 255); assertTrue(lum >= last); last = lum }
        assertTrue(g.all { it ushr 24 == 0xFF })
    }

    @Test fun upsampleConstantStaysConstant() {
        val work = arrayOf(FloatArray(Spectrum.POINTS), FloatArray(Spectrum.POINTS))
        for (s in 0..2) for (w in intArrayOf(512, 1024, 1536)) {
            val out = FloatArray(w)
            WaterfallMath.upsample(ByteArray(Spectrum.POINTS) { 100 }, out, s, work)
            for (v in out) assertEquals(-78f, v, 1e-3f)
        }
    }

    @Test fun upsampleKeepsRamps() {
        val work = arrayOf(FloatArray(Spectrum.POINTS), FloatArray(Spectrum.POINTS))
        // il livello cresce di 0,5 dB per bin (byte = indice, primi 256 bin): una retta. Tra i bin deve restare una retta, qualunque filtro.
        for (s in 0..2) {
            val out = FloatArray(1024)
            WaterfallMath.upsample(ByteArray(Spectrum.POINTS) { minOf(it, 255).toByte() }, out, s, work)
            for (x in 12 until 500) {
                val bin = (x + 0.5f) / 2 - 0.5f
                assertEquals("smooth=$s x=$x", -128f + 0.5f * bin, out[x], 0.01f)
            }
        }
    }

    @Test fun smoothingSpreadsAndLowersAnIsolatedSpike() {
        val work = arrayOf(FloatArray(Spectrum.POINTS), FloatArray(Spectrum.POINTS))
        val spike = ByteArray(Spectrum.POINTS) { if (it == 256) 200.toByte() else 20 }
        val off = FloatArray(1024); val mid = FloatArray(1024); val hi = FloatArray(1024)
        WaterfallMath.upsample(spike, off, 0, work); WaterfallMath.upsample(spike, mid, 1, work); WaterfallMath.upsample(spike, hi, 2, work)
        assertTrue(off.max() > mid.max() && mid.max() > hi.max())
        assertTrue(hi[512 + 5] > off[512 + 5])                                // più largo ai lati
        assertTrue(hi.max() > -118f + 0.5f * 20)                              // ma il picco resta ben sopra il fondo
    }

    // ------------------------------------------------------------------ buffer
    private fun buffer(w: Int = 64, rows: Int = 10, sub: Int = 3, smooth: Int = 1): WaterfallBuffer {
        val b = WaterfallBuffer(w, rows, sub)
        b.configure(WaterfallMath.lut("RAINBOW", -120.0, -40.0, 1), -120.0, -40.0, smooth)
        b.reset()
        return b
    }

    private fun logical(b: WaterfallBuffer, k: Int) = IntArray(b.width) { b.pix[((b.head + k) % b.height) * b.width + it] }

    @Test fun incrementalEqualsRebuild() {
        for (smooth in 0..2) {
            val h = History(100)
            val inc = buffer(smooth = smooth)
            for (i in 0 until 25) {
                val f = frame(i, false) { x -> ((x * 3 + i * 17) % 200) + 20 }
                h.append(f); inc.push(h[0])
            }
            val full = buffer(smooth = smooth); full.rebuild(h)
            // (la posizione fisica della testa nell'anello può differire: conta l'ordine logico delle righe)
            // la riga più vecchia visibile dipende da quella (non più visibile) che la precede: si confrontano le altre.
            // Senza filtro temporale il risultato è identico; con il filtro ricorsivo la ricostruzione parte da zero e le
            // righe vecchie divergono di pochissimo (decadimento geometrico): si pretende solo una differenza minima (<= 12 su 255 per canale) sulle 2 righe più recenti.
            if (smooth == 0) {
                for (k in 0 until (inc.rows - 1) * inc.sub) assertArrayEquals("smooth=$smooth k=$k", logical(full, k), logical(inc, k))
            } else {
                for (k in 0 until 2 * inc.sub) {
                    val a = logical(full, k); val b = logical(inc, k)
                    for (x in a.indices) for (sh in intArrayOf(16, 8, 0))
                        assertTrue("smooth=$smooth k=$k x=$x", Math.abs((a[x] shr sh and 255) - (b[x] shr sh and 255)) <= 12)
                }
            }
        }
    }

    @Test fun dirtyRangesMirrorTheImage() {
        val b = buffer(rows = 7, sub = 3)
        val shadow = IntArray(b.pix.size)
        fun sync() {
            val d = b.takeDirty() ?: return
            for (i in 0..2 step 2) if (d[i + 1] > 0) System.arraycopy(b.pix, d[i] * b.width, shadow, d[i] * b.width, d[i + 1] * b.width)
        }
        sync()
        for (i in 0 until 30) {                                           // più giri completi dell'anello
            b.push(row({ x -> (x * 5 + i * 11) % 250 }, blank = i % 9 == 4))
            if (i % 4 != 3) sync()                                        // a volte più righe per volta
        }
        sync()
        assertArrayEquals(b.pix, shadow)
        assertNull(b.takeDirty())
    }

    @Test fun blankAndTxRowsHaveTheirOwnColor() {
        val b = buffer(smooth = 0)
        val lut = WaterfallMath.lut("RAINBOW", -120.0, -40.0, 1)
        b.push(row({ 0 }, blank = true))
        assertEquals(lut[0], b.pix[b.head * b.width])
        b.push(row({ 0 }, blank = true, tx = true))
        val tx = b.pix[b.head * b.width]
        assertNotEquals(lut[0], tx)
        assertTrue((tx shr 16 and 255) > (tx and 255))                        // tinta rossastra
        // dopo una riga vuota non si sfuma verso il nero: la prima riga valida è piatta
        b.push(row({ 200 }))
        assertEquals(b.pix[b.head * b.width], b.pix[(b.head + 2) * b.width])
    }

    @Test fun temporalSmoothingCalmsNoise() {
        // stesso rumore a righe alterne: con filtro temporale l'oscillazione tra righe successive si riduce
        fun swing(smooth: Int): Double {
            val b = buffer(w = 16, rows = 8, sub = 1, smooth = smooth)
            b.configure(IntArray(WaterfallMath.LUT_SIZE) { it }, -120.0, -40.0, smooth)   // LUT identità: pixel = indice
            b.reset()
            for (i in 0 until 8) b.push(row({ if (i % 2 == 0) 60 else 200 }))
            var s = 0.0
            for (k in 1 until 6) s += Math.abs(logical(b, k)[8] - logical(b, k + 1)[8])
            return s
        }
        assertTrue(swing(2) < swing(1) && swing(1) < swing(0))
    }

    // ------------------------------------------------------------------ sonda TX
    @Test fun probeNoFramesInTx() {
        val p = TxProbe()
        assertEquals(TxProbe.State.RX, p.state)
        assertTrue(p.update(false, 0.0).isEmpty())
        assertTrue(p.update(true, 1.0).single().startsWith("TX iniziata"))
        assertEquals(TxProbe.State.UNKNOWN, p.state)
        p.update(true, 1.5); assertEquals(TxProbe.State.UNKNOWN, p.state)
        p.update(true, 2.2); assertEquals(TxProbe.State.FROZEN, p.state)
        val mid = p.update(true, 4.1)
        assertTrue(mid.single().contains("NON ha inviato"))
        assertTrue(p.update(true, 4.2).isEmpty())                            // il rapporto a 3 s esce una volta sola
        assertTrue(p.update(false, 6.0).single().startsWith("TX terminata"))
        assertEquals(TxProbe.State.RX, p.state)
    }

    @Test fun probeStaticFramesAreFrozen() {
        val p = TxProbe()
        p.update(true, 0.0)
        var seq = 0
        var t = 0.0
        while (t < 3.5) { p.onFrame(frame(seq++, true, -70.0) { 90 }, t); p.update(true, t); t += 0.05 }
        assertEquals(TxProbe.State.FROZEN, p.state)
        assertTrue(p.summary().contains("FISSO"))
        val end = p.update(false, t).single()
        assertTrue(end.contains("FISSO") && end.contains("meter -70.0"))
    }

    @Test fun probeChangingFramesAreLive() {
        val p = TxProbe()
        p.update(true, 0.0)
        var t = 0.0; var seq = 0
        while (t < 3.5) { val s = seq++; p.onFrame(frame(s, true, -60.0 + s % 5) { (it * 7 + s * 31) % 180 + 30 }, t); p.update(true, t); t += 0.05 }
        assertEquals(TxProbe.State.LIVE, p.state)
        assertTrue(p.summary().contains("cambia"))
        // frame che si interrompono: dopo 0,6 s lo stato torna FROZEN
        p.update(true, t + 0.7)
        assertEquals(TxProbe.State.FROZEN, p.state)
    }

    @Test fun probeIgnoresRxFrames() {
        val p = TxProbe()
        p.onFrame(frame(1, false) { 50 }, 0.0)
        assertTrue(p.update(false, 0.1).isEmpty())
        assertEquals(TxProbe.State.RX, p.state)
    }
}
