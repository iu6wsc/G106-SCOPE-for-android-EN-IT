package g106.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

class AutoSpotTest {
    // ------------------------------------------------------------------ comando DX
    @Test fun commandFormat() {
        assertEquals("DX 14285.0 IZ1ABC POTA IT-0123 SSB", DxCommand.build(14_285_000, "iz1abc", "IT-0123", "", "SSB"))
        assertEquals("DX 7032.5 IZ1ABC/P SOTA I/PI-001 CW", DxCommand.build(7_032_500, "IZ1ABC/P", "", "I/PI-001", "CW"))
        // entrambe le referenze
        assertEquals("DX 14074.0 IZ1ABC POTA IT-0123 SOTA I/PI-001", DxCommand.build(14_074_000, "IZ1ABC", "IT-0123", "I/PI-001", ""))
        // nessuna referenza: solo il modo, oppure niente commento
        assertEquals("DX 14285.0 IZ1ABC SSB", DxCommand.build(14_285_000, "IZ1ABC", "", "", "SSB"))
        assertEquals("DX 14285.0 IZ1ABC", DxCommand.build(14_285_000, "IZ1ABC", "", "", ""))
        // dati non validi
        assertNull(DxCommand.build(0, "IZ1ABC", "", "", ""))
        assertNull(DxCommand.build(14_285_000, "", "", "", ""))
        assertNull(DxCommand.build(14_285_000, "ABC", "", "", ""))
    }

    @Test fun commentIsShortAndClean() {
        // più parchi: si taglia tra una parola e l'altra, mai oltre 30 caratteri
        val c = DxCommand.comment("IT-0123,IT-0456,IT-0789,IT-1000", "I/PI-001", "USB")
        assertTrue(c.length <= DxCommand.MAX_COMMENT)
        assertTrue(c.startsWith("POTA IT-0123 IT-0456"))
        assertFalse(c.endsWith(" "))
        // niente a-capo né caratteri di controllo: un commento non può diventare un secondo comando
        val evil = DxCommand.comment("IT-0123\r\nbye", "", "SSB\u0007")
        assertFalse(evil.contains('\r') || evil.contains('\n') || evil.contains('\u0007'))
        val inj = DxCommand.build(14_285_000, "IZ1ABC\r\nDX 1 X", "", "", "")!!
        assertFalse(inj.contains('\r') || inj.contains('\n')); assertTrue(inj.startsWith("DX 14285.0 IZ1ABC"))
        assertEquals("a b", DxCommand.clean("  a \t b\r\n"))
    }

    // ------------------------------------------------------------------ regole (soglia, finestra, timer)
    private val t0 = 1_800_000_000L

    @Test fun spotsAtThresholdUsingLastFrequency() {
        val p = AutoSpotPlanner(); p.threshold = 3
        assertFalse(p.onQso(t0, 14_285_000).spot)
        assertFalse(p.onQso(t0 + 60, 14_285_500).spot)
        val r = p.onQso(t0 + 120, 14_286_200)
        assertTrue(r.spot); assertEquals(14_286_200, r.freqHz)        // ultima frequenza usata
        assertEquals(0, p.countNow)                                  // il conteggio riparte
    }

    @Test fun thresholdOneThreeFive() {
        for (n in listOf(1, 3, 5)) {
            val p = AutoSpotPlanner(); p.threshold = n
            var spots = 0
            for (i in 1..n) if (p.onQso(t0 + i, 14_285_000).spot) spots++
            assertEquals("soglia $n", 1, spots)
        }
        val p = AutoSpotPlanner(); p.threshold = 5
        for (i in 1..4) assertFalse(p.onQso(t0 + i, 14_285_000).spot)
        assertTrue(p.onQso(t0 + 5, 14_285_000).spot)
    }

    @Test fun cooldownThirtyMinutesInTheSameZone() {
        val p = AutoSpotPlanner(); p.threshold = 1
        assertTrue(p.onQso(t0, 14_285_000).spot)
        // dentro i 30 minuti: nessuno spot, anche con tanti QSO, e il timer residuo è riportato
        val a = p.onQso(t0 + 600, 14_285_200)
        assertFalse(a.spot); assertEquals(1200L, a.cooldownLeft)
        assertFalse(p.onQso(t0 + 1799, 14_284_000).spot)
        // a 30 minuti esatti si può di nuovo
        assertTrue(p.onQso(t0 + 1800, 14_285_100).spot)
        // ... e di nuovo il timer riparte
        assertFalse(p.onQso(t0 + 1801, 14_285_100).spot)
    }

    @Test fun cooldownWithHigherThresholdCountsAgainFromZero() {
        val p = AutoSpotPlanner(); p.threshold = 3
        for (i in 0..2) p.onQso(t0 + i, 14_285_000)                 // spot al terzo
        // dopo 40 minuti servono comunque altri 3 QSO, non uno solo
        assertFalse(p.onQso(t0 + 2400, 14_285_000).spot)
        assertFalse(p.onQso(t0 + 2410, 14_285_000).spot)
        assertTrue(p.onQso(t0 + 2420, 14_285_000).spot)
    }

