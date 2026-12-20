package dev.aldis.endope.settings

/**
 * The viewer's user settings, persisted by [SettingsStore] in DataStore.
 *
 * The defaults are what a fresh install shows.
 *
 * @property autoRotate turn the picture so the scope's "up" stays up, using the roll filter.
 * @property circularMask clip the picture to the circle inscribed in the frame.
 * @property flipRotation turn the correction the other way, for a scope whose sensor is mounted mirrored.
 * @property uprightOffsetDegrees the calibrated "this way up" offset, added to the measured roll.
 * @property keepScreenOn keep the screen on while the viewer is streaming.
 * @property lightOn the scope's LED, sent each time a session starts streaming (a scope that restarted has its LED at
 *   full again) and when the switch changes.
 * @property snapshotAsSeen save snapshots as they look on screen (turned upright, clipped to the circle with the mask
 *   on, the whole frame whatever the zoom); off saves the received JPEG unchanged.
 */
data class ViewerSettings(
    val autoRotate: Boolean = true,
    val circularMask: Boolean = false,
    val flipRotation: Boolean = false,
    val uprightOffsetDegrees: Double = 0.0,
    val keepScreenOn: Boolean = true,
    val lightOn: Boolean = true,
    val snapshotAsSeen: Boolean = true,
)
