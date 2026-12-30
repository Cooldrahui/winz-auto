package dev.autoauto.controller

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var server: EditText
    private lateinit var name: EditText
    private lateinit var token: EditText
    private lateinit var connect: Button
    private lateinit var disconnect: Button
    private lateinit var pair: EditText
    private lateinit var role: Spinner

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val prefs = DeviceSettings.prefs(this)
        server = findViewById(R.id.server)
        name = findViewById(R.id.name)
        token = findViewById(R.id.key)
        pair = findViewById(R.id.pair)
        role = findViewById(R.id.role)
        role.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("SCOUT", "EXECUTOR"))
        connect = findViewById(R.id.connect)
        disconnect = findViewById(R.id.disconnect)
        val deviceName = Build.MODEL.replace(Regex("[^a-zA-Z0-9 ._-]"), "")
            .dropWhile { !it.isLetterOrDigit() }.take(40).ifBlank { "Demo phone" }
        server.setText(prefs.getString("url", "http://127.0.0.1:3000"))
        name.setText(prefs.getString("name", deviceName))
        connect.setOnClickListener { save() }
        disconnect.setOnClickListener {
            prefs.edit().remove(DeviceSettings.PROFILE).apply()
            token.text.clear()
            refresh()
        }
        findViewById<Button>(R.id.accessibility).setOnClickListener {
            openSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        }
        findViewById<Button>(R.id.battery).setOnClickListener {
            openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }
        findViewById<Button>(R.id.atlas).setOnClickListener { openVenue(Venue.Atlas) }
        findViewById<Button>(R.id.reef).setOnClickListener { openVenue(Venue.Reef) }
    }

    override fun onResume() {
        super.onResume()
        ServiceStatus.observer = ::refresh
        refresh()
        if (Build.VERSION.SDK_INT >= 23 &&
            !Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + packageName)))
        } else {
            startService(Intent(this, OverlayService::class.java))
        }
    }

    override fun onPause() {
        ServiceStatus.observer = null
        super.onPause()
    }

    private fun refresh() {
        val status = findViewById<TextView>(R.id.status)
        status.text = if (!ServiceStatus.bound) getString(R.string.accessibility_off) else ServiceStatus.text
        val exempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        findViewById<TextView>(R.id.battery_status).setText(
            if (exempt) R.string.battery_unrestricted else R.string.battery_normal
        )
        disconnect.isEnabled = connect.isEnabled && DeviceSettings.prefs(this).contains(DeviceSettings.PROFILE)
        disconnect.alpha = if (disconnect.isEnabled) 1f else .45f
    }

    private fun save() {
        val url = server.text.toString().trim().removeSuffix("/")
        val label = name.text.toString().trim()
        val secret = token.text.toString().trim()
        when {
            !validOrigin(url) -> server.error = getString(R.string.bad_url)
            !label.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9 ._-]{0,39}")) -> name.error = getString(R.string.bad_name)
            !secret.matches(Regex("[a-zA-Z0-9_-]{24,128}")) -> token.error = getString(R.string.bad_key)
            else -> {
                connect.isEnabled = false
                disconnect.isEnabled = false
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(token.windowToken, 0)
                currentFocus?.clearFocus()
                val app = applicationContext
                DeviceSettings.worker.execute {
                    val result = runCatching { DeviceSettings.save(app, url, label, secret, pair.text.toString().trim().ifBlank { "PAIR-1" }, Role.valueOf(role.selectedItem as String)) }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        connect.isEnabled = true
                        if (result.isSuccess) token.text.clear()
                        else toast(getString(R.string.keystore_failure))
                        refresh()
                    }
                }
            }
        }
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.missing_settings))
        }
    }

    private fun openVenue(venue: Venue) {
        val intent = packageManager.getLaunchIntentForPackage(venue.appId)
        if (intent == null || packageManager.checkSignatures(packageName, venue.appId) != PackageManager.SIGNATURE_MATCH) {
            toast(getString(R.string.missing_venue, venue.name))
            return
        }
        startActivity(intent)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
