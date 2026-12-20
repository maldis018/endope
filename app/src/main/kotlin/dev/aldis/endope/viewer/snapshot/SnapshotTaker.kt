package dev.aldis.endope.viewer.snapshot

import dev.aldis.endope.settings.ViewerSettings
import java.time.LocalDateTime
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Stores a finished JPEG as a picture the gallery shows. Blocking: [SnapshotTaker] calls it off the main thread. */
internal fun interface SnapshotWriter {
    /** Saves [jpeg] under [name] and returns the content URI of the new picture. Leaves nothing behind when it fails. */
    fun write(name: String, jpeg: ByteArray): String
}

/** Draws a received JPEG as seen: turned by [rotationDegrees] (clockwise) and, when [masked], clipped to the circle. */
internal fun interface SnapshotRenderer {
    fun render(jpeg: ByteArray, rotationDegrees: Float, masked: Boolean): ByteArray
}

/** How taking a picture ended. */
internal sealed interface SnapshotResult {
    /** The picture is in the gallery at [uri]. */
    data class Saved(val uri: String) : SnapshotResult

    /** There was no picture to save. */
    data object NoPicture : SnapshotResult

    /** Drawing or saving failed; the reason was logged. */
    data object Failed : SnapshotResult
}

/**
 * Turns the picture on screen into a saved file, off the main thread.
 *
 * With [ViewerSettings.snapshotAsSeen] the picture is drawn by [renderer]; otherwise the received JPEG is saved
 * unchanged. An [Exception] while drawing or saving is logged and returned as [SnapshotResult.Failed]; the only thing
 * thrown is the caller being cancelled. (An [Error] such as running out of memory is not caught: it is not something a
 * snapshot can recover from.)
 */
internal class SnapshotTaker(
    private val renderer: SnapshotRenderer,
    private val writer: SnapshotWriter,
    private val log: (String, Throwable?) -> Unit,
    private val now: () -> LocalDateTime = LocalDateTime::now,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val namer = SnapshotNamer()

    /**
     * Saves [jpeg], the picture as received, with [rotationDegrees] being the angle it is shown at (clockwise).
     * A null [jpeg] means nothing is shown.
     */
    suspend fun take(jpeg: ByteArray?, settings: ViewerSettings, rotationDegrees: Float): SnapshotResult {
        if (jpeg == null) return SnapshotResult.NoPicture
        val name = namer.next(now())
        return try {
            withContext(dispatcher) {
                val bytes = if (settings.snapshotAsSeen) {
                    renderer.render(jpeg, rotationDegrees, settings.circularMask)
                } else {
                    jpeg
                }
                SnapshotResult.Saved(writer.write(name, bytes))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Saving $name failed", e)
            SnapshotResult.Failed
        }
    }
}
