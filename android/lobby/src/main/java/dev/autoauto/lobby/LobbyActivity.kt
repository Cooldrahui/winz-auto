package dev.autoauto.lobby

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/** Two offline APK flavors. Atlas exposes named controls. Reef exposes individual
 * result beads and text-only betting buttons in a different order. */
class LobbyActivity : Activity() {
    private val atlas get() = packageName == "dev.autoauto.atlas"
    private val dark get() = if (atlas) 0xFF163A55.toInt() else 0xFF0E4A40.toInt()
    private val ink = 0xFF142F34.toInt()
    private val prefs by lazy { getSharedPreferences("demo", MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private val advance = Runnable { nextRound() }
    private lateinit var roundLabel: TextView
    private lateinit var stake: EditText
    private lateinit var list: LinearLayout
    private lateinit var scroll: LobbyScroll
    private var round = 1L
    private val roads = listOf(
        "PPBTPBBPTBPB", "PBBTPBPBBTBB", "TPTPPBPBPBPP", "PTBPBPPBBPBT",
        "BTPPBBTPBBBP", "PBPTBTBBTBBT", "BBPPTPTBPPPB", "PBPBBTPPBTTP",
        "TPBBPBPTBPTP", "BTPPPBBPBPPB", "BBTBPBPBPBPT", "BPBBPPBTPBTB",
        "BPBTBBBBPPPT", "TTBPTPBBPBTP", "PTBPPPPBTBBB", "TBTPBBTPPTBP"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = dark
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        round = prefs.getLong("round", 1)
        val layout = column().apply { isFocusableInTouchMode = true }
        val top = column().apply {
            setBackgroundColor(dark)
            setPadding(dp(18), dp(13), dp(18), dp(13))
        }
        val banner = row()
        banner.addView(text(getString(R.string.app_name), 22, Color.WHITE, true), weight())
        banner.addView(text(getString(R.string.simulation), 10, 0xFFBDEADE.toInt(), true))
        top.addView(banner)
        layout.addView(top)
        val settings = row().apply {
            setPadding(dp(17), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.WHITE)
        }
        roundLabel = text("", 14, ink, true)
        settings.addView(roundLabel, weight())
        settings.addView(text(getString(R.string.stake), 13, ink))
        stake = EditText(this).apply {
            id = R.id.stake
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("1")
            setTextColor(ink)
            textSize = 16f
            gravity = Gravity.CENTER
            setSelectAllOnFocus(true)
            filters = arrayOf(InputFilter.LengthFilter(5))
            contentDescription = getString(R.string.stake)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        settings.addView(stake, LinearLayout.LayoutParams(dp(72), dp(48)))
        settings.addView(Button(this).apply {
            id = R.id.advance
            text = getString(R.string.next)
            isAllCaps = false
            textSize = 13f
            setTextColor(dark)
            background = rounded(0xFFE4EEEB.toInt(), 10)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { nextRound() }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        layout.addView(settings)
        list = column().apply { setPadding(dp(12), 0, dp(12), dp(12)) }
        scroll = LobbyScroll(this).apply {
            id = R.id.lobby_scroll
            isSaveEnabled = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            addView(list, MATCH_PARENT, WRAP_CONTENT)
        }
        layout.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(layout)
        render()
    }

    override fun onResume() {
        super.onResume()
        main.postDelayed(advance, 45_000)
    }

    override fun onPause() {
        main.removeCallbacks(advance)
        super.onPause()
    }

    private fun nextRound() {
        main.removeCallbacks(advance)
        round++
        prefs.edit().clear().putLong("round", round).apply()
        render()
        scroll.scrollTo(0, 0)
        main.postDelayed(advance, 45_000)
    }

    private fun render() {
        roundLabel.text = getString(R.string.round, round)
        list.removeAllViews()
        for (index in roads.indices) {
            val number = String.format(Locale.US, "%02d", index + 1)
            val token = number + "-" + round
            val road = roads[((index + round - 1 + if (atlas) 0 else 1) % roads.size).toInt()]
            val card = column().apply {
                id = R.id.table
                contentDescription = "AA:" + token
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                setPadding(dp(14), dp(13), dp(14), dp(14))
                background = rounded(Color.WHITE, 14)
            }
            val header = row()
            header.addView(text(getString(R.string.table, number), 16, ink, true), weight())
            val receipt = text(prefs.getString(token, null) ?: getString(R.string.open), 13, 0xFF08664B.toInt(), true)
            receipt.id = R.id.status
            header.addView(receipt)
            card.addView(header)
            if (atlas) {
                val strip = text(road.toList().joinToString(" "), 16, dark, true)
                strip.typeface = Typeface.MONOSPACE
                strip.id = R.id.road
                strip.gravity = Gravity.CENTER
                card.addView(strip, LinearLayout.LayoutParams(MATCH_PARENT, dp(47)))
            } else {
                val beads = row().apply {
                    id = R.id.beads
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                for (mark in road) {
                    val bead = text(mark.toString(), 13, color(mark), true).apply {
                        gravity = Gravity.CENTER
                        background = rounded(pale(mark), 16)
                    }
                    beads.addView(bead, LinearLayout.LayoutParams(0, dp(24), 1f).apply {
                        setMargins(dp(1), 0, dp(1), 0)
                    })
                }
                card.addView(beads, LinearLayout.LayoutParams(MATCH_PARENT, dp(47)))
            }
            val controls = row()
            val sides = if (atlas) listOf("Player", "Tie", "Banker") else listOf("Banker", "Player", "Tie")
            val buttons = mutableListOf<Button>()
            fun lock() {
                buttons.forEach { it.isEnabled = false; it.alpha = .42f }
            }
            for (side in sides) {
                val button = Button(this).apply {
                    if (atlas) id = when (side) {
                        "Player" -> R.id.bet_player
                        "Banker" -> R.id.bet_banker
                        else -> R.id.bet_tie
                    }
                    text = side
                    isAllCaps = false
                    textSize = 14f
                    minWidth = 0
                    setTextColor(color(side.first()))
                    setPadding(0, 0, 0, 0)
                    background = rounded(pale(side.first()), 10)
                    setOnClickListener {
                        // The receiver is independently idempotent, including across activity recreation.
                        if (!isAttachedToWindow || token != number + "-" + round || prefs.contains(token)) return@setOnClickListener
                        val amount = stake.text.toString().toIntOrNull()
                        if (amount == null || amount !in 1..10_000) {
                            stake.error = getString(R.string.bad_amount)
                            return@setOnClickListener
                        }
                        val confirmation = getString(R.string.receipt, side, amount.toString())
                        prefs.edit().putString(token, confirmation).apply()
                        receipt.text = confirmation
                        lock()
                    }
                }
                buttons.add(button)
                controls.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                })
            }
            if (prefs.contains(token)) lock()
            card.addView(controls)
            list.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        }
    }

    private fun dp(px: Int) = (px * resources.displayMetrics.density).toInt()
    private fun weight() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun rounded(fill: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }
    private fun text(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun color(mark: Char) = Color.parseColor(when (mark) {
        'B' -> "#AD3140"
        'P' -> "#245BAF"
        else -> "#096750"
    })
    private fun pale(mark: Char) = Color.parseColor(when (mark) {
        'B' -> "#FCE6E7"
        'P' -> "#E4EDFF"
        else -> "#DEF5E9"
    })
}

/** Overlap adjacent pages so a table straddling the edge gets a fully visible turn. */
private class LobbyScroll(context: Context) : ScrollView(context) {
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val direction = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (!canScrollVertically(direction)) return false
        smoothScrollBy(0, direction * height / 2)
        return true
    }
}
