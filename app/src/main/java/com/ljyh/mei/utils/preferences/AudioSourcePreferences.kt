package com.ljyh.mei.utils.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.ljyh.mei.utils.toEnum
import kotlinx.coroutines.flow.first

/** The selected backup resolver runs first; the other resolver is used as fallback. */
enum class AudioSourceMode(val label: String) {
    Off("关闭备用音源"),
    Lx("LX 优先，失败后解灰"),
    Unblock("解灰优先，失败后 LX"),
}

val AudioSourceModeKey = stringPreferencesKey("audioSourceMode")

// Legacy switches from earlier releases. They are only read during migration so an explicit old
// choice still survives the upgrade.
private val LegacyLxFallbackEnabledKey = booleanPreferencesKey("lxFallbackEnabled")
private val LegacyAlternativeSourceModeKey = stringPreferencesKey("alternativeSourceMode")

// Keep the stored enum values so existing mode choices remain the selected priority.
fun Preferences.audioSourceMode(): AudioSourceMode =
    this[AudioSourceModeKey].toEnum(AudioSourceMode.Off)

/**
 * Backup sources stay off until the user opts in. Older builds defaulted to LX, so the resolved
 * value is written once, migrating any explicit legacy choice and dropping the dead keys.
 */
suspend fun DataStore<Preferences>.migrateAudioSourceMode() {
    val preferences = data.first()
    val legacyChoice = preferences[LegacyAlternativeSourceModeKey]
        ?.let { value -> runCatching { AudioSourceMode.valueOf(value) }.getOrNull() }
        ?: preferences[LegacyLxFallbackEnabledKey]?.let { enabled ->
            if (enabled) AudioSourceMode.Lx else AudioSourceMode.Off
        }
    edit { current ->
        // Another caller may have persisted a choice after the read above; never overwrite it.
        if (current[AudioSourceModeKey] == null) {
            current[AudioSourceModeKey] = (legacyChoice ?: AudioSourceMode.Off).name
        }
        // Legacy keys are always dropped, including when a choice already exists.
        current.remove(LegacyLxFallbackEnabledKey)
        current.remove(LegacyAlternativeSourceModeKey)
    }
}
