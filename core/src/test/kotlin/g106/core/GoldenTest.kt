package g106.core

import org.junit.Assert.*
import org.junit.Test

/** Verifica che il porting Kotlin dia ESATTAMENTE gli stessi risultati del core Python. */
class GoldenTest {
    private val g = MiniJson.parse(
        GoldenTest::class.java.getResource("/golden.json")!!.readText()).obj()

    private fun mk(seq: Int, dial: Int, mode: Int, flags: Int) = SpectrumFrame(
        seq, dial, dial, 48000, mode, flags, -73.5, ByteArray(512) { ((it * 7 + seq) % 256).toByte() })

    @Test fun frequencies() {
        for (c in g["freq_parse"].arr()) {
            val m = c.obj(); val want = m["hz"]
            if (want == null) assertThrows("in=${m["in"]}", IllegalArgumentException::class.java) { Protocol.parseFrequency(m["in"].str()) }
            else assertEquals("in=${m["in"]}", want.int(), Protocol.parseFrequency(m["in"].str()))
        }
        for (c in g["freq_format"].arr()) assertEquals(c.obj()["text"], Protocol.formatFrequency(c.obj()["hz"].int()))
    }

    @Test fun parser() {
        for (c in g["parser"].arr()) {
            val m = c.obj(); val name = m["name"].str()
            val stream = hexToBytes(m["stream"].str()); val parser = Parser()
            val got = ArrayList<ParserEvent>()
            val sizes = m["chunks"].arr().map { it.int() }
            if (sizes.isEmpty()) got += parser.feed(stream)
            else { var p = 0; for (n in sizes) { got += parser.feed(stream.copyOfRange(p, minOf(p + n, stream.size))); p += n } }
            val want = m["events"].arr()
            assertEquals("$name: n.eventi", want.size, got.size)
            for ((w0, e) in want.zip(got)) {
                val w = w0.obj()
                if (w["t"] == "text") assertEquals(name, w["v"], (e as TextEvent).text)
                else {
                    val f = (e as FrameEvent).frame
                    assertEquals(name, w["seq"].int(), f.sequence); assertEquals(w["dial"].int(), f.dial)
                    assertEquals(w["center"].int(), f.center); assertEquals(w["span"].int(), f.span)
                    assertEquals(w["mode"].int(), f.mode); assertEquals(w["flags"].int(), f.flags)
                    assertEquals(w["meter"].dbl(), f.meter, 1e-12)
                    assertArrayEquals(hexToBytes(w["levels"].str()), f.levels)
                }
            }
            assertEquals("$name: bad", m["bad"].int(), parser.badPackets)
            assertEquals("$name: incomplete", m["incomplete"].int(), parser.incompleteFrames)
        }
    }

    @Test fun crcMatchesBinascii() {
        // "123456789" -> CRC-16/CCITT-FALSE = 0x29B1
        assertEquals(0x29B1, Protocol.crc16("123456789".toByteArray()))
    }

    @Test fun controls() {
        val groups = Controls.GROUPS
        val golden = g["controls"].arr().map { it.obj() }
        assertEquals(golden.size, Controls.ALL.size)
        assertEquals(golden.map { it["group"] }.distinct(), groups.keys.toList())
        for (w in golden) {
            val c = Controls.ALL.getValue(w["id"].int())
            val tag = "id=${c.id}"
            assertEquals(tag, w["label"], c.label); assertEquals(tag, w["low"].int(), c.low)
            assertEquals(tag, w["high"].int(), c.high); assertEquals(tag, w["step"].int(), c.step)
            assertEquals(tag, w["scale"].dbl(), c.scale, 0.0); assertEquals(tag, w["offset"].dbl(), c.offset, 0.0)
            assertEquals(tag, w["names"].arr(), c.names); assertEquals(tag, w["values"].arr().map { it.int() }, c.values)
            for (t in w["texts"].arr()) assertEquals("$tag raw=${t.obj()["raw"]}", t.obj()["text"], c.text(t.obj()["raw"].int()))
            for (v in w["vals"].arr()) {
                val txt = v.obj()["text"].str(); val raw = v.obj()["raw"]
                if (raw == null) assertThrows("$tag '$txt'", IllegalArgumentException::class.java) { c.value(txt) }
                else assertEquals("$tag '$txt'", raw.int(), c.value(txt))
            }
        }
        assertEquals(g["texts"].arr().map { it.arr()[0] to it.arr()[1].int() }, Controls.TEXT_FIELDS)
        val misc = g["misc"].obj()
        assertEquals(misc["vol_max"].arr().map { it.int() }, listOf(Controls.volumeMax(List(57) { 0 }),
            Controls.volumeMax(List(57) { if (it == 41) 1 else 0 })))
        for ((k, v) in misc["bw"].obj()) assertEquals(v.arr().map { it.int() }, Controls.bandwidthChoices(k.toInt()))
    }

