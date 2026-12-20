package dev.aldis.endope.wifi

import android.net.Network
import dev.aldis.endope.protocol.SocketFactory
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * A protocol [SocketFactory] whose sockets are bound to this network with [Network.bindSocket], so traffic stays on the
 * scope's Wi-Fi with mobile data on. Sockets are not connect()ed. Binding each socket, rather than the whole process
 * with `bindProcessToNetwork`, leaves the rest of the app (and any library) on the default network.
 */
fun Network.scopeSocketFactory(): SocketFactory = boundSocketFactory(::bindSocket)

/**
 * Makes UDP sockets that [bindToNetwork] ties to a network before they get their local port (the wildcard address,
 * on the requested port or an ephemeral one). A socket that fails either step is closed before the error propagates.
 */
internal fun boundSocketFactory(bindToNetwork: (DatagramSocket) -> Unit): SocketFactory = SocketFactory { localPort ->
    val socket = DatagramSocket(null)
    try {
        bindToNetwork(socket)
        socket.bind(InetSocketAddress(localPort ?: 0))
    } catch (e: Throwable) {
        socket.close()
        throw e
    }
    socket
}
