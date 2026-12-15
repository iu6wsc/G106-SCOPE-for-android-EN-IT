package g106.core

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RadioLinkTest {
    private class Session(val radio: FakeRadio, baud: Int = 115200) {
        val events = LinkedBlockingQueue<RadioEvent>()
        val link = RadioLink(baud, { radio }, { events.put(it) }).also { it.start() }
        fun collect(timeoutS: Long = 8, until: (RadioEvent) -> Boolean): List<RadioEvent> {
            val got = ArrayList<RadioEvent>(); val end = System.nanoTime() + timeoutS * 1_000_000_000
            while (System.nanoTime() < end) {
                val e = events.poll(50, TimeUnit.MILLISECONDS) ?: continue
                got += e; if (until(e)) return got
            }
            fail("evento atteso non arrivato; ricevuti: ${got.map { it::class.simpleName }.takeLast(12)}"); error("")
        }
        fun waitFor(timeoutS: Long = 5, cond: () -> Boolean): Boolean {
            val end = System.nanoTime() + timeoutS * 1_000_000_000
            while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(20) }
            return cond()
        }
        fun stop() { link.stopLink(); link.join(3000) }
    }

    @Test fun fullSession() {
        val s = Session(FakeRadio())
        try {
            val got = s.collect { it is RadioEvent.Settings }
            assertTrue(got.contains(RadioEvent.Baud(230400)))
            assertTrue(got.any { it is RadioEvent.Connected }); assertTrue(got.any { it is RadioEvent.Radio })
            assertEquals(230400, s.radio.radioBaud); assertEquals(2, s.radio.streamVersion)
            assertEquals(57, (got.last() as RadioEvent.Settings).values.size)
            var frame: SpectrumFrame? = null
            s.waitFor(3) { frame = s.link.frame(); frame != null }
            assertEquals(14_074_000, frame!!.dial)
            s.link.tune(7_074_000); s.link.setting(3, 12); s.link.action(4); s.link.text(1, "JN62")
            s.collect { it is RadioEvent.Ack && it.command == "ZH" && it.ident == 1 }
            Thread.sleep(400)
            assertEquals(7_074_000, s.radio.freq); assertEquals(12, s.radio.values[3]); assertEquals("JN62", s.radio.texts[1])
            assertTrue(s.radio.log.contains("ZF00007074000")); assertTrue(s.radio.log.contains("ZV3,12"))
        } finally { s.stop() }
        assertFalse(s.link.isAlive); assertTrue(s.radio.closed); assertEquals(115200, s.radio.baudRate)
    }

    @Test fun journalOperations() {
        val s = Session(FakeRadio())
        try {
            s.collect { it is RadioEvent.Settings }
            assertTrue(s.link.requestJournal(JournalJob(JournalAction.SYNC)))
            var ev = s.collect { it is RadioEvent.JournalDone || it is RadioEvent.JournalError }
            assertTrue(ev.last().toString(), ev.last() is RadioEvent.JournalDone)
            s.link.frame()
            assertTrue(s.waitFor(4) { s.link.frame() != null }); assertEquals(2, s.radio.streamVersion)
            var saved: Ft8Journal? = null
            assertTrue(s.link.requestJournal(JournalJob(JournalAction.DOWNLOAD) { j -> saved = j; "QSO salvati: ${j.records.size}" }))
            ev = s.collect { it is RadioEvent.JournalDone || it is RadioEvent.JournalError }
            assertTrue(ev.last().toString(), ev.last() is RadioEvent.JournalDone)
            assertEquals(listOf(1L, 2L, 3L), saved!!.records.map { it.sequence })
            val adif = Ft8Log.toAdif(saved!!)
            assertEquals(0, adif.missing); assertEquals(1, adif.estimated)   // il 1o QSO ha UTC 0: stimato dall'uptime
            assertTrue(s.link.requestJournal(JournalJob(JournalAction.CLEAR)))
            ev = s.collect { it is RadioEvent.JournalDone || it is RadioEvent.JournalError }
            assertTrue(ev.last().toString(), ev.last() is RadioEvent.JournalDone)
            assertTrue(s.radio.records.isEmpty())
            assertTrue(s.waitFor(5) { s.radio.radioBaud == 230400 })
        } finally { s.stop() }
    }

    @Test fun corruptJournalIsNotErasedAndReportsError() {
        val radio = FakeRadio().also { it.corruptRecord = true }
        val s = Session(radio)
        try {
            s.collect { it is RadioEvent.Settings }
            s.link.requestJournal(JournalJob(JournalAction.DOWNLOAD) { "non deve essere chiamato" })
            val ev = s.collect { it is RadioEvent.JournalDone || it is RadioEvent.JournalError }
            assertTrue(ev.last() is RadioEvent.JournalError)
            assertEquals(3, radio.records.size)
        } finally { s.stop() }
    }

    @Test fun legacyFirmware() {
        val s = Session(FakeRadio(legacy = true, supportsFast = false))
        try {
            val got = s.collect { it is RadioEvent.Radio }
            assertTrue(got.any { it is RadioEvent.Warning })
            assertTrue(s.waitFor(3) { s.radio.streamVersion == 1 }); assertEquals(115200, s.radio.radioBaud)
        } finally { s.stop() }
    }

    @Test fun noisyStreamKeepsSession() {
        // Risposte malformate (campi vuoti, esadecimale dispari...) e pacchetti troncati NON devono chiudere la sessione.
        val s = Session(FakeRadio(noise = true))
        try {
            s.collect(10) { it is RadioEvent.Settings }
            var frames = 0
            s.waitFor(5) { if (s.link.frame() != null) frames++; frames >= 40 }
            assertTrue("quadri ricevuti: $frames", frames >= 40)
            Thread.sleep(500)
            assertTrue(s.link.isAlive)
            val st = s.link.stats()
            assertTrue(st.ignored > 0); assertTrue(st.frames > 40); assertTrue(st.badPackets > 0)
            assertTrue(s.events.none { it is RadioEvent.Error })
            assertTrue(s.events.any { it is RadioEvent.Diag })
        } finally { s.stop() }
    }

    @Test fun stalledStreamIsResynchronizedBeforeGivingUp() {
        val s = Session(FakeRadio())
        try {
            s.collect { it is RadioEvent.Settings }
            assertTrue(s.waitFor(3) { s.link.frame() != null })
            s.radio.stall = true
            val got = s.collect(6) { it is RadioEvent.Diag && it.text.contains("parser azzerato") }
            assertTrue(got.none { it is RadioEvent.Error })
            Thread.sleep(800)
            s.radio.stall = false
            s.link.frame()
            assertTrue("il flusso deve riprendere dopo lo stallo", s.waitFor(4) { s.link.frame() != null })
            assertTrue(s.link.isAlive); assertTrue(s.link.stats().resyncs >= 1)
        } finally { s.stop() }
    }

    @Test fun silentRadioReportsError() {
        val silent = object : SerialLink {
            override var baudRate = 57600
            override fun read(max: Int): ByteArray { Thread.sleep(5); return ByteArray(0) }
            override fun write(data: ByteArray) {}
            override fun resetInput() {}
            override fun close() {}
        }
        val events = LinkedBlockingQueue<RadioEvent>()
        val link = RadioLink(57600, { silent }, { events.put(it) }).also { it.start() }
        try {
            val end = System.nanoTime() + 8_000_000_000
            var err: RadioEvent.Error? = null
            while (System.nanoTime() < end && err == null) { val e = events.poll(50, TimeUnit.MILLISECONDS); if (e is RadioEvent.Error) err = e }
            assertNotNull(err); assertTrue(err!!.text.contains("Nessuna risposta"))
        } finally { link.stopLink(); link.join(3000) }
    }
}
