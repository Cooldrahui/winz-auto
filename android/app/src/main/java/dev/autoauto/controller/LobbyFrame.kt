package dev.autoauto.controller

import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import java.io.Closeable
import java.util.Collections
import java.util.IdentityHashMap

/** Nodes are scoped to one pass. Do not retain a stale button across a scroll or retry. */
class LobbyFrame(private val root: AccessibilityNodeInfo, private val venue: Venue) : Closeable {
    private val nodes = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())
    private val rows = mutableMapOf<String, AccessibilityNodeInfo>()
    private val prefix = venue.appId + ":id/"
    private val token = Regex("AA:([0-9]{2}-[0-9]{1,12})")
    private val history = Regex("[BPT]{1,12}")
    private lateinit var scroll: AccessibilityNodeInfo
    private lateinit var input: AccessibilityNodeInfo
    val stake: Int? get() = input.text?.toString()?.toIntOrNull()

    init { nodes.add(root) }

    private fun AccessibilityNodeInfo.byId(id: String): List<AccessibilityNodeInfo> {
        val found = findAccessibilityNodeInfosByViewId(prefix + id)
        nodes.addAll(found)
        return found.filter { it.packageName == venue.appId && it.isVisibleToUser }
    }

    private fun AccessibilityNodeInfo.byText(label: String): AccessibilityNodeInfo? {
        val found = findAccessibilityNodeInfosByText(label)
        nodes.addAll(found)
        // Android returns substring matches. Accept exactly one matching label in this table.
        return found.singleOrNull {
            it.packageName == venue.appId && it.isVisibleToUser && it.isClickable &&
                it.text?.toString()?.trim()?.equals(label, ignoreCase = true) == true
        }
    }

    private fun readHistory(row: AccessibilityNodeInfo): String? {
        val value = when (venue) {
            Venue.Atlas -> row.byId("road").singleOrNull()?.text?.toString()?.replace(" ", "") ?: return null
            Venue.Reef -> {
                val beads = row.byId("beads").singleOrNull() ?: return null
                val count = beads.childCount
                if (count !in 1..12) return null
                val ordered = StringBuilder()
                for (i in 0 until count) {
                    val bead = beads.getChild(i) ?: return null
                    nodes.add(bead)
                    val mark = bead.text?.toString() ?: return null
                    if (!bead.isVisibleToUser || mark !in listOf("B", "P", "T")) return null
                    ordered.append(mark)
                }
                ordered.toString()
            }
        }
        return value.takeIf { history.matches(it) }
    }

    fun read(): List<Table>? {
        scroll = root.byId("lobby_scroll").singleOrNull() ?: return null
        input = root.byId("stake").singleOrNull()?.takeIf { it.isEditable && it.isEnabled } ?: return null
        val tables = mutableListOf<Table>()
        for (node in scroll.byId("table")) {
            val round = token.matchEntire(node.contentDescription?.toString().orEmpty())?.groupValues?.get(1)
                ?: continue
            val status = node.byId("status").singleOrNull()?.text?.toString() ?: continue
            // A partial card at the bottom may expose its road before the buttons.
            // Leave it for the next overlapping scroll instead of counting a miss.
            if (status == "Open" && when (venue) {
                Venue.Atlas -> node.byId("bet_player").isEmpty()
                Venue.Reef -> node.byText("Player") == null
            }) continue
            val road = readHistory(node) ?: continue
            val table = Table(venue, round, road, status)
            if (rows.put(table.key, node) != null) return null
            tables.add(table)
        }
        return tables
    }

    fun setStake(amount: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, amount.toString())
        }
        return input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun click(ticket: Ticket): Boolean {
        val row = rows[ticket.table.key] ?: return false
        if (!row.refresh() || row.contentDescription?.toString() != "AA:" + ticket.table.round) return false
        val side = ticket.pattern.bet
        val id = "bet_" + side.name.lowercase()
        val button = row.byId(id).singleOrNull() ?: row.byText(side.label) ?: return false
        if (!button.isClickable || !button.isEnabled || button.text?.toString() != side.label) return false
        if (!input.refresh() || stake != ticket.amount) return false
        return button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun scroll(forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return scroll.performAction(action)
    }

    @Suppress("DEPRECATION")
    override fun close() {
        if (Build.VERSION.SDK_INT < 33) nodes.forEach { it.recycle() }
        nodes.clear()
        rows.clear()
    }
}
