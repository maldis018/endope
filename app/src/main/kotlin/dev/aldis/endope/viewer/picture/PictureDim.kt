package dev.aldis.endope.viewer.picture

import dev.aldis.endope.protocol.SessionState
import dev.aldis.endope.wifi.ScopeNetwork

/**
 * Whether the picture is drawn dimmed: the last frame stays up while the scope's network is lost or the session is
 * reconnecting, so the user sees it is old. With no frame there is nothing to dim.
 */
fun isPictureDimmed(network: ScopeNetwork, session: SessionState, hasFrame: Boolean): Boolean =
    hasFrame && (network == ScopeNetwork.Lost || session == SessionState.Reconnecting)
