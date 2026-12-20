package dev.aldis.endope.settings

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private const val FILE_NAME = "viewer_settings"
private const val TAG = "SettingsStore"

/**
 * [SettingsStore] on a Preferences DataStore in the file "viewer_settings". Make one instance per process (the app's
 * container does): two DataStores on one file fail.
 *
 * A file that cannot be read is treated as empty, and a value that cannot be read falls back to its default; both are
 * logged and neither stops the app. Writes can still fail with an [IOException], which [update] passes on.
 */
class DataStoreSettingsStore internal constructor(
    private val store: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit,
) : SettingsStore {
    constructor(context: Context) : this(
        createSettingsDataStore(
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            { context.applicationContext.preferencesDataStoreFile(FILE_NAME) },
            ::logWarning,
        ),
        ::logWarning,
    )

    override val settings: Flow<ViewerSettings> = store.data
        .catch { e ->
            if (e !is IOException) throw e
            log("Reading the settings failed, using the defaults", e)
            emit(emptyPreferences())
        }
        .map { it.toViewerSettings(log) }

    override suspend fun update(transform: (ViewerSettings) -> ViewerSettings) {
        store.edit { preferences -> preferences.putViewerSettings(transform(preferences.toViewerSettings(log))) }
    }
}

/** A DataStore on [file] that starts over with empty preferences when the file is corrupt, so a bad file never loops. */
internal fun createSettingsDataStore(
    scope: CoroutineScope,
    file: () -> File,
    log: (String, Throwable?) -> Unit,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        log("The settings file is corrupt, starting over with the defaults", e)
        emptyPreferences()
    },
    scope = scope,
    produceFile = file,
)

private fun logWarning(message: String, error: Throwable?) {
    Log.w(TAG, message, error)
}
