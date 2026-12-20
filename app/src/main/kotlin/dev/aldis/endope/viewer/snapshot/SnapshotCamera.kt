package dev.aldis.endope.viewer.snapshot

import dev.aldis.endope.settings.ViewerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The shutter's state and its one action, with no UI in it. It is owned by [SnapshotViewModel], so a picture being
 * saved when the screen is rebuilt (the tablet turns) still finishes and the new screen shows its thumbnail.
 *
 * Everything runs on [scope]'s dispatcher, which must be the main thread; the heavy work is [SnapshotTaker]'s.
 */
internal class SnapshotCamera(private val taker: SnapshotTaker, private val scope: CoroutineScope) {
    /**
     * @property saving a picture is being saved
     * @property lastUri the newest saved picture, whose thumbnail is shown
     * @property shots how many shots were accepted, so the flash can start again for each
     */
    data class State(val saving: Boolean = false, val lastUri: String? = null, val shots: Int = 0)

    private val _state = MutableStateFlow(State())
    private val failureEvents = Channel<Unit>(Channel.UNLIMITED)

    val state: StateFlow<State> = _state.asStateFlow()

    /** One item for each shot that did not end in a saved picture. Items wait here until a screen collects them. */
    val failures: Flow<Unit> = failureEvents.receiveAsFlow()

    /** Whether [shoot] has an effect now, given whether a picture is up. */
    fun enabled(hasPicture: Boolean): Boolean = shutterEnabled(hasPicture, _state.value.saving)

    /**
     * Saves [jpeg], the picture as received, shown turned by [rotationDegrees]. Returns false, doing nothing, when
     * the shutter is not enabled (no picture, or the last one still being saved); the caller then skips the flash and
     * the haptic tick.
     */
    fun shoot(jpeg: ByteArray?, settings: ViewerSettings, rotationDegrees: Float): Boolean {
        if (!enabled(hasPicture = jpeg != null)) return false
        _state.update { it.copy(saving = true, shots = it.shots + 1) }
        scope.launch {
            val result = try {
                taker.take(jpeg, settings, rotationDegrees)
            } finally {
                _state.update { it.copy(saving = false) }
            }
            when (result) {
                is SnapshotResult.Saved -> _state.update { it.copy(lastUri = result.uri) }
                SnapshotResult.NoPicture, SnapshotResult.Failed -> failureEvents.trySend(Unit)
            }
        }
        return true
    }
}
