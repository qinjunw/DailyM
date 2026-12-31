package com.percontext.app.data.file

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.percontext.app.domain.recording.PendingSave
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal val Context.pendingRecordingDataStore by preferencesDataStore(name = "pending_recordings")

internal class PendingRecordingSaves(private val dataStore: DataStore<Preferences>) {
    val entries = dataStore.data.catch { error ->
        if (error is IOException) emit(emptyPreferences()) else throw error
    }.map { preferences ->
        preferences.asMap().mapNotNull { (key, location) ->
            val id = key.name
            if (location !is String || !id.startsWith(RECORD_ID_PREFIX)) return@mapNotNull null
            PendingSave(
                recordId = id,
                audioLocation = location,
                startedAtMillis = preferences[startKey(id)] ?: return@mapNotNull null,
                durationMillis = preferences[durationKey(id)] ?: return@mapNotNull null,
            )
        }.sortedByDescending(PendingSave::startedAtMillis)
    }

    suspend fun remember(save: PendingSave) {
        dataStore.edit { preferences ->
            preferences[stringPreferencesKey(save.recordId)] = save.audioLocation
            preferences[startKey(save.recordId)] = save.startedAtMillis
            preferences[durationKey(save.recordId)] = save.durationMillis
        }
    }

    suspend fun forget(recordId: String) {
        dataStore.edit { preferences ->
            preferences.remove(stringPreferencesKey(recordId))
            preferences.remove(startKey(recordId))
            preferences.remove(durationKey(recordId))
        }
    }

    private fun startKey(id: String) = longPreferencesKey("start.$id")
    private fun durationKey(id: String) = longPreferencesKey("duration.$id")
}
