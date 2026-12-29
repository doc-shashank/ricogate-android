package com.ricogate.mcp.storage

import android.content.Context
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.coroutines.flow.first
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

private val Context.ricogateVaultDataStore by preferencesDataStore(name = "ricogate_vault_prefs")

/**
 * Encrypts workspace bearer tokens, OAuth state, and BYO tunnel tokens at rest
 * using Android Keystore + Google Tink AES256_GCM AEAD.
 */
class KeyStoreVault(private val context: Context) {

    private val aead: Aead by lazy {
        AeadConfig.register()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(context.applicationContext, KEYSET_NAME, PREF_FILE_NAME)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle
        keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    fun encrypt(plaintext: String, associatedData: String = "ricogate"): String {
        val ct = aead.encrypt(
            plaintext.toByteArray(StandardCharsets.UTF_8),
            associatedData.toByteArray(StandardCharsets.UTF_8)
        )
        return Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    fun decrypt(ciphertextBase64: String, associatedData: String = "ricogate"): String? = try {
        val raw = Base64.decode(ciphertextBase64, Base64.NO_WRAP)
        val pt = aead.decrypt(raw, associatedData.toByteArray(StandardCharsets.UTF_8))
        String(pt, StandardCharsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    suspend fun putSecret(key: String, value: String) {
        val enc = encrypt(value, associatedData = key)
        context.ricogateVaultDataStore.edit { prefs ->
            prefs[stringPreferencesKey(key)] = enc
        }
    }

    suspend fun getSecret(key: String): String? {
        val enc = context.ricogateVaultDataStore.data.first()[stringPreferencesKey(key)] ?: return null
        return decrypt(enc, associatedData = key)
    }

    suspend fun getOrCreateWorkspaceToken(workspaceId: String = "default"): String {
        val key = "ws_token_$workspaceId"
        val existing = getSecret(key)
        if (!existing.isNullOrBlank()) return existing
        val generated = generateSecureToken()
        putSecret(key, generated)
        return generated
    }

    suspend fun rotateWorkspaceToken(workspaceId: String = "default"): String {
        val key = "ws_token_$workspaceId"
        val generated = generateSecureToken()
        putSecret(key, generated)
        return generated
    }

    suspend fun putCloudflareNamedToken(token: String) {
        putSecret(KEY_CLOUDFLARE_NAMED_TOKEN, token)
    }

    suspend fun getCloudflareNamedToken(): String =
        getSecret(KEY_CLOUDFLARE_NAMED_TOKEN).orEmpty()

    suspend fun putOAuthState(serialized: String) {
        putSecret(KEY_OAUTH_STATE, serialized)
    }

    suspend fun getOAuthState(): String? =
        getSecret(KEY_OAUTH_STATE)

    companion object {
        private const val KEYSET_NAME = "ricogate_aead_keyset"
        private const val PREF_FILE_NAME = "ricogate_tink_keyset_prefs"
        private const val MASTER_KEY_URI = "android-keystore://ricogate_master_key"
        private const val KEY_CLOUDFLARE_NAMED_TOKEN = "cloudflare_named_token"
        private const val KEY_OAUTH_STATE = "oauth_manager_state_v1"
        private val secureRandom = SecureRandom()

        fun generateSecureToken(): String {
            val bytes = ByteArray(24)
            secureRandom.nextBytes(bytes)
            return "rg_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