    @Test fun palettes() {
        for ((name, t) in g["palettes"].obj()) {
            val m = t.obj()
            assertArrayEquals(name, m["full"].arr().map { it.int() }.toIntArray(), Spectrum.colorTable(name))
            assertArrayEquals(name, m["lim"].arr().map { it.int() }.toIntArray(), Spectrum.colorTable(name, -120.0, -40.0))
            assertArrayEquals(name, m["odd"].arr().map { it.int() }.toIntArray(), Spectrum.colorTable(name, -97.5, -33.0))
        }
    }

    @Test fun spectrumMath() {
        for (c in g["smooth"].arr()) {
            val m = c.obj()
            val out = Spectrum.smooth(m["cur"].arr().map { it.dbl() }.toDoubleArray(), m["tgt"].arr().map { it.dbl() }.toDoubleArray(), m["dt"].dbl())
            val want = m["out"].arr().map { it.dbl() }
            for (i in want.indices) assertEquals(want[i], out[i], 1e-9)
        }
        for (c in g["limits"].arr()) {
            val m = c.obj(); val (f, ce) = Spectrum.parseLimits(m["floor"].str(), m["ceil"].str())
            assertEquals(m["out"].arr()[0].dbl(), f, 0.0); assertEquals(m["out"].arr()[1].dbl(), ce, 0.0)
        }
        val ax = g["axis"].obj()
        assertEquals(ax["labels"].arr().map { it.arr()[1] }, Spectrum.axisLabels(14_074_000).map { it.second })
        assertEquals(ax["levels"].arr().map { it.arr()[1] }, Spectrum.levelLabels(-120.0, -40.0).map { it.second })
        val sp = g["spectrum_points"].obj()
        val fr = DoubleArray(512) { -128 + ((it * 5) % 256) * 0.5 }
        val pts = Spectrum.spectrumPoints(fr, sp["width"].int(), sp["height"].int(), -120.0, -40.0)
        val wantPts = sp["pts"].arr()
        for (i in pts.indices) { assertEquals(wantPts[i].arr()[0].dbl(), pts[i][0], 1e-6); assertEquals(wantPts[i].arr()[1].dbl(), pts[i][1], 1e-6) }
        val peak = pts.minOf { it[1] }
        assertEquals(sp["grad"].arr().map { it.int() }, pts.filterIndexed { i, _ -> i % 17 == 0 }.map { Spectrum.fillGradientIndex(it[1], sp["height"].int(), peak) })
        for (c in g["snap"].arr()) { val m = c.obj(); assertEquals(m["out"].int(), Spectrum.snap(m["f"].dbl(), m["step"].int())) }
        val h = History(); h.append(mk(1, 14_074_000, 2, 4)); h.append(mk(2, 7_074_000, 2, 4))
        for (c in g["history"].arr()) {
            val m = c.obj(); val got = h.frequencyAt(m["x"].dbl(), m["y"].dbl(), m["w"].dbl(), m["phase"].dbl())
            assertEquals("$m", m["out"]?.int(), got)
        }
    }

    @Test fun ft8Records() {
        for (c in g["ft8_records"].arr()) {
            val m = c.obj(); val want = m["rec"]?.obj()
            if (want == null) assertThrows(m["line"].str(), RadioException::class.java) { Ft8Log.parseRecord(m["line"].str()) }
            else {
                val r = Ft8Log.parseRecord(m["line"].str())
                assertEquals(want["sequence"].long(), r.sequence); assertEquals(want["utc_epoch"].long(), r.utcEpoch)
                assertEquals(want["frequency_hz"].long(), r.frequencyHz); assertEquals(want["station_call"], r.stationCall)
                assertEquals(want["callsign"], r.callsign); assertEquals(want["sent_grid"], r.sentGrid)
                assertEquals(want["received_grid"], r.receivedGrid); assertEquals(want["rst_sent"], r.rstSent)
                assertEquals(want["rst_received"], r.rstReceived); assertEquals(want["session"].long(), r.session)
                assertEquals(want["started_ms"].long(), r.startedMs); assertEquals(want["duration_ms"].long(), r.durationMs)
            }
        }
    }

