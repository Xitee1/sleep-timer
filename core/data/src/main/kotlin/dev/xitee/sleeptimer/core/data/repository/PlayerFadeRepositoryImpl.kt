package dev.xitee.sleeptimer.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlayerFadeRepositoryImpl @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) : PlayerFadeRepository {

    private companion object {
        val PLAYER_FADE_ACTIVE = booleanPreferencesKey("player_fade_active")
    }

    override suspend fun isPlayerFadeActive(): Boolean =
        dataStore.data
            .catch { error ->
                // Same degrade-to-defaults contract as SettingsRepositoryImpl.
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .first()[PLAYER_FADE_ACTIVE] ?: false

    override suspend fun setPlayerFadeActive(active: Boolean) {
        try {
            dataStore.edit {
                if (active) it[PLAYER_FADE_ACTIVE] = true else it.remove(PLAYER_FADE_ACTIVE)
            }
        } catch (_: IOException) {
            // Best effort: without the marker only the crash recovery is lost.
        }
    }
}
