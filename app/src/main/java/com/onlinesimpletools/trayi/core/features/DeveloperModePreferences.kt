package com.onlinesimpletools.trayi.core.features

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistence contract for the user-controlled Developer Mode toggle.
 *
 * Kept separate from Room SQLite AppSettings so Developer Mode state restores synchronously on
 * startup without requiring a Room database migration and never wipes user chats or credentials.
 */
interface DeveloperModePreferences {
    val isDeveloperModeEnabled: StateFlow<Boolean>
    fun setDeveloperModeEnabled(enabled: Boolean)
}

/**
 * Fast deterministic in-memory preference store for JVM unit tests. Defaults to OFF (`false`).
 */
class InMemoryDeveloperModePreferences(
    initialEnabled: Boolean = false,
) : DeveloperModePreferences {
    private val _isDeveloperModeEnabled = MutableStateFlow(initialEnabled)
    override val isDeveloperModeEnabled: StateFlow<Boolean> = _isDeveloperModeEnabled.asStateFlow()

    override fun setDeveloperModeEnabled(enabled: Boolean) {
        _isDeveloperModeEnabled.value = enabled
    }
}

/**
 * Android SharedPreferences-backed persistence for Developer Mode.
 *
 * Reads the persisted flag synchronously at construction time (safe default `false` on fresh
 * installs) and commits updates synchronously so restarts observe the persisted setting without
 * startup race conditions.
 */
class SharedPreferencesDeveloperModePreferences(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME,
) : DeveloperModePreferences {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    private val _isDeveloperModeEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_DEVELOPER_MODE_ENABLED, DEFAULT_ENABLED),
    )
    override val isDeveloperModeEnabled: StateFlow<Boolean> = _isDeveloperModeEnabled.asStateFlow()

    @SuppressLint("ApplySharedPref")
    override fun setDeveloperModeEnabled(enabled: Boolean) {
        // Synchronous commit guarantees immediate persistence across process restarts.
        prefs.edit()
            .putBoolean(KEY_DEVELOPER_MODE_ENABLED, enabled)
            .commit()
        _isDeveloperModeEnabled.value = enabled
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "trayi_developer_preferences"
        const val KEY_DEVELOPER_MODE_ENABLED = "developer_mode_enabled"
        const val DEFAULT_ENABLED = false
    }
}
