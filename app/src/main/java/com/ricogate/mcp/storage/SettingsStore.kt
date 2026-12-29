package com.ricogate.mcp.storage

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ricogate.mcp.service.TunnelMode
import com.ricogate.mcp.theme.RicogateThemeId
import kotlinx.coroutines.flow.first

private val Context.ricogateSettingsDataStore by preferencesDataStore(name = "ricogate_settings_prefs")

data class PersistedSettings(
    val themeId: RicogateThemeId = RicogateThemeId.ORIGINAL_DARK,
    val tunnelMode: TunnelMode = TunnelMode.TSNET_FUNNEL,
    val readOnlyMode: Boolean = false,
    val secretGuardEnabled: Boolean = true,
    val standbyTimeoutMinutes: Int = 30,
    val workspaceMode: String = MODE_SANDBOX,
    val safTreeUri: String? = null,
    val directPath: String? = null
) {
    companion object {
        const val MODE_SANDBOX = "sandbox"
        const val MODE_SAF = "saf"
        const val MODE_DIRECT = "direct"
    }
}

/**
 * Persists non-secret user preferences and active workspace pointers (SAF tree URI / Direct path)
 * across app and service restarts using Jetpack DataStore Preferences.
 */
class SettingsStore(private val context: Context) {

    suspend fun load(): PersistedSettings {
        val prefs = context.ricogateSettingsDataStore.data.first()
        val theme = prefs[KEY_THEME_ID]?.let { raw ->
            RicogateThemeId.entries.firstOrNull { it.name == raw }
        } ?: RicogateThemeId.ORIGINAL_DARK
        val tunnel = prefs[KEY_TUNNEL_MODE]?.let { raw ->
            TunnelMode.entries.firstOrNull { it.name == raw }
        } ?: TunnelMode.TSNET_FUNNEL
        return PersistedSettings(
            themeId = theme,
            tunnelMode = tunnel,
            readOnlyMode = prefs[KEY_READ_ONLY] ?: false,
            secretGuardEnabled = prefs[KEY_SECRET_GUARD] ?: true,
            standbyTimeoutMinutes = (prefs[KEY_STANDBY_MINUTES] ?: 30).coerceAtLeast(0),
            workspaceMode = prefs[KEY_WORKSPACE_MODE] ?: PersistedSettings.MODE_SANDBOX,
            safTreeUri = prefs[KEY_SAF_TREE_URI]?.takeIf { it.isNotBlank() },
            directPath = prefs[KEY_DIRECT_PATH]?.takeIf { it.isNotBlank() }
        )
    }

    suspend fun setThemeId(themeId: RicogateThemeId) {
        context.ricogateSettingsDataStore.edit { it[KEY_THEME_ID] = themeId.name }
    }

    suspend fun setTunnelMode(mode: TunnelMode) {
        context.ricogateSettingsDataStore.edit { it[KEY_TUNNEL_MODE] = mode.name }
    }

    suspend fun setReadOnlyMode(enabled: Boolean) {
        context.ricogateSettingsDataStore.edit { it[KEY_READ_ONLY] = enabled }
    }

    suspend fun setSecretGuardEnabled(enabled: Boolean) {
        context.ricogateSettingsDataStore.edit { it[KEY_SECRET_GUARD] = enabled }
    }

    suspend fun setStandbyTimeoutMinutes(minutes: Int) {
        context.ricogateSettingsDataStore.edit { it[KEY_STANDBY_MINUTES] = minutes.coerceAtLeast(0) }
    }

    suspend fun setSafWorkspace(treeUri: String) {
        context.ricogateSettingsDataStore.edit {
            it[KEY_WORKSPACE_MODE] = PersistedSettings.MODE_SAF
            it[KEY_SAF_TREE_URI] = treeUri
        }
    }

    suspend fun setDirectWorkspace(dirPath: String) {
        context.ricogateSettingsDataStore.edit {
            it[KEY_WORKSPACE_MODE] = PersistedSettings.MODE_DIRECT
            it[KEY_DIRECT_PATH] = dirPath
        }
    }

    companion object {
        private val KEY_THEME_ID = stringPreferencesKey("theme_id")
        private val KEY_TUNNEL_MODE = stringPreferencesKey("tunnel_mode")
        private val KEY_READ_ONLY = booleanPreferencesKey("read_only_mode")
        private val KEY_SECRET_GUARD = booleanPreferencesKey("secret_guard_enabled")
        private val KEY_STANDBY_MINUTES = intPreferencesKey("standby_timeout_minutes")
        private val KEY_WORKSPACE_MODE = stringPreferencesKey("workspace_mode")
        private val KEY_SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        private val KEY_DIRECT_PATH = stringPreferencesKey("direct_path")
    }
}
