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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

private const val FILE_NAME = "viewer_settings"
private const val TAG = "SettingsStore"

/** How long to wait before reading again after a read failed. */
private val RETRY_READ_AFTER = 5.seconds

/**
 * [SettingsStore] on a Preferences DataStore in the file "viewer_settings". Make one instance per process (the app's
 * container does): two DataStores on one file fail.
 *
 * A file that cannot be read is treated as empty, and a value that cannot be read falls back to its default; both are
 * logged and neither stops the app. A read that fails with an [IOException] shows the defaults and is tried again
 * after [retryReadAfter], so the settings follow the store again once it can be read. Writes can still fail with an [IOException], which [update] passes on.
 */
class DataStoreSettingsStore internal constructor(
    private val store: DataStore<Preferences>,
    private val log: (String, Throwable?) -> Unit,
    private val retryReadAfter: Duration = RETRY_READ_AFTER,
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
        .retryWhen { e, _ ->
            if (e !is IOException) return@retryWhen false
            log("Reading the settings failed, using the defaults", e)
            emit(emptyPreferences())
            delay(retryReadAfter)
            true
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
