package dev.autoauto.controller

import org.json.JSONObject
import java.net.URI

enum class Venue(val appId: String) {
    Atlas("dev.autoauto.atlas"), Reef("dev.autoauto.reef");

    companion object {
        fun fromPackage(name: String?) = entries.firstOrNull { it.appId == name }
    }
}

enum class Side(val label: String) { PLAYER("Player"), BANKER("Banker"), TIE("Tie") }
data class Pattern(val sequence: String, val bet: Side)

data class Control(
    val revision: Long,
    val running: Boolean,
    val betSize: Int,
    val patterns: List<Pattern>
) {
    init {
        require(revision > 0 && betSize in 1..10_000)
        require(patterns.size in 1..16 && patterns.distinctBy { it.sequence }.size == patterns.size)
        require(patterns.all { it.sequence.matches(Regex("[BPT]{1,12}")) })
    }

    fun match(history: String): Pattern? = patterns
        .filter { history.endsWith(it.sequence) }
        .maxByOrNull { it.sequence.length }

    companion object {
        fun parse(json: JSONObject): Control {
            val revision = json.get("revision")
            require(revision is Int || revision is Long)
            val array = json.getJSONArray("patterns")
            require(array.length() in 1..16)
            return Control(
                (revision as Number).toLong(), json.get("running") as Boolean,
                json.get("betSize") as Int,
                List(array.length()) { i ->
                    val item = array.getJSONObject(i)
                    Pattern(item.getString("sequence"), Side.valueOf(item.getString("bet")))
                }
            )
        }
    }
}

fun validOrigin(url: String): Boolean = runCatching {
    val origin = URI(url)
    url.length <= 512 && !origin.host.isNullOrBlank() && origin.rawUserInfo == null &&
        origin.rawQuery == null && origin.rawFragment == null && origin.rawPath in listOf("", "/") &&
        (origin.port == -1 || origin.port in 1..65535) &&
        (origin.scheme == "https" || (origin.scheme == "http" &&
            origin.host in setOf("127.0.0.1", "localhost", "10.0.2.2")))
}.getOrDefault(false)

// Times come from elapsedRealtime so wall-clock adjustments cannot prolong a run.
class RunGate {
    var current: Control? = null
        private set
    private var validUntil = 0L

    fun accept(next: Control, now: Long): Boolean {
        val previous = current
        if (previous != null && next.revision < previous.revision) return false
        require(previous == null || previous.revision != next.revision || previous == next)
        current = next
        validUntil = now + 8_000L
        return true
    }

    fun active(now: Long) = current?.takeIf { it.running && now < validUntil }

    fun disconnect() {
        current = null
        validUntil = 0L
    }

    /** Floating-widget ON/OFF: flip running on the live control and extend validity. */
    fun setRunning(on: Boolean, now: Long): Boolean {
        val c = current ?: return false
        if (c.running == on) return true
        current = c.copy(running = on)
        validUntil = now + 8_000L
        return true
    }
}

data class Table(val venue: Venue, val round: String, val history: String, val status: String) {
    val key get() = venue.name + "/" + round
}

data class Ticket(val table: Table, val pattern: Pattern, val amount: Int, val revision: Long) {
    val receipt get() = pattern.bet.label + " · " + amount + " cr"
}

sealed interface Action {
    data object Wait : Action
    data object Scroll : Action
    data object SetStake : Action
    data class Click(val ticket: Ticket, val attempt: Int) : Action
    data class Report(val ticket: Ticket, val confirmed: Boolean) : Action
}

/** No Android nodes survive a step. Re-read the same round before a single retry. */
class BetExecutor {
    private data class Pending(val ticket: Ticket, val attempt: Int, val due: Long)
    private var pending: Pending? = null
    private val attempted = linkedSetOf<String>()

    fun cancel() { pending = null }

    fun next(control: Control, tables: List<Table>, stake: Int?, now: Long): Action {
        if (!control.running) {
            cancel()
            return Action.Wait
        }
        val prior = pending
        if (prior != null) {
            val ticket = prior.ticket
            val row = tables.singleOrNull { it.key == ticket.table.key }
            if (ticket.revision != control.revision || row == null || row.history != ticket.table.history) {
                cancel()
                return Action.Wait
            }
            if (row.status == ticket.receipt) {
                cancel()
                return Action.Report(ticket, true)
            }
            if (now < prior.due) return Action.Wait
            if (prior.attempt == 2 || stake != ticket.amount || row.status != "Open") {
                cancel()
                return Action.Report(ticket, false)
            }
            pending = Pending(ticket, 2, now + 600)
            return Action.Click(ticket, 2)
        }
        if (stake != control.betSize) return Action.SetStake
        for (row in tables) {
            if (row.status != "Open" || row.key in attempted) continue
            val match = control.match(row.history) ?: continue
            val ticket = Ticket(row, match, stake, control.revision)
            attempted.add(row.key)
            if (attempted.size > 512) attempted.remove(attempted.first())
            pending = Pending(ticket, 1, now + 500)
            return Action.Click(ticket, 1)
        }
        return Action.Scroll
    }
}
data class PairStrike(val tableId: String, val sequence: String, val bet: Side,
                      val betSize: Int, val revision: Long) {
    companion object {
        fun parse(json: JSONObject): PairStrike? = try {
            PairStrike(json.getString("tableId"), json.getString("sequence"),
                Side.valueOf(json.getString("bet")), json.getInt("betSize"), json.getLong("revision"))
        } catch (_: Exception) { null }
    }
}