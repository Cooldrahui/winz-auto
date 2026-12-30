package dev.autoauto.controller

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors

/**
 * LIVE Sexy Baccarat engine.
 * The game is a WebView/Unity app — the accessibility tree shows only the
 * WebView, no road or buttons. So: screenshot -> ML Kit OCR -> parse the
 * bead plate -> tap calibrated coordinates (fractions of screen, saved per
 * phone in SharedPreferences "calib").
 */
object SexyBac {
    private const val TAG = "SexyBac"
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    data class Pt(val x: Float, val y: Float)
    data class Calib(
        val chips: Map<Int, Pt> = mapOf(1 to Pt(.12f, .88f), 10 to Pt(.30f, .88f),
            50 to Pt(.48f, .88f), 100 to Pt(.66f, .88f), 500 to Pt(.84f, .88f)),
        val banker: Pt = Pt(.50f, .62f),
        val player: Pt = Pt(.50f, .42f),
        val tableCard: Pt = Pt(.50f, .30f),
    )

    @Volatile var calib: Calib = Calib()
    @Volatile var ocrText: String = ""

    fun saveCalib(svc: AccessibilityService) {
        svc.getSharedPreferences("calib", 0).edit()
            .putString("json", GsonCalib.toJson(calib)).apply()
    }
    fun loadCalib(svc: AccessibilityService) {
        val json = svc.getSharedPreferences("calib", 0).getString("json", null)
        if (json != null) calib = runCatching { GsonCalib.fromJson(json) }.getOrDefault(Calib())
    }

    object GsonCalib {
        fun toJson(c: Calib): String {
            val b = StringBuilder("{")
            for ((amt, p) in c.chips) b.append("\"$amt\":[$p.x,$p.y],")
            b.append("\"banker\":[${c.banker.x},${c.banker.y}],")
            b.append("\"player\":[${c.player.x},${c.player.y}],")
            b.append("\"table\":[${c.tableCard.x},${c.tableCard.y}]}")
            return b.toString()
        }
        fun fromJson(j: String): Calib {
            fun pair(key: String): Pt {
                val m = Regex("\"$key\"\\s*:\\s*\\[([\\d.]+),\\s*([\\d.]+)\\]").find(j)
                return Pt(m?.groupValues?.get(1)?.toFloat() ?: .5f, m?.groupValues?.get(2)?.toFloat() ?: .5f)
            }
            val chips = mutableMapOf<Int, Pt>()
            for (amt in listOf(1, 10, 50, 100, 500)) chips[amt] = pair(amt.toString())
            return Calib(chips, pair("banker"), pair("player"), pair("table"))
        }
    }

    fun captureOcr(svc: AccessibilityService, onDone: (String) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) { onDone(""); return }
        svc.takeScreenshot(android.view.Display.DEFAULT_DISPLAY, io,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer,
                        android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
                    val bitmap = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    if (bitmap == null) { onDone(""); return }
                    recognizer.process(InputImage.fromBitmap(bitmap, 0))
                        .addOnSuccessListener { t -> ocrText = t.text; onDone(t.text) }
                        .addOnFailureListener { onDone("") }
                }
                override fun onFailure(errorCode: Int) { onDone("") }
            })
    }

    /** OCR text -> ordered B/P/T sequence from the bead plate. */
    fun parseRoad(text: String): String {
        val sb = StringBuilder()
        for (line in text.lines()) {
            val up = line.uppercase()
            if (up.contains("BANKER") || up.contains("PLAYER") || up.contains("PLACE") ||
                up.contains("NO MORE") || up.contains("TOTAL") || up.contains("SHUFFLING") ||
                up.contains("WIN") || up.contains("LOSS")) continue
            for (token in up.split(Regex("[^A-Z0-9]+"))) {
                if (token == "B" || token == "8") sb.append('B')
                else if (token == "P" || token == "9") sb.append('P')
                else if (token == "T" || token == "1") sb.append('T')
                else if (token.isNotEmpty() && token.all { it in "BPT" }) sb.append(token)
            }
        }
        return sb.toString()
    }

    fun tap(svc: AccessibilityService, p: Pt, duration: Long = 80) {
        val dm = svc.resources.displayMetrics
        val path = Path().apply {
            moveTo(p.x * dm.widthPixels, p.y * dm.heightPixels)
            lineTo(p.x * dm.widthPixels, p.y * dm.heightPixels)
        }
        svc.dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build(), null, null)
    }
    fun swipeUp(svc: AccessibilityService) {
        val dm = svc.resources.displayMetrics
        val path = Path().apply {
            moveTo(dm.widthPixels / 2f, dm.heightPixels * .75f)
            lineTo(dm.widthPixels / 2f, dm.heightPixels * .25f)
        }
        svc.dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 250)).build(), null, null)
    }
    fun wait(ms: Long, block: () -> Unit) = main.postDelayed(block, ms)

    /** Wait for "Place your bets" OCR, then chip -> side, confirm via OCR. */
    fun placeBet(svc: AccessibilityService, side: Side, amount: Int,
                 onResult: (Boolean) -> Unit, attempt: Int = 1) {
        val deadline = System.currentTimeMillis() + 15_000
        fun poll() {
            captureOcr(svc) { text ->
                val up = text.uppercase()
                when {
                    up.contains("PLACE YOUR BETS") || up.contains("BETTING OPEN") ->
                        doBet(svc, side, amount, attempt, onResult)
                    up.contains("NO MORE BETS") || up.contains("SHUFFLING") -> wait(300) { poll() }
                    System.currentTimeMillis() < deadline -> wait(300) { poll() }
                    else -> onResult(false)
                }
            }
        }
        poll()
    }

    private fun doBet(svc: AccessibilityService, side: Side, amount: Int,
                      attempt: Int, onResult: (Boolean) -> Unit) {
        val chip = calib.chips.entries.maxByOrNull { it.key }!!.value
            .let { calib.chips.entries.filter { it.key <= amount }.maxByOrNull { it.key }?.value ?: it }
        tap(svc, chip)
        wait(400) {
            tap(svc, if (side == Side.BANKER) calib.banker else calib.player)
            wait(700) {
                captureOcr(svc) { text ->
                    val ok = text.uppercase().contains("TOTAL") || Regex("\\d").containsMatchIn(text)
                    if (!ok && attempt < 3) doBet(svc, side, amount, attempt + 1, onResult)
                    else onResult(ok)
                }
            }
        }
    }

    fun enterTable(svc: AccessibilityService, onEntered: () -> Unit) {
        tap(svc, calib.tableCard)
        wait(2000, onEntered)
    }
}