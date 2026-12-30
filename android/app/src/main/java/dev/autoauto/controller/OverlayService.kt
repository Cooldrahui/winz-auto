package dev.autoauto.controller

import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Floating widget: drag anywhere, tap to expand, ON/OFF + Force Re-scan + Stats. */
class OverlayService : Service() {

    private var wm: WindowManager? = null
    private var root: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private lateinit var statusView: TextView
    private lateinit var roadView: TextView
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var poll: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (root == null) show()
        return START_STICKY
    }

    override fun onDestroy() {
        poll?.let { handler.removeCallbacks(it) }
        root?.let { runCatching { wm?.removeView(it) } }
        root = null
        super.onDestroy()
    }

    private fun show() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20; y = 200
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
            setBackgroundResource(android.R.color.holo_green_dark)
        }
        val header = TextView(this).apply {
            text = "🟢 WinZ BOT"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setPadding(0, 0, 0, 8)
        }
        statusView = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 13f
        }
        roadView = TextView(this).apply {
            setTextColor(0xFFFFFF88.toInt()); textSize = 12f
        }
        val btnOnOff = TextView(this).apply {
            text = "⏸ STOP"; setTextColor(0xFFFFFFFF.toInt()); textSize = 14f
            setPadding(0, 12, 0, 0)
            setOnClickListener { toggle() }
        }
        val btnRescan = TextView(this).apply {
            text = "↻ Force Re-scan"; setTextColor(0xFFFFFFFF.toInt()); textSize = 13f
            setPadding(0, 8, 0, 0)
            setOnClickListener {
                WinZAccessibilityService.forceRescan()
                Toast.makeText(this@OverlayService, "Re-scan requested", Toast.LENGTH_SHORT).show()
            }
        }
        val btnStats = TextView(this).apply {
            text = "📊 Stats"; setTextColor(0xFFFFFFFF.toInt()); textSize = 13f
            setPadding(0, 8, 0, 0)
            setOnClickListener {
                startActivity(Intent(this@OverlayService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        val btnHide = TextView(this).apply {
            text = "▸"; setTextColor(0xFFFFFFFF.toInt()); textSize = 18f
            setOnClickListener { setExpanded(false) }
        }
        container.addView(header)
        container.addView(statusView)
        container.addView(roadView)
        container.addView(btnOnOff)
        container.addView(btnRescan)
        container.addView(btnStats)

        // Collapsed bubble: tap to expand, drag anywhere.
        val bubble = TextView(this).apply {
            text = "🟢 WinZ"
            setTextColor(0xFFFFFFFF.toInt()); textSize = 15f
            setPadding(28, 14, 28, 14)
            setBackgroundResource(android.R.color.holo_green_dark)
            visibility = View.GONE
            setOnClickListener { setExpanded(true) }
        }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(container); addView(bubble)
        }

        // Drag handling on both views.
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        val drag = View.OnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params?.x ?: 0; startY = params?.y ?: 0
                    touchX = e.rawX; touchY = e.rawY; true
                }
                MotionEvent.ACTION_MOVE -> {
                    params?.x = startX + (e.rawX - touchX).toInt()
                    params?.y = startY + (e.rawY - touchY).toInt()
                    runCatching { wm?.updateViewLayout(root!!, params) }
                    true
                }
                else -> v.performClick()
            }
        }
        container.setOnTouchListener(drag)
        bubble.setOnTouchListener(drag)

        wm?.addView(root, params)
        setExpanded(false)
        startPolling()
    }

    private fun setExpanded(on: Boolean) {
        expanded = on
        (root as? LinearLayout)?.let { layout ->
            layout.getChildAt(0).visibility = if (on) View.VISIBLE else View.GONE
            layout.getChildAt(1).visibility = if (on) View.GONE else View.VISIBLE
        }
    }

    private fun toggle() {
        val now = SystemClock.elapsedRealtime()
        // Server-driven stop/start via the service's control gate:
        WinZAccessibilityService.toggleRunning()
        Toast.makeText(this, "Bot toggled", Toast.LENGTH_SHORT).show()
    }

    private fun startPolling() {
        poll = object : Runnable {
            override fun run() {
                statusView.text = ServiceStatus.text
                roadView.text = "Road: " + SexyBac.ocrText.take(60)
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(poll!!)
    }
}