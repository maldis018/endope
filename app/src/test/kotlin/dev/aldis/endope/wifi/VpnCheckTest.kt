package dev.aldis.endope.wifi

import java.io.IOException
import java.net.DatagramSocket
import java.net.SocketException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

private const val EPERM = 1
private const val ENONET = 64

/** Stands in for android.system.ErrnoException, which can't be constructed on the JVM. */
private class Errno(val errno: Int) : Exception("errno $errno")

private fun errnoOf(error: Throwable) = (error as? Errno)?.errno

/** What Network.bindSocket throws: a SocketException whose cause is the ErrnoException. */
private fun bindFailure(errno: Int) =
    SocketException("Binding socket to network 102 failed: errno $errno").apply { initCause(Errno(errno)) }

class VpnCheckTest {
    @Test
    fun `EPERM in the cause chain means the binding was refused, and the socket is closed`() {
        var seen: DatagramSocket? = null

        assertTrue(bindingRefused({ seen = it; throw bindFailure(EPERM) }, ::errnoOf, EPERM))
        assertTrue(seen!!.isClosed)
    }

    @Test
    fun `a binding that works is not refused, and the socket is closed`() {
        var seen: DatagramSocket? = null

        assertFalse(bindingRefused({ seen = it }, ::errnoOf, EPERM))
        assertTrue(seen!!.isClosed)
    }

    @Test
    fun `another errno, or none at all, is not a refusal`() {
        assertFalse(bindingRefused({ throw bindFailure(ENONET) }, ::errnoOf, EPERM))
        assertFalse(bindingRefused({ throw IOException("network gone") }, ::errnoOf, EPERM))
    }

    @Test
    fun `a cyclic cause chain without EPERM ends and is not a refusal`() {
        val outer = IOException("outer")
        val inner = IOException("inner")
        outer.initCause(inner)
        inner.initCause(outer)

        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            assertFalse(bindingRefused({ throw outer }, ::errnoOf, EPERM))
        }
    }

    @Test
    fun `a refusal is only put down to a VPN when one is active`() {
        assertEquals(BlockCause.Vpn, blockCause(localNetworkDenied = false, vpnActive = true))
        assertEquals(BlockCause.Unknown, blockCause(localNetworkDenied = false, vpnActive = false))
    }

    @Test
    fun `a missing local network permission is named first, with or without a VPN`() {
        assertEquals(BlockCause.LocalNetworkPermission, blockCause(localNetworkDenied = true, vpnActive = false))
        assertEquals(BlockCause.LocalNetworkPermission, blockCause(localNetworkDenied = true, vpnActive = true))
    }
}
