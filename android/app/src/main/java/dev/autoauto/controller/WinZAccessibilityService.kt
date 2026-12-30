package dev.autoauto.controller

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import io.socket.client.IO
import io.socket.client.Socket
import org.json.JSONObject
import java.net.URI

/** System-bound controller for the two same-signed offline lobby APKs. */
class WinZAccessibilityService : AccessibilityService(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val main = Handler(Looper.getMainLooper())
    private val gate = RunGate()
    private val executor = BetExecutor()
    private var client: Socket? = null
    private var generation = 0
    private var scheduled = false
    private var forward = true
    private var venue: Venue? = null
    private var phase = "stopped"
    private val scan = Runnable {
        scheduled = false
        tick()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        SexyBac.loadCalib(this)
        ServiceStatus.bound = true
        DeviceSettings.prefs(this).registerOnSharedPreferenceChangeListener(this)
        reload()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        if (key == DeviceSettings.PROFILE || key == null) reload()
    }

    private fun reload() {
        releaseClient()
        if (!DeviceSettings.prefs(this).contains(DeviceSettings.PROFILE)) {
            ServiceStatus.text = "Enter your device key to connect."
            return
        }
        ServiceStatus.text = "Connecting to controller…"
        val expected = generation
        val app = applicationContext
        DeviceSettings.worker.execute {
            val profile = runCatching { DeviceSettings.read(app) }.getOrNull()
            main.post {
                if (expected != generation || !ServiceStatus.bound) return@post
                if (profile == null) {
                    ServiceStatus.text = "Unable to read the saved key. Enter the device key again."
                    return@post
                }
                runCatching { connect(profile) }.onFailure {
                    releaseClient()
                    ServiceStatus.text = "Connection setup failed. Check the server URL."
                }
            }
        }
    }

    private fun connect(profile: Profile) {
        val options = IO.Options.builder()
            .setTransports(arrayOf("websocket"))
            .setAuth(mapOf("token" to profile.token, "deviceId" to profile.id, "name" to profile.name,
                "pairCode" to profile.pairCode, "role" to profile.role.name))
            .setForceNew(true)
            .setReconnection(true)
            .setReconnectionDelay(1_000)
            .setReconnectionDelayMax(8_000)
            .setTimeout(8_000)
            .build()
        val socket = IO.socket(URI.create(profile.url + "/devices"), options)
        client = socket
        // All state and UI changes are serialized on the main looper. Callbacks
        // from a previous profile must not restart a disconnected controller.
        fun on(event: String, receive: (Any?) -> Unit) {
            socket.on(event) { args ->
                val value = args.firstOrNull()
                main.post {
                    if (client === socket) receive(value)
                }
            }
        }
        on(Socket.EVENT_CONNECT) {
            disarm()
            ServiceStatus.text = "Online · waiting for settings"
        }
        on(Socket.EVENT_DISCONNECT) {
            disarm()
            ServiceStatus.text = if (it == "io server disconnect") "Disconnected by server. Reconnect to continue."
                else "Offline · reconnecting"
        }
        on(Socket.EVENT_CONNECT_ERROR) {
            disarm()
            ServiceStatus.text = if (it.toString().contains("Unauthorized", ignoreCase = true))
                "Key rejected. Enter the device key again." else "Offline · check URL and device key"
        }
        for (event in listOf("state:sync", "global:start", "global:stop", "patterns:update")) {
            on(event) { value ->
                if (socket.connected()) accept(event, value)
            }
        }


        on("pair:strike") { value ->
            if (socket.connected() && profile.role == Role.EXECUTOR) {
                pendingStrike = runCatching { (value as? JSONObject)?.let { PairStrike.parse(it) } }.getOrNull()
            }
        }
        socket.connect()
    }

    private var pendingStrike: PairStrike? = null

    private fun accept(event: String, value: Any?) {
        try {
            val state = Control.parse(value as JSONObject)
            require(event != "global:stop" || !state.running)
            require(event != "global:start" || state.running)
            val changed = gate.current != state
            if (!gate.accept(state, SystemClock.elapsedRealtime())) return
            if (changed || !state.running) {
                cancelScan()
                phase = if (state.running) "waiting" else "stopped"
                venue = null
            }
            if (state.running) schedule(0)
            status(force = true)
        } catch (_: Exception) {
            disarm()
            ServiceStatus.text = "Paused · invalid controller settings"
            Log.w(TAG, "Rejected invalid control snapshot")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (Venue.fromPackage(event?.packageName?.toString()) != null && phase == "waiting") schedule(80)
    }

    private fun schedule(delay: Long) {
        if (scheduled || gate.active(SystemClock.elapsedRealtime()) == null) return
        scheduled = true
        main.postDelayed(scan, delay)
    }

    private fun cancelScan() {
        main.removeCallbacks(scan)
        scheduled = false
        executor.cancel()
    }

    private fun disarm() {
        cancelScan()
        gate.disconnect()
        phase = "stopped"
        venue = null
    }

    private fun tick() {
        val control = gate.active(SystemClock.elapsedRealtime())
        if (control == null || client?.connected() != true) {
            cancelScan()
            status("paused", null)
            return
        }
        val delay = try {
            if (!getSystemService(PowerManager::class.java).isInteractive ||
                getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                waiting("paused")
            } else inspect(control)
        } catch (error: Exception) {
            // A stale node or a disappearing window must not terminate the service.
            Log.w(TAG, "Lobby window changed (" + error.javaClass.simpleName + ")")
            waiting("error")
        }
        schedule(delay)
    }

    private fun waiting(state: String = "waiting"): Long {
        executor.cancel()
        status(state, null)
        return 800L
    }

    @Suppress("DEPRECATION")
    private fun inspect(control: Control): Long {
        val root = rootInActiveWindow ?: return waiting()
        val target = Venue.fromPackage(root.packageName?.toString())
        if (target == null) {
            // LIVE: any other foreground app (Sexy Baccarat WebView) -> OCR + coordinate taps
            return liveTick(control)
        }
        if (false ||
            packageManager.checkSignatures(packageName, target.appId) != PackageManager.SIGNATURE_MATCH) {
            if (Build.VERSION.SDK_INT < 33) root.recycle()
            return waiting()
        }
        return LobbyFrame(root, target).use { frame ->
            val tables = frame.read() ?: return waiting()
            if (venue != target) {
                executor.cancel()
                forward = true
            }
            status("scanning", target)
            val now = SystemClock.elapsedRealtime()
            if (gate.active(now) != control || client?.connected() != true) return waiting("paused")
            when (val action = executor.next(control, tables, frame.stake, now)) {
                Action.Wait -> 150L
                Action.SetStake -> if (frame.setStake(control.betSize)) 200L else 750L
                Action.Scroll -> {
                    if (!frame.scroll(forward)) {
                        forward = !forward
                        frame.scroll(forward)
                    }
                    620L
                }
                is Action.Click -> {
                    // A successful dispatch is not proof of acceptance. On the
                    // next pass BetExecutor checks a receipt before any retry.
                    val sent = runCatching { frame.click(action.ticket) }.getOrDefault(false)
                    if (sent) 220L else 520L
                }
                is Action.Report -> {
                    report(action.ticket, action.confirmed)
                    160L
                }
            }
        }
    }

    /** LIVE Sexy Baccarat: role-split — SCOUT strikes, EXECUTOR waits for pair:strike. */
    private fun liveTick(control: Control): Long {
        val profile = DeviceSettings.read(this) ?: return 700L
        return if (profile.role == Role.SCOUT) scoutTick(control) else executorTick(control)
    }

    /** SCOUT: OCR the road; on match, emit device:strike with the table id. */
    private fun scoutTick(control: Control): Long {
        if (executorLivePending) return 300L
        status("scanning", null)
        SexyBac.captureOcr(this) { text ->
            if (!control.running || gate.active(SystemClock.elapsedRealtime()) == null) return@captureOcr
            val road = SexyBac.parseRoad(text)
            if (road == lastStruckRoad) return@captureOcr // same hand already struck
            val match = control.match(road) ?: run { if (text.isBlank()) SexyBac.swipeUp(this); return@captureOcr }
            lastStruckRoad = road
            executorLivePending = true
            val tableId = runCatching {
                Regex("(?i)(?:table|T)\\s*[-#]?\\s*([A-Za-z0-9_-]{2,16})").find(text)?.groupValues?.get(1)
            }.getOrNull() ?: "live-" + (System.currentTimeMillis() / 1000)
            client?.emit("device:strike", JSONObject()
                .put("revision", control.revision)
                .put("tableId", tableId)
                .put("sequence", match.sequence)
                .put("bet", match.bet.name)
                .put("betSize", control.betSize))
            SexyBac.wait(300) { executorLivePending = false }
        }
        return 700L
    }

    /** EXECUTOR: idle until pair:strike arrives, then enter the same table and bet. */
    private fun executorTick(control: Control): Long {
        val strike = pendingStrike ?: return 700L
        if (executorLivePending) return 300L
        pendingStrike = null
        executorLivePending = true
        SexyBac.enterTable(this) {
            SexyBac.placeBet(this, strike.bet, strike.betSize, { confirmed ->
                executorLivePending = false
                client?.emit("device:bet", JSONObject()
                    .put("revision", control.revision)
                    .put("round", strike.tableId)
                    .put("venue", "SexyBac")
                    .put("sequence", strike.sequence)
                    .put("bet", strike.bet.name)
                    .put("betSize", strike.betSize)
                    .put("result", if (confirmed) "confirmed" else "failed"))
            })
        }
        return 700L
    }
    private var executorLivePending = false
    private var lastStruckRoad: String? = null

    private fun report(ticket: Ticket, confirmed: Boolean) {
        val result = if (confirmed) "confirmed" else "failed"
        if (!confirmed) Log.w(TAG, "Bet unconfirmed after retry at " + ticket.table.key)
        client?.emit("device:bet", JSONObject()
            .put("revision", ticket.revision)
            .put("round", ticket.table.round)
            .put("venue", ticket.table.venue.name)
            .put("sequence", ticket.pattern.sequence)
            .put("bet", ticket.pattern.bet.name)
            .put("betSize", ticket.amount)
            .put("result", result))
    }

    private fun status(next: String = phase, target: Venue? = venue, force: Boolean = false) {
        val control = gate.current ?: return
        if (!force && next == phase && target == venue) return
        venue = target
        phase = next
        ServiceStatus.text = "Online · " + when (next) {
            "stopped" -> "stopped"
            "waiting" -> "open Atlas or Reef"
            "scanning" -> "scanning " + (target?.name ?: "Sexy Baccarat")
            "paused" -> "paused"
            else -> "retrying lobby scan"
        } + " · v" + control.revision
        if (client?.connected() == true) {
            client?.emit("device:status", JSONObject()
                .put("revision", control.revision).put("phase", phase).put("venue", venue?.name))
        }
    }

    private fun releaseClient() {
        generation++
        disarm()
        val previous = client
        client = null
        previous?.off()
        previous?.disconnect()
    }

    override fun onInterrupt() {
        disarm()
        ServiceStatus.text = "Interrupted · waiting for fresh settings"
    }

    private fun shutdown() {
        DeviceSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
        ServiceStatus.bound = false
        releaseClient()
        ServiceStatus.text = "Accessibility service disabled."
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    companion object {
        const val TAG = "AutoAuto"
        private var instance: WinZAccessibilityService? = null
        fun forceRescan() { instance?.let { it.executor.cancel(); it.schedule(50) } }
        fun toggleRunning() {
            instance?.let {
                val on = !(it.gate.current?.running == true)
                it.gate.setRunning(on, SystemClock.elapsedRealtime())
            }
        }
    }
}