    @Test fun frequencyJumpResetsTimerAndCounter() {
        val p = AutoSpotPlanner(); p.threshold = 3
        for (i in 0..2) p.onQso(t0 + i, 14_285_000)                 // spot
        // 5 minuti dopo, spostamento netto oltre ±3 kHz: contatore e timer azzerati, dopo 3 QSO nuovo spot subito
        assertFalse(p.onQso(t0 + 300, 14_290_000).spot)
        assertFalse(p.onQso(t0 + 310, 14_290_200).spot)
        val r = p.onQso(t0 + 320, 14_290_100)
        assertTrue(r.spot); assertEquals(14_290_100, r.freqHz)
    }

    @Test fun windowIsPlusMinusThreeKhzFromTheZone() {
        val p = AutoSpotPlanner(); p.threshold = 2
        p.onQso(t0, 14_285_000)
        assertTrue(p.onQso(t0 + 1, 14_288_000).spot)                // esattamente +3 kHz: stessa zona
        val q = AutoSpotPlanner(); q.threshold = 2
        q.onQso(t0, 14_285_000)
        assertFalse(q.onQso(t0 + 1, 14_288_001).spot)               // oltre: zona nuova, conteggio da 1
        assertEquals(1, q.countNow)
        val r = AutoSpotPlanner(); r.threshold = 2
        r.onQso(t0, 14_285_000)
        assertTrue(r.onQso(t0 + 1, 14_282_000).spot)                // -3 kHz
    }

    @Test fun bandChangeResets() {
        val p = AutoSpotPlanner(); p.threshold = 2
        p.onQso(t0, 14_285_000); p.onQso(t0 + 1, 14_285_000)         // spot sui 20 m
        assertFalse(p.onQso(t0 + 60, 7_150_000).spot)                // 40 m: azzera tutto
        assertTrue(p.onQso(t0 + 70, 7_150_500).spot)                 // dopo 2 QSO parte subito
    }

    @Test fun unknownFrequencyDoesNotCountAndRollbackRetries() {
        val p = AutoSpotPlanner(); p.threshold = 2
        assertFalse(p.onQso(t0, 0).spot); assertEquals(0, p.countNow)
        p.onQso(t0 + 1, 14_285_000)
        assertTrue(p.onQso(t0 + 2, 14_285_000).spot)
        p.rollback()                                                 // invio fallito: si riprova al QSO successivo
        assertTrue(p.onQso(t0 + 3, 14_285_000).spot)
        // un rollback dopo un altro QSO non fa niente
        p.onQso(t0 + 4, 14_285_000)
        p.rollback()
        assertEquals(1, p.countNow)
    }

    @Test fun resetClearsEverything() {
        val p = AutoSpotPlanner(); p.threshold = 1
        assertTrue(p.onQso(t0, 14_285_000).spot)
        p.reset()
        assertTrue(p.onQso(t0 + 5, 14_285_000).spot)
    }

    // ------------------------------------------------------------------ Telnet con un finto nodo
    private class FakeNode(val script: (Socket, CopyOnWriteArrayList<String>, CopyOnWriteArrayList<Int>) -> Unit) : AutoCloseable {
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val lines = CopyOnWriteArrayList<String>()
        val raw = CopyOnWriteArrayList<Int>()
        val port get() = server.localPort
        private val th = Thread {
            try { server.accept().use { script(it, lines, raw) } } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
        override fun close() { try { server.close() } catch (_: Exception) {} }
    }

    private fun Socket.say(s: String) { getOutputStream().write(s.toByteArray(Charsets.ISO_8859_1)); getOutputStream().flush() }
    private fun Socket.readLine(): String {
        val sb = StringBuilder()
        while (true) { val b = getInputStream().read(); if (b < 0 || b == '\n'.code) break; if (b != '\r'.code) sb.append(b.toChar()) }
        return sb.toString()
    }

    private val fast = TelnetTiming(connectMs = 1500, promptMs = 1500, loginMs = 1500, replyMs = 1200, quietMs = 250, totalMs = 6000)
    private val cmd = "DX 14285.0 IZ1ABC POTA IT-0123"

    @Test fun telnetHappyPath() {
        FakeNode { s, lines, _ ->
            s.say("Benvenuto sul nodo\r\nlogin: ")
            lines.add(s.readLine())                               // nominativo
            s.say("Hello Mario\r\nIZ1ABC de NODE 20-Dec-2026 1900Z dxspider >\r\n")
            lines.add(s.readLine())                               // comando DX
            s.say("DX de IZ1ABC:  14285.0  IZ1ABC  POTA IT-0123  1900Z\r\nIZ1ABC de NODE >\r\n")
            lines.add(s.readLine())                               // bye
        }.use { n ->
            val r = DxTelnet.send("127.0.0.1", n.port, "iz1abc", cmd, fast)
            assertEquals(r.toString(), TelnetResult.Code.OK, r.code)
            Thread.sleep(200)
            assertEquals(listOf("IZ1ABC", cmd, "bye"), n.lines.toList())     // login col nominativo, poi il solo comando, poi bye
        }
    }

