package dev.aldis.endope.viewer.snapshot

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

private class FakeStore : PendingStore {
    val steps = mutableListOf<String>()
    var written: ByteArray? = null
    var insertFailure: Exception? = null
    var writeFailure: Exception? = null
    var published = true
    var deleteFailure: Exception? = null

    override fun insertPending(name: String): String {
        insertFailure?.let { throw it }
        steps += "insert $name"
        return "handle:$name"
    }

    override fun write(handle: String, jpeg: ByteArray) {
        steps += "write"
        writeFailure?.let { throw it }
        written = jpeg
    }

    override fun publish(handle: String): Boolean {
        steps += "publish"
        return published
    }

    override fun delete(handle: String) {
        steps += "delete $handle"
        deleteFailure?.let { throw it }
    }
}

class MediaStoreSnapshotWriterTest {
    private val store = FakeStore()

    @Test
    fun `a picture is created pending, written, then published, and its handle returned`() {
        val handle = savePending(store, "a.jpg", byteArrayOf(1, 2))

        assertEquals("handle:a.jpg", handle)
        assertEquals(listOf("insert a.jpg", "write", "publish"), store.steps)
        assertContentEquals(byteArrayOf(1, 2), store.written)
    }

    @Test
    fun `a failed write removes the pending picture and is thrown`() {
        val failure = IOException("disk full")
        store.writeFailure = failure

        val thrown = assertFailsWith<IOException> { savePending(store, "a.jpg", byteArrayOf(1)) }

        assertSame(failure, thrown)
        assertEquals(listOf("insert a.jpg", "write", "delete handle:a.jpg"), store.steps, "never published")
    }

    @Test
    fun `a picture the storage lost before publishing is removed and reported`() {
        store.published = false

        assertFailsWith<IOException> { savePending(store, "a.jpg", byteArrayOf(1)) }

        assertEquals(listOf("insert a.jpg", "write", "publish", "delete handle:a.jpg"), store.steps)
    }

    @Test
    fun `a delete that also fails does not hide the first failure`() {
        val failure = IOException("disk full")
        store.writeFailure = failure
        store.deleteFailure = IllegalStateException("cannot delete")

        val thrown = assertFailsWith<IOException> { savePending(store, "a.jpg", byteArrayOf(1)) }

        assertSame(failure, thrown)
        assertEquals("cannot delete", thrown.suppressed.single().message)
    }

    @Test
    fun `a picture that could not even be created has nothing to remove`() {
        store.insertFailure = IOException("no row")

        assertFailsWith<IOException> { savePending(store, "a.jpg", byteArrayOf(1)) }

        assertEquals(emptyList(), store.steps)
    }
}
