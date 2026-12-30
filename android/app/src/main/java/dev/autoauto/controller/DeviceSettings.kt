package dev.autoauto.controller

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class Role { SCOUT, EXECUTOR }
data class Profile(val url: String, val name: String, val token: String, val id: String,
                   val pairCode: String = "PAIR-1", val role: Role = Role.SCOUT)

/** One worker serializes the Keystore and preference operations outside the UI loop. */
object DeviceSettings {
    const val PROFILE = "profile"
    private const val ALIAS = "auto-auto-device"
    val worker = Executors.newSingleThreadExecutor()
    fun prefs(context: Context) = context.getSharedPreferences("controller", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun save(context: Context, url: String, name: String, token: String,
             pairCode: String = "PAIR-1", role: Role = Role.SCOUT) {
        val prefs = prefs(context)
        val id = prefs.getString("id", null) ?: UUID.randomUUID().toString()
        val payload = JSONObject().put("url", url).put("name", name).put("token", token).put("id", id)
            .put("pairCode", pairCode).put("role", role.name)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(payload.toString().toByteArray())
        check(cipher.iv.size == 12)
        val wire = Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
        check(prefs.edit().putString("id", id).putString("url", url).putString("name", name)
            .putString(PROFILE, wire).commit())
    }

    fun read(context: Context): Profile? {
        val stored = prefs(context).getString(PROFILE, null) ?: return null
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        val decoded = JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        val url = decoded.getString("url")
        require(validOrigin(url))
        return Profile(url, decoded.getString("name"), decoded.getString("token"), decoded.getString("id"),
            decoded.optString("pairCode", "PAIR-1"),
            runCatching { Role.valueOf(decoded.optString("role", "SCOUT")) }.getOrDefault(Role.SCOUT))
    }
}

/** The activity observes only while resumed. The bound service outlives the activity. */
object ServiceStatus {
    var observer: (() -> Unit)? = null
    var bound = false
    var text = "Enter your device key to connect."
        set(value) {
            field = value
            observer?.invoke()
        }
}
