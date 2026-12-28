package dev.aldis.endope.wifi

import java.io.IOException
import java.net.DatagramSocket

/** Why the system refuses the app's traffic to the scope. */
enum class BlockCause {
    /** The app's traffic goes through a VPN that doesn't let it use another network. */
    Vpn,

    /** API 37 and up: the app doesn't have ACCESS_LOCAL_NETWORK. */
    LocalNetworkPermission,

    /** The system said EPERM, and neither of the known causes applies. */
    Unknown,
}

/**
 * Names the cause of a refusal (EPERM), which looks the same whatever is behind it. A missing permission comes first:
 * it blocks the scope with or without a VPN, and the app can ask for it. A VPN is only blamed when one is active.
 */
internal fun blockCause(localNetworkDenied: Boolean, vpnActive: Boolean): BlockCause = when {
    localNetworkDenied -> BlockCause.LocalNetworkPermission
    vpnActive -> BlockCause.Vpn
    else -> BlockCause.Unknown
}

/**
 * True when binding a socket to a network fails because the app may not use that network. On Android that is
 * `Network.bindSocket` failing with EPERM, which happens when a VPN without bypass holds the app's traffic. EPERM alone
 * does not prove a VPN, though: see [blockCause].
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
