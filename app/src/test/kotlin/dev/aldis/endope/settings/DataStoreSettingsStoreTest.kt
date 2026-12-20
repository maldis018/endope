package dev.aldis.endope.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A DataStore whose first [failures] reads fail with [failure] before they deliver anything; later ones deliver [stored]. */
private class FailingDataStore(
    private val failure: Throwable,
    private var failures: Int = Int.MAX_VALUE,
    private val stored: Preferences = emptyPreferences(),
) : DataStore<Preferences> {
    override val data: Flow<Preferences> = flow {
        if (failures > 0) {
            failures--
            throw failure
        }
        emit(stored)
    }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        throw UnsupportedOperationException()
}

class DataStoreSettingsStoreTest {
    private val directory = createTempDirectory("settings-test").toFile()
    private val file = File(directory, "viewer_settings.preferences_pb")
    private val scopes = mutableListOf<CoroutineScope>()
    private val logged = mutableListOf<String>()

    @AfterTest
    fun cleanUp() {
        closeStores()
        directory.deleteRecursively()
    }

    /**
     * Ends every store's scope and waits until its coroutines are done. DataStore frees a file for the next instance
     * only once the scope that owns it has completed, so cancelling without waiting would race the next store.
     */
    private fun closeStores() = runBlocking {
        scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() }
        scopes.clear()
    }

    private fun newStore(): DataStoreSettingsStore {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val log: (String, Throwable?) -> Unit = { message, _ -> logged += message }
        return DataStoreSettingsStore(createSettingsDataStore(scope, { file }, log), log)
    }

    @Test
    fun `a store with no file reads the defaults`() = runBlocking {
        assertEquals(ViewerSettings(), newStore().settings.first())
        assertEquals(emptyList(), logged)
    }

    @Test
    fun `an update is kept and a new store on the same file reads it`() = runBlocking {
        val changed = ViewerSettings(
            autoRotate = false,
            circularMask = true,
            flipRotation = true,
            uprightOffsetDegrees = -37.25,
            keepScreenOn = false,
            lightOn = false,
            snapshotAsSeen = false,
        )
        val first = newStore()
        first.update { changed }
        assertEquals(changed, first.settings.first())
        closeStores()

        assertEquals(changed, newStore().settings.first())
    }

    @Test
    fun `an update changes what the transform changes and keeps the rest`() = runBlocking {
        val store = newStore()
        store.update { it.copy(circularMask = true) }

        store.update { it.copy(uprightOffsetDegrees = 90.0) }

        assertEquals(ViewerSettings(circularMask = true, uprightOffsetDegrees = 90.0), store.settings.first())
    }

    @Test
    fun `a corrupt file is replaced by the defaults and logged`() = runBlocking {
        file.writeBytes(byteArrayOf(0x7f, 0x01, 0x02, 0x03, 0x55, 0x66, 0x77))
        val store = newStore()

        assertEquals(ViewerSettings(), store.settings.first())
        assertTrue(logged.any { "corrupt" in it }, "$logged")

        store.update { it.copy(keepScreenOn = false) }
        assertEquals(ViewerSettings(keepScreenOn = false), store.settings.first())
    }

    @Test
    fun `a read that fails with an IOException gives the defaults and is logged`() = runBlocking {
        val store = DataStoreSettingsStore(FailingDataStore(IOException("disk gone")), { message, _ -> logged += message })

        assertEquals(ViewerSettings(), store.settings.first())
        assertTrue("Reading the settings failed, using the defaults" in logged, "$logged")
    }

    @Test
    fun `after a failed read the settings follow the store again once it can be read`() = runBlocking {
        val stored = mutablePreferencesOf().also { it.putViewerSettings(ViewerSettings(lightOn = false)) }
        val dataStore = FailingDataStore(IOException("disk gone"), failures = 1, stored = stored)
        val store = DataStoreSettingsStore(dataStore, { message, _ -> logged += message }, retryReadAfter = 1.milliseconds)

        val emitted = withTimeout(10.seconds) { store.settings.take(2).toList() }

        assertEquals(listOf(ViewerSettings(), ViewerSettings(lightOn = false)), emitted)
        assertEquals(1, logged.size, "$logged")
    }

    @Test
    fun `a read that fails for any other reason is not hidden`() {
        val store = DataStoreSettingsStore(FailingDataStore(IllegalStateException("bug")), { message, _ -> logged += message })

        assertFailsWith<IllegalStateException> { runBlocking { store.settings.first() } }
    }

    @Test
    fun `a value of the wrong type falls back for that key only and is logged`() {
        val stored = mutablePreferencesOf(
            stringPreferencesKey("auto_rotate") to "yes",
            booleanPreferencesKey("circular_mask") to true,
            doublePreferencesKey("upright_offset_degrees") to 15.0,
            stringPreferencesKey("light_on") to "off",
        )

        val settings = stored.toViewerSettings { message, _ -> logged += message }

        assertEquals(ViewerSettings(circularMask = true, uprightOffsetDegrees = 15.0), settings)
        assertEquals(2, logged.size, "$logged")
        assertTrue(logged.any { "auto_rotate" in it }, "$logged")
        assertTrue(logged.any { "light_on" in it }, "$logged")
    }

    @Test
    fun `a stored offset that is not a finite number falls back to the default and is logged`() {
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            logged.clear()
            val stored = mutablePreferencesOf(doublePreferencesKey("upright_offset_degrees") to bad)

            val settings = stored.toViewerSettings { message, _ -> logged += message }

            assertEquals(0.0, settings.uprightOffsetDegrees, "for $bad")
            assertEquals(1, logged.size, "for $bad: $logged")
        }
    }

    @Test
    fun `writing a setting replaces a value that had the wrong type`() {
        val broken = mutablePreferencesOf(stringPreferencesKey("circular_mask") to "maybe")
        broken.putViewerSettings(ViewerSettings(circularMask = true))

        assertEquals(ViewerSettings(circularMask = true), broken.toViewerSettings { message, _ -> error(message) })
    }
}
