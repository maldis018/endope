package dev.aldis.endope.viewer.snapshot

import android.content.ContentResolver
import android.content.ContentValues
import android.provider.MediaStore
import java.io.IOException

/** The folder snapshots go to, under the shared storage root. */
internal const val SNAPSHOT_RELATIVE_PATH = "Pictures/Endope"

/**
 * Saves pictures through MediaStore, which needs no storage permission from API 29. The row is pending while the bytes
 * are written, so the gallery never shows a half-written picture, and it is removed again when writing fails.
 */
internal class MediaStoreSnapshotWriter(private val resolver: ContentResolver) : SnapshotWriter {
    override fun write(name: String, jpeg: ByteArray): String {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val pending = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, SNAPSHOT_RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, pending) ?: throw IOException("MediaStore did not create $name")
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IOException("MediaStore did not open $name")
            stream.use { it.write(jpeg) }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            if (resolver.update(uri, done, null, null) == 0) throw IOException("MediaStore lost $name")
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (cleanup: Exception) {
                e.addSuppressed(cleanup)
            }
            throw e
        }
        return uri.toString()
    }
}
