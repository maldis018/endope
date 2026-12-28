package dev.aldis.endope.settings

import kotlinx.coroutines.flow.Flow

/** Where the viewer's [ViewerSettings] are kept. The store is the source of truth: screens show what it emits. */
interface SettingsStore {
    /** The stored settings, emitted on every change. A key that was never stored, or cannot be read, has its default. */
    val settings: Flow<ViewerSettings>

    /** Applies [transform] to the stored settings and keeps the result. Concurrent updates do not lose each other. */
    suspend fun update(transform: (ViewerSettings) -> ViewerSettings)
}
