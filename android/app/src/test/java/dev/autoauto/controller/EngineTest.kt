package dev.autoauto.controller

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EngineTest {
    private val short = Pattern("BP", Side.BANKER)
    private val long = Pattern("BBBP", Side.PLAYER)
    private val tie = Pattern("TP", Side.TIE)
    private val control = Control(1, true, 10, listOf(short, long, tie))
    private val atlas = Table(Venue.Atlas, "05-18", "TPTBBBP", "Open")
    private val executor = BetExecutor()
    private fun step(time: Long, table: Table = atlas, stake: Int = 10, c: Control = control) =
        executor.next(c, listOf(table), stake, time)

    @Test fun matchesOnlyTheLongestSuffix() {
        assertEquals(long, control.match("TTTBBBP"))
        assertEquals(short, control.match("TBBP"))
        assertEquals(tie, control.match("BBTP"))
        assertNull(control.match("BBBPB"))
        assertNull(control.match(""))
    }

    @Test fun handlesOnlyValidSnapshots() {
        val data = JSONObject("""{"revision":1,"running":true,"betSize":2,"patterns":[{"sequence":"TP","bet":"TIE"}]}""")
        assertEquals(Control(1, true, 2, listOf(tie)), Control.parse(data))
        for (invalid in listOf(-1, 0, 10001, 1.1, "2", true)) {
            assertThrows(Exception::class.java) { Control.parse(data.put("betSize", invalid)) }
        }
        assertThrows(Exception::class.java) { control.copy(patterns = listOf(short, short)) }
        assertThrows(Exception::class.java) { control.copy(patterns = listOf(Pattern("XX", Side.TIE))) }
    }

    @Test fun onlyAllowsLocalHttpOrHttpsOrigins() {
        listOf("http://10.0.2.2:3000", "http://127.0.0.1:3000", "https://example.com/").forEach {
            assertTrue(it, validOrigin(it))
        }
        listOf("http://example.com", "https://user@host", "https://host/path", "https://h:65536",
            "http://localhost.evil", "file:///etc", "https://h?query", "https://h#token", "").forEach {
            assertFalse(it, validOrigin(it))
        }
        assertNull(Venue.fromPackage("dev.autoauto.atlas.fake"))
    }

    @Test fun leaseExpiresAndStaleCommandsCannotRestart() {
        val gate = RunGate()
        assertNull(gate.active(0))
        gate.accept(control, 50)
        assertEquals(control, gate.active(8049))
        assertNull(gate.active(8050))
        gate.accept(control, 8100)
        assertNotNull(gate.active(8101))
        gate.accept(control.copy(revision = 2, running = false), 8110)
        assertFalse(gate.accept(control, 8120))
        assertNull(gate.active(8121))
        assertThrows(Exception::class.java) { gate.accept(control.copy(revision = 2), 8130) }
        gate.disconnect()
        assertNull(gate.active(8131))
        assertTrue(gate.accept(control, 8200))
    }

    @Test fun usesGlobalStakeAndDoesNotMixTableHistories() {
        assertEquals(Action.SetStake, step(0, stake = 20))
        assertEquals(Action.Scroll, executor.next(control,
            listOf(atlas.copy(history = "BBB"), atlas.copy(history = "P", round = "02-18")), 10, 10))
        assertEquals(Action.Scroll, step(15, atlas.copy(status = "Closed")))
        val action = step(20) as Action.Click
        assertEquals(10, action.ticket.amount)
        assertEquals(long, action.ticket.pattern)
    }

    @Test fun verifiesUiReceiptAndSuppressesDuplicateRoundEvenAfterRestartCommand() {
        val click = step(0) as Action.Click
        assertEquals(Action.Report(click.ticket, true), step(100, atlas.copy(status = "Player · 10 cr")))
        assertEquals(Action.Scroll, step(500))
        assertEquals(Action.Scroll, step(1000, c = control.copy(revision = 2)))
        assertTrue(step(1500, atlas.copy(venue = Venue.Reef)) is Action.Click)
    }

    @Test fun failsOnceAfterExactlyTwoAttempts() {
        val first = step(0) as Action.Click
        assertEquals(1, first.attempt)
        assertEquals(Action.Wait, step(499))
        assertEquals(Action.Click(first.ticket, 2), step(500))
        assertEquals(Action.Wait, step(1099))
        assertEquals(Action.Report(first.ticket, false), step(1100))
        assertEquals(Action.Scroll, step(1600))
        assertTrue(step(1700, atlas.copy(round = "05-19")) is Action.Click)
    }

    @Test fun cancelsRetriesOnStopOrChange() {
        step(0)
        assertEquals(Action.Wait, step(750, c = control.copy(running = false)))
        assertEquals(Action.Scroll, step(800))
        val next = atlas.copy(round = "05-19")
        assertTrue(step(1000, next) is Action.Click)
        assertEquals(Action.Wait, step(2000, next.copy(round = "05-20")))
        assertTrue(step(3000, next.copy(round = "05-20")) is Action.Click)
        assertEquals(Action.Wait, step(4000, next.copy(round = "05-20"), c = control.copy(revision = 2)))
    }
}
