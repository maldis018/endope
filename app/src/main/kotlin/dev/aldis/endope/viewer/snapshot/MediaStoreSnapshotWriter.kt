package dev.aldis.endope.viewer.snapshot

import android.content.ContentResolver
import android.content.ContentValues
import android.provider.MediaStore
import androidx.core.net.toUri
import java.io.IOException

/** The folder snapshots go to, under the shared storage root. */
internal const val SNAPSHOT_RELATIVE_PATH = "Pictures/Endope"

/** The steps of saving a picture that the gallery must not see half done, as the storage offers them. */
internal interface PendingStore {
    /** Creates a picture named [name] that the gallery does not show yet, and returns its handle. */
    fun insertPending(name: String): String

    /** Writes the bytes of the picture at [handle]. */
    fun write(handle: String, jpeg: ByteArray)

    /** Makes the picture at [handle] visible. False when the storage no longer has it. */
    fun publish(handle: String): Boolean

    /** Removes the picture at [handle]. */
    fun delete(handle: String)
}

/**
 * Saves [jpeg] as [name] in [store]: created pending, written, then published, so the gallery never shows a half
 * written picture. When writing or publishing fails the pending picture is deleted and the failure is thrown; a
 * failure of that delete is added to it as suppressed. Returns the handle of the published picture.
 */
internal fun savePending(store: PendingStore, name: String, jpeg: ByteArray): String {
    val handle = store.insertPending(name)
    try {
        store.write(handle, jpeg)
        if (!store.publish(handle)) throw IOException("The storage lost $name")
    } catch (e: Exception) {
        try {
            store.delete(handle)
        } catch (cleanup: Exception) {
            e.addSuppressed(cleanup)
        }
        throw e
    }
    return handle
}

/** Saves pictures through MediaStore, which needs no storage permission from API 29. */
internal class MediaStoreSnapshotWriter(resolver: ContentResolver) : SnapshotWriter {
    private val store = ResolverStore(resolver)

    override fun write(name: String, jpeg: ByteArray): String = savePending(store, name, jpeg)
}

/** [PendingStore] on MediaStore: the pending state is its IS_PENDING flag. Checked on the device. */
private class ResolverStore(private val resolver: ContentResolver) : PendingStore {
    override fun insertPending(name: String): String {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, SNAPSHOT_RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return resolver.insert(collection, values)?.toString() ?: throw IOException("MediaStore did not create $name")
    }

    override fun write(handle: String, jpeg: ByteArray) {
        val stream = resolver.openOutputStream(handle.toUri()) ?: throw IOException("MediaStore did not open $handle")
        stream.use { it.write(jpeg) }
    }

    override fun publish(handle: String): Boolean {
        val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        return resolver.update(handle.toUri(), done, null, null) != 0
    }

    override fun delete(handle: String) {
        resolver.delete(handle.toUri(), null, null)
    }
}
