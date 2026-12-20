package dev.aldis.endope.settings

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey

// How ViewerSettings maps to DataStore preferences. Plain functions, so the fallbacks run in JVM tests.

private val AUTO_ROTATE = booleanPreferencesKey("auto_rotate")
private val CIRCULAR_MASK = booleanPreferencesKey("circular_mask")
private val FLIP_ROTATION = booleanPreferencesKey("flip_rotation")
private val UPRIGHT_OFFSET_DEGREES = doublePreferencesKey("upright_offset_degrees")
private val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
private val LIGHT_ON = booleanPreferencesKey("light_on")
private val SNAPSHOT_AS_SEEN = booleanPreferencesKey("snapshot_as_seen")

/**
 * Reads the settings. A key that is missing, holds a value of another type, or (for the offset) is not a finite number
 * has its default, and the last two are logged through [log]. One bad key never costs the others.
 */
internal fun Preferences.toViewerSettings(log: (String, Throwable?) -> Unit): ViewerSettings {
    val defaults = ViewerSettings()
    return ViewerSettings(
        autoRotate = read(AUTO_ROTATE, defaults.autoRotate, log),
        circularMask = read(CIRCULAR_MASK, defaults.circularMask, log),
        flipRotation = read(FLIP_ROTATION, defaults.flipRotation, log),
        uprightOffsetDegrees = read(UPRIGHT_OFFSET_DEGREES, defaults.uprightOffsetDegrees, log).let { offset ->
            if (offset.isFinite()) {
                offset
            } else {
                log("Setting ${UPRIGHT_OFFSET_DEGREES.name} is not a finite number, using the default", null)
                defaults.uprightOffsetDegrees
            }
        },
        keepScreenOn = read(KEEP_SCREEN_ON, defaults.keepScreenOn, log),
        lightOn = read(LIGHT_ON, defaults.lightOn, log),
        snapshotAsSeen = read(SNAPSHOT_AS_SEEN, defaults.snapshotAsSeen, log),
    )
}

/** Writes every setting, which also replaces a key that held a value of the wrong type. */
internal fun MutablePreferences.putViewerSettings(settings: ViewerSettings) {
    this[AUTO_ROTATE] = settings.autoRotate
    this[CIRCULAR_MASK] = settings.circularMask
    this[FLIP_ROTATION] = settings.flipRotation
    this[UPRIGHT_OFFSET_DEGREES] = settings.uprightOffsetDegrees
    this[KEEP_SCREEN_ON] = settings.keepScreenOn
    this[LIGHT_ON] = settings.lightOn
    this[SNAPSHOT_AS_SEEN] = settings.snapshotAsSeen
}

/** Preferences keys are matched by name alone, so a value stored under another type surfaces here as the wrong type. */
private inline fun <reified T : Any> Preferences.read(
    key: Preferences.Key<T>,
    default: T,
    log: (String, Throwable?) -> Unit,
): T {
    val stored: Any = asMap()[key] ?: return default
    if (stored is T) return stored
    log("Setting ${key.name} holds a ${stored::class.simpleName}, using the default", null)
    return default
}