    @Test fun ft8AdifAndUtc() {
        val w = g["ft8_journal"].obj(); val j = w["journal"].obj(); val s = j["snapshot"].obj()
        val snap = Ft8Snapshot(s["count"].int(), s["session"].long(), s["uptime_ms"].long(), s["radio_utc"].long(), s["host_epoch"].dbl(), s["protocol"].int())
        val recs = j["records"].arr().map { it.obj() }.map {
            Ft8Record(it["sequence"].long(), it["utc_epoch"].long(), it["frequency_hz"].long(), it["station_call"].str(),
                it["callsign"].str(), it["sent_grid"].str(), it["received_grid"].str(), it["rst_sent"].str(), it["rst_received"].str(),
                it["session"].long(), it["started_ms"].long(), it["duration_ms"].long())
        }
        val journal = Ft8Journal(snap, recs)
        val adif = Ft8Log.toAdif(journal)
        assertEquals(w["adif"], adif.text); assertEquals(w["missing"].int(), adif.missing); assertEquals(w["estimated"].int(), adif.estimated)
        for ((i, u) in w["utc"].arr().withIndex()) {
            val (epoch, src) = Ft8Log.utcStart(recs[i], snap)
            assertEquals(u.arr()[0]?.long(), epoch); assertEquals(u.arr()[1], src)
        }
        // il JSON di backup e' valido e rilegge gli stessi campi
        val back = MiniJson.parse(Ft8Log.toJson(journal)).obj()
        assertEquals("G106_FT8_LOG", back["format"]); assertEquals(3, back["records"].arr().size)
        assertEquals(snap.hostEpoch, back["snapshot"].obj()["host_epoch"].dbl(), 1e-6)
    }

    @Test fun modelTrace() {
        val m = ScopeModel()
        for ((n, step) in g["model"].obj()["trace"].arr().withIndex()) {
            val t = step.obj(); val op = t["op"].arr(); var ret: Any? = null; var now: Double
            when (val k = op[0].str()) {
                "connected" -> { now = op[1].dbl(); m.onConnected(now) }
                "radio" -> { now = op[4].dbl(); m.onRadio(op[1].int(), op[2].int(), op[3].int(), now) }
                "frame" -> { now = op[5].dbl(); m.onFrame(mk(op[1].int(), op[2].int(), op[3].int(), op[4].int()), now) }
                "tick" -> { now = op[1].dbl(); m.tick(now) }
                "request_tune" -> { now = op[2].dbl(); ret = m.requestTune(op[1].int(), now) }
                "nudge" -> { now = op[3].dbl(); ret = m.nudge(op[1].int(), op[2].int(), now) }
                "due_tune" -> { now = op[1].dbl(); ret = m.dueTune(now) }
                "journal" -> { now = lastNow; m.journalBusy = op[1] as Boolean }
                "closed" -> { now = lastNow; m.onClosed() }
                else -> error(k)
            }
            lastNow = now
            val tag = "passo $n $op"
            val wantRet = t["ret"]
            when (wantRet) { null -> assertNull(tag, ret); is Boolean -> assertEquals(tag, wantRet, ret); else -> assertEquals(tag, wantRet.int(), ret) }
            assertEquals(tag, t["shown"].int(), m.shownFrequency); assertEquals(tag, t["pending"]?.int(), m.pendingTune)
            assertEquals(tag, t["hist"].int(), m.history.size); assertEquals(tag, t["phase"].dbl(), m.waterfallPhase(now), 1e-6)
            assertEquals(tag, t["can_tune"], m.canTune); assertEquals(tag, t["tx"], m.transmitting)
            assertEquals(tag, t["freq"].int(), m.frequency); assertEquals(tag, t["mode"].int(), m.mode)
            val sm = t["smooth"]; val got = m.smoothLevels
            if (sm == null) assertNull(tag, got) else assertEquals(tag, sm.dbl(), got!!.sum(), 1e-4)
        }
    }
    private var lastNow = 0.0
}
