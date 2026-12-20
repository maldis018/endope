package dev.aldis.endope.wifi

import java.io.IOException
import java.net.DatagramSocket

/**
 * True when binding a socket to a network fails because the app may not use that network. On Android that is
 * `Network.bindSocket` failing with EPERM, which happens when an always-on VPN without bypass holds the app's traffic.
 *
 * [bindToNetwork] is tried on a throwaway, unbound socket, which is closed either way. An [IOException] counts as a
 * refusal only when [errnoOf] finds [eperm] somewhere in its cause chain (`bindSocket` throws a SocketException whose
 * cause is the ErrnoException); any other failure means something else is wrong and gives false.
 *
 * @throws java.net.SocketException when the throwaway socket can't be created at all.
 */
internal fun bindingRefused(
    bindToNetwork: (DatagramSocket) -> Unit,
    errnoOf: (Throwable) -> Int?,
    eperm: Int,
): Boolean = DatagramSocket(null).use { socket ->
    try {
        bindToNetwork(socket)
        false
    } catch (e: IOException) {
        causes(e).any { errnoOf(it) == eperm }
    }
}

/** [error] and its causes, stopping at a cause seen before so a cyclic chain ends. */
private fun causes(error: Throwable): Sequence<Throwable> = sequence {
    val seen = mutableSetOf<Throwable>()
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        yield(current)
        current = current.cause
    }
}