    @Test fun telnetIgnoresNegotiation() {
        FakeNode { s, lines, raw ->
            // il nodo propone opzioni Telnet: il client deve rifiutarle (WONT/DONT) e continuare
            s.getOutputStream().write(byteArrayOf(255.toByte(), 253.toByte(), 24, 255.toByte(), 251.toByte(), 1))
            s.say("Please enter your call: ")
            // legge le risposte alla negoziazione (6 byte) prima della riga di login
            repeat(6) { raw.add(s.getInputStream().read()) }
            lines.add(s.readLine())
            s.say("IZ1ABC de NODE >\r\n")
            lines.add(s.readLine())
        }.use { n ->
            val r = DxTelnet.send("127.0.0.1", n.port, "IZ1ABC", cmd, fast)
            assertEquals(r.toString(), TelnetResult.Code.OK, r.code)
            assertEquals(listOf(255, 252, 24, 255, 254, 1), n.raw.toList())
            assertEquals("IZ1ABC", n.lines[0]); assertEquals(cmd, n.lines[1])
        }
    }

    @Test fun telnetNodeRefusesSpot() {
        FakeNode { s, lines, _ ->
            s.say("login: "); lines.add(s.readLine())
            s.say("IZ1ABC de NODE >\r\n"); lines.add(s.readLine())
            s.say("Sorry, you are not allowed to spot\r\nIZ1ABC de NODE >\r\n")
            Thread.sleep(500)
        }.use { n ->
            val r = DxTelnet.send("127.0.0.1", n.port, "IZ1ABC", cmd, fast)
            assertEquals(TelnetResult.Code.NODE, r.code)
            assertTrue(r.detail.contains("Sorry"))
        }
    }

    @Test fun telnetPasswordOrExtraQuestionsAreLoginErrors() {
        FakeNode { s, lines, _ ->
            s.say("login: "); lines.add(s.readLine())
            s.say("password: "); Thread.sleep(500)
        }.use { n ->
            assertEquals(TelnetResult.Code.LOGIN, DxTelnet.send("127.0.0.1", n.port, "IZ1ABC", cmd, fast).code)
            assertEquals(1, n.lines.size)                           // il comando DX non è stato inviato
        }
        FakeNode { s, lines, _ ->
            s.say("login: "); lines.add(s.readLine())
            s.say("Hello new user. Please enter your name: "); Thread.sleep(500)
            lines.add("EXTRA")
        }.use { n ->
            assertEquals(TelnetResult.Code.LOGIN, DxTelnet.send("127.0.0.1", n.port, "IZ1ABC", cmd, fast).code)
            assertFalse(n.lines.contains(cmd))
        }
    }

    @Test fun telnetErrorsAreReportedAndBounded() {
        // porta chiusa
        val closed = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertEquals(TelnetResult.Code.CONNECT, DxTelnet.send("127.0.0.1", closed, "IZ1ABC", cmd, fast).code)
        // nodo muto: timeout entro il limite, senza restare appesi
        FakeNode { _, _, _ -> Thread.sleep(4000) }.use { n ->
            val t = System.currentTimeMillis()
            assertEquals(TelnetResult.Code.TIMEOUT, DxTelnet.send("127.0.0.1", n.port, "IZ1ABC", cmd, fast).code)
            assertTrue(System.currentTimeMillis() - t < 5000)
        }
        // il nodo chiude subito dopo il login
        FakeNode { s, _, _ -> s.say("login: "); s.readLine() }.use { n ->
            assertEquals(TelnetResult.Code.LOGIN, DxTelnet.send("127.0.0.1", n.port, "IZ1ABC", cmd, fast).code)
        }
        // dati non validi: non si apre nemmeno il socket
        assertEquals(TelnetResult.Code.BAD_TARGET, DxTelnet.send("", 7300, "IZ1ABC", cmd, fast).code)
        assertEquals(TelnetResult.Code.BAD_TARGET, DxTelnet.send("nodo.example", 0, "IZ1ABC", cmd, fast).code)
        assertEquals(TelnetResult.Code.BAD_TARGET, DxTelnet.send("nodo.example", 7300, "", cmd, fast).code)
        assertEquals(TelnetResult.Code.BAD_TARGET, DxTelnet.send("nodo.example", 7300, "IZ1ABC", "DX 1 X\r\nbye", fast).code)
        assertEquals(TelnetResult.Code.BAD_TARGET, DxTelnet.send("no do", 7300, "IZ1ABC", cmd, fast).code)
        assertNotNull(TelnetTiming())
    }
}
