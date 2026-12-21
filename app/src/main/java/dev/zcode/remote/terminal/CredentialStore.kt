package dev.zcode.remote.terminal

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

class CredentialStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun save(credentials: TerminalCredentials): Boolean {
        val payload = runCatching {
            val raw = JSONObject()
                .put("zcodeJwtToken", credentials.jwt)
                .toString()
            BrowserSessionParser.parse(
                rawSessionJson = raw,
                endpointOrigin = credentials.endpointOrigin,
                deviceSid = credentials.deviceSid,
                deviceMid = credentials.deviceMid,
            )
        }.getOrNull() ?: return false

        return runCatching {
            val plaintext = JSONObject()
                .put("zcodeJwtToken", payload.jwt)
                .put("endpointOrigin", payload.endpointOrigin)
                .put("deviceSid", payload.deviceSid)
                .put("deviceMid", payload.deviceMid ?: JSONObject.NULL)
                .toString()
                .toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, loadOrCreateKey())
            val encrypted = cipher.doFinal(plaintext)
            val encodedIv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val encodedCiphertext = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            preferences.edit()
                .putInt(KEY_VERSION, CURRENT_VERSION)
                .putString(KEY_IV, encodedIv)
                .putString(KEY_CIPHERTEXT, encodedCiphertext)
                .commit()
        }.onFailure { error ->
            Log.w(TAG, "credential save failed: ${error.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    @Synchronized
    fun load(): TerminalCredentials? {
        return runCatching {
            if (preferences.getInt(KEY_VERSION, 0) != CURRENT_VERSION) {
                return null
            }
            val encodedIv = preferences.getString(KEY_IV, null) ?: return null
            val encodedCiphertext = preferences.getString(KEY_CIPHERTEXT, null) ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                loadExistingKey() ?: return null,
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, Base64.decode(encodedIv, Base64.NO_WRAP)),
            )
            val plaintext = cipher.doFinal(Base64.decode(encodedCiphertext, Base64.NO_WRAP))
            val json = JSONObject(String(plaintext, Charsets.UTF_8))
            BrowserSessionParser.parse(
                rawSessionJson = JSONObject()
                    .put("zcodeJwtToken", json.optString("zcodeJwtToken"))
                    .toString(),
                endpointOrigin = json.optString("endpointOrigin"),
                deviceSid = json.optString("deviceSid"),
                deviceMid = (json.opt("deviceMid") as? String)?.takeIf { it.isNotEmpty() },
            )
        }.onFailure { error ->
            Log.w(TAG, "credential load failed: ${error.javaClass.simpleName}")
        }.getOrNull()
    }

    @Synchronized
    fun clear() {
        runCatching {
            preferences.edit().clear().commit()
        }
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        }.onFailure { error ->
            Log.w(TAG, "credential clear failed: ${error.javaClass.simpleName}")
        }
    }

    private fun loadOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) {
            return existing
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .build(),
        )
        return generator.generateKey()
    }

    private fun loadExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
        keyStore.load(null)
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private companion object {
        const val TAG = "ZcodeCredentialStore"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val PREFS_NAME = "zcode_terminal_credentials"
        const val KEY_ALIAS = "zcode_terminal_credentials_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_LENGTH_BITS = 128
        const val KEY_SIZE_BITS = 256
        const val CURRENT_VERSION = 1
        const val KEY_VERSION = "version"
        const val KEY_IV = "iv"
        const val KEY_CIPHERTEXT = "ciphertext"
    }
}
