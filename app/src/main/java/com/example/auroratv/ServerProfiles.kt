package com.example.auroratv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Persistent Emby profiles. Passwords are intentionally absent; only the session token is stored encrypted. */
class ServerProfiles(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val legacyPrefs = appContext.getSharedPreferences("aurora", Context.MODE_PRIVATE)
    private val lock = STORAGE_LOCK

    fun all(): List<Profile> = synchronized(lock) { readProfiles() }

    fun save(profile: Profile): Profile = synchronized(lock) {
        val normalized = profile.copy(
            url = validateServerUrl(profile.url),
            username = profile.username.trim(),
            name = profile.name.trim().ifBlank { profile.username.trim() }
        ).also { require(it.username.length in 1..MAX_USERNAME_LENGTH) { "用户名长度无效" } }
        val current = readProfiles().toMutableList()
        val duplicate = current.indexOfFirst { it.url.equals(normalized.url, true) && it.username == normalized.username }
        val saved = if (duplicate >= 0) normalized.copy(id = current[duplicate].id)
        else normalized.copy(id = normalized.id.ifBlank { randomId() })
        if (duplicate >= 0) current[duplicate] = saved else current.add(saved)
        writeProfiles(current)
        if (prefs.getString(KEY_SELECTED_ID, null).isNullOrBlank()) prefs.edit().putString(KEY_SELECTED_ID, saved.id).apply()
        saved
    }

    fun select(id: String) = synchronized(lock) {
        require(readProfiles().any { it.id == id }) { "Profile 不存在" }
        prefs.edit().putString(KEY_SELECTED_ID, id).apply()
    }

    fun selected(): Profile? = synchronized(lock) {
        val profiles = readProfiles()
        val id = prefs.getString(KEY_SELECTED_ID, null)
        profiles.firstOrNull { it.id == id }
    }

    fun delete(id: String) = synchronized(lock) {
        val remaining = readProfiles().filterNot { it.id == id }
        writeProfiles(remaining)
        if (prefs.getString(KEY_SELECTED_ID, null) == id) {
            prefs.edit().remove(KEY_SELECTED_ID).apply()
            remaining.firstOrNull()?.let { prefs.edit().putString(KEY_SELECTED_ID, it.id).apply() }
        }
    }

    fun clearAuthentication(id: String) = synchronized(lock) {
        val updated = readProfiles().map { if (it.id == id) it.copy(token = "", userId = "") else it }
        writeProfiles(updated)
    }

    private fun readProfiles(): List<Profile> {
        val raw = prefs.getString(KEY_PROFILES, null) ?: return migrateLegacy()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val encrypted = item.optString("token", "")
                    val token = decrypt(encrypted)
                    val url = item.optString("url", "")
                    val username = item.optString("username", "")
                    if (url.isBlank() || username.isBlank()) continue
                    add(Profile(
                        id = item.optString("id", randomId()),
                        name = item.optString("name", username),
                        url = url,
                        username = username,
                        token = token,
                        userId = item.optString("userId", "")
                    ))
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun migrateLegacy(): List<Profile> {
        val url = legacyPrefs.getString("server", null)?.trim().orEmpty()
        val token = legacyPrefs.getString("token", null).orEmpty()
        val username = legacyPrefs.getString("userName", null)?.trim().orEmpty()
        if (url.isBlank() || username.isBlank()) return emptyList()
        val profile = try {
            Profile(randomId(), username, validateServerUrl(url), username, token, legacyPrefs.getString("userId", "") ?: "")
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        writeProfiles(listOf(profile))
        prefs.edit().putString(KEY_SELECTED_ID, profile.id).apply()
        legacyPrefs.edit()
            .remove("server")
            .remove("token")
            .remove("userName")
            .remove("userId")
            .apply()
        return listOf(profile)
    }

    private fun writeProfiles(profiles: List<Profile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(JSONObject()
                .put("id", profile.id)
                .put("name", profile.name)
                .put("url", profile.url)
                .put("username", profile.username)
                .put("token", encrypt(profile.token))
                .put("userId", profile.userId))
        }
        prefs.edit().putString(KEY_PROFILES, array.toString()).apply()
    }

    private fun encrypt(value: String): String {
        if (value.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        check(iv.size == GCM_IV_BYTES) { "Keystore 返回了无效的 GCM IV" }
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        if (value.isEmpty()) return ""
        return try {
            val bytes = Base64.decode(value, Base64.NO_WRAP)
            require(bytes.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, bytes.copyOfRange(0, GCM_IV_BYTES)))
            String(cipher.doFinal(bytes.copyOfRange(GCM_IV_BYTES, bytes.size)), Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false)
                .build())
        }.generateKey()
    }

    private fun randomId(): String = java.util.UUID.randomUUID().toString()

    companion object {
        private val STORAGE_LOCK = Any()
        private const val PREFS_NAME = "emby_server_profiles"
        private const val KEY_PROFILES = "profiles"
        private const val KEY_SELECTED_ID = "selected_id"
        private const val KEY_ALIAS = "auroratv_emby_profile_token"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val MAX_USERNAME_LENGTH = 128

        @JvmStatic
        fun validateServerUrl(raw: String): String {
            val value = raw.trim().trimEnd('/')
            require(value.length in 1..2048) { "服务器 URL 长度无效" }
            val uri = try { URI(value) } catch (_: Throwable) { throw IllegalArgumentException("服务器 URL 无效") }
            require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) { "服务器 URL 必须使用 HTTP 或 HTTPS" }
            require(uri.userInfo.isNullOrBlank()) { "服务器 URL 不得包含用户名或密码" }
            require(!uri.host.isNullOrBlank() && uri.rawQuery == null && uri.rawFragment == null) { "服务器 URL 无效" }
            require(uri.host.indexOf(':') < 0) { "服务器 URL 必须使用主机名或 IPv4 地址" }
            return value
        }
    }
}

data class Profile(
    val id: String,
    val name: String,
    val url: String,
    val username: String,
    val token: String = "",
    val userId: String = ""
)
