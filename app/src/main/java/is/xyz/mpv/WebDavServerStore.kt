package `is`.xyz.mpv

import android.content.Context
import android.preference.PreferenceManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persistent list of WebDAV servers.
 *
 * Passwords are encrypted with an AES-GCM key that is kept in the Android Keystore, so the
 * SharedPreferences file only ever contains ciphertext. The key cannot be exported, and the
 * stored passwords are lost if the app data (and therefore the Keystore entry) is removed.
 */
class WebDavServerStore(context: Context) {
    data class Server(
        val id: String,
        val name: String,
        val url: String,
        val username: String,
        val allowSelfSigned: Boolean,
        val isDefault: Boolean,
    )

    data class Credentials(val server: Server, val password: String)

    private val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    private val lock = Any()

    /** Saved servers, with the default server first. */
    fun servers(): List<Server> = synchronized(lock) {
        readAll()
            .sortedWith(compareByDescending<Server> { it.isDefault }.thenBy { it.name.lowercase() })
    }

    /** Decrypt the password for [id], or return null when the Keystore entry is unusable. */
    fun credentials(id: String): Credentials? = synchronized(lock) {
        val entries = readRaw()
        var raw: JSONObject? = null
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            if (entry.optString("id") == id) {
                raw = entry
                break
            }
        }
        val entry = raw ?: return null
        val password = PasswordCipher.decrypt(entry.optString("pass")) ?: return null
        Credentials(serverFrom(entry), password)
    }

    /**
     * Insert or update a server. If [makeDefault] is true, or this is the first saved server,
     * the entry becomes the default. Editing an existing default keeps that flag.
     */
    fun save(
        id: String?,
        name: String,
        url: String,
        username: String,
        password: String,
        allowSelfSigned: Boolean,
        makeDefault: Boolean,
    ): Server = synchronized(lock) {
        val entries = readRaw()
        var existingIndex = -1
        if (id != null) {
            for (i in 0 until entries.length()) {
                if (entries.getJSONObject(i).optString("id") == id) {
                    existingIndex = i
                    break
                }
            }
        }
        val existing = if (existingIndex >= 0) entries.getJSONObject(existingIndex) else null

        var hasDefault = false
        for (i in 0 until entries.length()) {
            if (entries.getJSONObject(i).optBoolean("default")) {
                hasDefault = true
                break
            }
        }

        val newId = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        // For existing servers the checkbox is authoritative, so it is possible to move the
        // default marker to another entry. New servers become default only if requested or if
        // this is the first entry.
        val isDefault = if (existing == null)
            makeDefault || !hasDefault
        else
            makeDefault

        val entry = JSONObject()
            .put("id", newId)
            .put("name", name.ifBlank { defaultName(url) })
            .put("url", url)
            .put("user", username)
            .put("pass", PasswordCipher.encrypt(password))
            .put("selfSigned", allowSelfSigned)
            .put("default", isDefault)

        if (isDefault) {
            for (i in 0 until entries.length())
                entries.getJSONObject(i).put("default", false)
        }

        if (existingIndex >= 0)
            entries.put(existingIndex, entry)
        else
            entries.put(entry)

        // Keep exactly one default when at least one server is saved. If the edited server was
        // just unset, prefer another server rather than silently re-selecting it.
        var anyDefault = false
        for (i in 0 until entries.length()) {
            if (entries.getJSONObject(i).optBoolean("default")) {
                anyDefault = true
                break
            }
        }
        if (!anyDefault && entries.length() > 0) {
            var chosen = false
            for (i in 0 until entries.length()) {
                val candidate = entries.getJSONObject(i)
                if (candidate.optString("id") != newId) {
                    candidate.put("default", true)
                    chosen = true
                    break
                }
            }
            if (!chosen)
                entries.getJSONObject(0).put("default", true)
        }

        writeAll(entries)
        serverFrom(entry)
    }

    fun setDefault(id: String) = synchronized(lock) {
        val entries = readRaw()
        var found = false
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val selected = entry.optString("id") == id
            entry.put("default", selected)
            if (selected)
                found = true
        }
        if (found)
            writeAll(entries)
    }

    fun delete(id: String) = synchronized(lock) {
        val entries = readRaw()
        val remaining = JSONArray()
        var removedDefault = false
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            if (entry.optString("id") == id) {
                removedDefault = removedDefault || entry.optBoolean("default")
            } else {
                remaining.put(entry)
            }
        }
        if (remaining.length() == entries.length())
            return@synchronized
        if (removedDefault && remaining.length() > 0 &&
            (0 until remaining.length()).none { remaining.getJSONObject(it).optBoolean("default") }
        ) {
            remaining.getJSONObject(0).put("default", true)
        }
        writeAll(remaining)
    }

    private fun readAll(): List<Server> {
        val entries = readRaw()
        val result = ArrayList<Server>(entries.length())
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            if (entry.optString("url").isBlank())
                continue
            result += serverFrom(entry)
        }
        return result
    }

    private fun readRaw(): JSONArray {
        val text = prefs.getString(KEY_SERVERS, null) ?: return JSONArray()
        return try {
            JSONArray(text)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring corrupt WebDAV server list", e)
            JSONArray()
        }
    }

    private fun writeAll(entries: JSONArray) {
        prefs.edit().putString(KEY_SERVERS, entries.toString()).apply()
    }

    private fun serverFrom(entry: JSONObject): Server {
        val url = entry.optString("url")
        return Server(
            id = entry.optString("id"),
            name = entry.optString("name").ifBlank { defaultName(url) },
            url = url,
            username = entry.optString("user"),
            allowSelfSigned = entry.optBoolean("selfSigned"),
            isDefault = entry.optBoolean("default"),
        )
    }

    private fun defaultName(url: String): String {
        val host = try {
            java.net.URI(url).host
        } catch (e: Exception) {
            null
        }
        return host?.takeIf { it.isNotBlank() } ?: url
    }

    private object PasswordCipher {
        private const val KEY_ALIAS = "mpv_webdav_password"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        fun encrypt(value: String): String {
            if (value.isEmpty())
                return ""
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            return Base64.encodeToString(combined, Base64.NO_WRAP)
        }

        /** Returns null if the encrypted value cannot be decrypted with the current key. */
        fun decrypt(value: String): String? {
            if (value.isEmpty())
                return ""
            return try {
                val combined = Base64.decode(value, Base64.NO_WRAP)
                if (combined.size <= IV_BYTES)
                    return null
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key(),
                    GCMParameterSpec(TAG_BITS, combined, 0, IV_BYTES)
                )
                String(
                    cipher.doFinal(combined, IV_BYTES, combined.size - IV_BYTES),
                    Charsets.UTF_8
                )
            } catch (e: Exception) {
                Log.w(TAG, "Could not decrypt saved WebDAV password", e)
                null
            }
        }

        private fun key(): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)
                ?.let { return it.secretKey }

            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                "AndroidKeyStore"
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return generator.generateKey()
        }
    }

    companion object {
        private const val TAG = "mpv"
        private const val KEY_SERVERS = "webdav_servers_v1"
    }
}
