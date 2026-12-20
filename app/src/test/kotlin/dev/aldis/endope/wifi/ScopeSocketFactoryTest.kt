package dev.aldis.endope.wifi

import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScopeSocketFactoryTest {
    @Test
    fun `every socket goes through the network binding and comes back bound to the asked port, not connected`() {
        val port = DatagramSocket(InetSocketAddress(0)).use { it.localPort }
        var bound: DatagramSocket? = null

        boundSocketFactory { bound = it }.create(port).use { socket ->
            assertSame(socket, bound)
            assertEquals(port, socket.localPort)
            assertFalse(socket.isConnected)
        }
    }

    @Test
    fun `a null port gives an ephemeral one`() {
        boundSocketFactory {}.create(null).use { socket ->
            assertTrue(socket.isBound)
            assertTrue(socket.localPort > 0)
        }
    }

    @Test
    fun `a socket the network binding refuses is closed and the error propagates`() {
        var seen: DatagramSocket? = null

        assertFailsWith<IOException> {
            boundSocketFactory {
                seen = it
                throw IOException("network gone")
            }.create(null)
        }
        assertTrue(seen!!.isClosed)
    }

    @Test
    fun `a socket whose port is taken is closed and the error propagates`() {
        DatagramSocket(InetSocketAddress(0)).use { taken ->
            var seen: DatagramSocket? = null

            assertFailsWith<SocketException> { boundSocketFactory { seen = it }.create(taken.localPort) }
            assertTrue(seen!!.isClosed)
        }
    }
}
