package dev.aldis.endope.wifi

import dev.aldis.endope.wifi.ScopeNetwork.Reason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

private const val NEARBY = "android.permission.NEARBY_WIFI_DEVICES"
private const val LOCAL = "android.permission.ACCESS_LOCAL_NETWORK"
private const val BSSID = "44:73:07:27:a1:9f"
private val SCOPE = ScopeAccessPoint("Suear-1b0b", BSSID)

/** A network stand-in: android.net.Network can't be constructed on the JVM. */
private data class Net(val id: Int)

/** Records registrations like ConnectivityManager would, and fails where it would throw. */
private class FakePlatform : WifiPlatform<Net> {
    var current: CurrentWifi<Net>? = null
    var wifiEnabled = true
    val granted = mutableSetOf(NEARBY)
    var failNextRequest: RuntimeException? = null
    var onRegister: (LinkEvents<Net>) -> Unit = {}

    val registered = mutableListOf<Request>()
    val live get() = registered.filter { !it.cancelled }

    inner class Request(
        val kind: String,
        val events: LinkEvents<Net>,
        val exact: ScopeAccessPoint?,
        val giveUpAfter: Duration?,
    ) : Registration {
        var cancelled = false

        override fun cancel() {
            // unregisterNetworkCallback throws IllegalArgumentException for a callback that is not registered.
            require(!cancelled) { "callback was not registered" }
            cancelled = true
        }
    }

    override fun currentWifi() = current

    override fun isWifiEnabled() = wifiEnabled

    override fun isGranted(permission: String) = permission in granted

    override fun requestScope(events: LinkEvents<Net>, exact: ScopeAccessPoint?, giveUpAfter: Duration?) =
        register(if (exact == null) "scope" else "exact", events, exact, giveUpAfter)

    override fun holdWifi(events: LinkEvents<Net>) = register("hold", events, null, null)

    /** Identify calls not yet answered, by network; a test answers one with [identified]. */
    val identifying = mutableListOf<Pair<Net, (ScopeAccessPoint) -> Unit>>()

    override fun identify(network: Net, onIdentified: (ScopeAccessPoint) -> Unit) {
        identifying += network to onIdentified
    }

    fun identified(network: Net, accessPoint: ScopeAccessPoint) =
        identifying.last { it.first == network }.second(accessPoint)

    inner class Timer(val delay: Duration, val action: () -> Unit) : Registration {
        var cancelled = false

        override fun cancel() {
            cancelled = true
        }

        fun fire() {
            if (!cancelled) action()
        }
    }

    val timers = mutableListOf<Timer>()

    override fun schedule(delay: Duration, action: () -> Unit) = Timer(delay, action).also { timers += it }

    var stored: KnownScope? = null

    override fun loadKnownScope() = stored

    var saves = 0

    override fun saveKnownScope(scope: KnownScope?) {
        stored = scope
        saves++
    }

    private fun register(
        kind: String,
        events: LinkEvents<Net>,
        exact: ScopeAccessPoint?,
        giveUpAfter: Duration?,
    ): Registration {
        failNextRequest?.let {
            failNextRequest = null
            throw it
        }
        onRegister(events)
        return Request(kind, events, exact, giveUpAfter).also { registered += it }
    }
}

class ScopeLinkTest {
    private val platform = FakePlatform()
    private val published = mutableListOf<LinkState<Net>>()
    private val logged = mutableListOf<Throwable>()
    private val link = newLink()

    private fun newLink(sdkInt: Int = 36) = ScopeLink(platform, sdkInt, log = { _, e -> logged += e }) { published += it }

    private fun events() = platform.registered.last().events

    @Test
    fun `already on a scope network connects at once, holds it and needs no permission`() {
        platform.granted.clear()
        platform.current = CurrentWifi(Net(7), "\"Suear-1A2B\"")

        assertEquals(emptyList(), link.missingPermissions())
        link.connect()

        assertEquals(LinkState.Connected(Net(7), "Suear-1A2B"), link.state)
        assertEquals(listOf("hold"), platform.registered.map { it.kind })
    }

    @Test
    fun `an unreadable SSID takes the specifier path and needs the permission`() {
        platform.granted.clear()
        platform.current = CurrentWifi(Net(7), UNKNOWN_SSID)

        assertEquals(listOf(NEARBY), link.missingPermissions())
        platform.granted += NEARBY
        link.connect()

        assertEquals(LinkState.Searching, link.state)
        assertEquals(listOf("scope"), platform.registered.map { it.kind })
    }

    @Test
    fun `another Wi-Fi network takes the specifier path`() {
        platform.current = CurrentWifi(Net(3), "\"Home\"")

        link.connect()

        assertEquals(LinkState.Searching, link.state)
        assertEquals(listOf("scope"), platform.registered.map { it.kind })
    }

    @Test
    fun `without the permission connect gives PermissionDenied and registers nothing`() {
        platform.granted.clear()

        link.connect()

        assertEquals(LinkState.Unavailable(Reason.PermissionDenied), link.state)
        assertTrue(platform.registered.isEmpty())
    }

    @Test
    fun `on API 37 connect needs the local network permission as well`() {
        val link = newLink(sdkInt = 37)
        assertEquals(listOf(LOCAL), link.missingPermissions())
        link.connect()
        assertEquals(LinkState.Unavailable(Reason.PermissionDenied), link.state)
        assertTrue(platform.registered.isEmpty())

        platform.granted += LOCAL
        assertEquals(emptyList(), link.missingPermissions())
        link.connect()
        assertEquals(LinkState.Searching, link.state)
    }

    @Test
    fun `on API 37 a scope network already joined still needs the local network permission`() {
        val link = newLink(sdkInt = 37)
        platform.granted.clear()
        platform.current = CurrentWifi(Net(7), "\"Suear-1A2B\"")
        assertEquals(listOf(LOCAL), link.missingPermissions())
        link.connect()
        assertEquals(LinkState.Unavailable(Reason.PermissionDenied), link.state)

        platform.granted += LOCAL
        link.connect()
        assertEquals(LinkState.Connected(Net(7), "Suear-1A2B"), link.state)
    }

    @Test
    fun `with Wi-Fi off connect gives WifiOff and registers nothing`() {
        platform.wifiEnabled = false

        link.connect()

        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
        assertTrue(platform.registered.isEmpty())
    }

    @Test
    fun `a specifier request goes Searching, Connected, then Lost`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onSsid(Net(1), "\"Suear-1A2B\"")
        events().onLost(Net(1))

        assertEquals(
            listOf(
                LinkState.Searching,
                LinkState.Connected(Net(1), null),
                LinkState.Connected(Net(1), "Suear-1A2B"),
                LinkState.Lost,
            ),
            published,
        )
    }

    @Test
    fun `a capabilities update without a readable SSID keeps the name already known`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onSsid(Net(1), "\"Suear-1A2B\"")
        events().onSsid(Net(1), UNKNOWN_SSID)

        assertEquals(LinkState.Connected(Net(1), "Suear-1A2B"), link.state)
    }

    @Test
    fun `a repeated onAvailable for the connected network keeps its name`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onSsid(Net(1), "\"Suear-1A2B\"")
        events().onAvailable(Net(1))

        assertEquals(LinkState.Connected(Net(1), "Suear-1A2B"), link.state)
    }

    @Test
    fun `an SSID for a network other than the connected one is ignored`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onSsid(Net(2), "\"Suear-9999\"")

        assertEquals(LinkState.Connected(Net(1), null), link.state)
    }

    @Test
    fun `a network the request finds again after Lost connects again`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onLost(Net(1))
        events().onAvailable(Net(2))

        assertEquals(LinkState.Connected(Net(2), null), link.state)
    }

    @Test
    fun `onLost for a network other than the connected one is ignored`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onLost(Net(2))

        assertEquals(LinkState.Connected(Net(1), null), link.state)
    }

    @Test
    fun `onUnavailable while searching gives NotFound with Wi-Fi on and WifiOff with it off`() {
        link.connect()
        events().onUnavailable()
        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state)

        link.connect()
        platform.wifiEnabled = false
        events().onUnavailable()
        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
    }

    @Test
    fun `onUnavailable after the network was lost keeps Lost`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onLost(Net(1))
        events().onUnavailable()

        assertEquals(LinkState.Lost, link.state)
    }

    @Test
    fun `connect while searching or connected keeps the one live request`() {
        link.connect()
        link.connect()
        events().onAvailable(Net(1))
        link.connect()

        assertEquals(1, platform.registered.size)
        assertEquals(LinkState.Connected(Net(1), null), link.state)
    }

    @Test
    fun `connect after Lost or Unavailable replaces the old request instead of adding one`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onLost(Net(1))
        link.connect()
        events().onUnavailable()
        link.connect()

        assertEquals(3, platform.registered.size)
        assertEquals(1, platform.live.size)
        assertEquals(LinkState.Searching, link.state)
    }

    @Test
    fun `release cancels the request once, even when called twice, and goes Idle`() {
        link.connect()
        events().onAvailable(Net(1))

        link.release()
        link.release()

        assertTrue(platform.live.isEmpty())
        assertEquals(LinkState.Idle, link.state)
    }

    @Test
    fun `callbacks of a released request are ignored`() {
        link.connect()
        val old = events()
        link.release()

        old.onAvailable(Net(1))
        old.onUnavailable()

        assertEquals(LinkState.Idle, link.state)
    }

    @Test
    fun `callbacks of a replaced request are ignored`() {
        link.connect()
        val old = events()
        old.onUnavailable()
        link.connect()

        old.onAvailable(Net(1))

        assertEquals(LinkState.Searching, link.state)
    }

    @Test
    fun `events delivered while the request is being registered count`() {
        platform.onRegister = { it.onAvailable(Net(1)) }

        link.connect()

        assertEquals(LinkState.Connected(Net(1), null), link.state)
    }

    @Test
    fun `a request refused for a missing permission gives PermissionDenied and is never cancelled`() {
        platform.failNextRequest = SecurityException("NEARBY_WIFI_DEVICES")

        link.connect()
        assertEquals(LinkState.Unavailable(Reason.PermissionDenied), link.state)

        link.release()
        link.connect()
        assertEquals(LinkState.Searching, link.state)
        assertEquals(1, platform.registered.size)
    }

    @Test
    fun `a request that fails otherwise propagates, goes Idle and can be retried`() {
        platform.failNextRequest = IllegalStateException("too many requests")

        assertFailsWith<IllegalStateException> { link.connect() }
        assertEquals(LinkState.Idle, link.state)

        link.connect()
        assertEquals(LinkState.Searching, link.state)
        assertEquals(1, platform.registered.size)
    }

    @Test
    fun `holding a joined network ignores any other network the request offers`() {
        platform.current = CurrentWifi(Net(7), "\"Suear-1A2B\"")
        link.connect()

        events().onAvailable(Net(8))
        assertEquals(LinkState.Connected(Net(7), "Suear-1A2B"), link.state)

        events().onLost(Net(7))
        events().onAvailable(Net(8))
        assertEquals(LinkState.Lost, link.state)
    }

    @Test
    fun `adopting a probed network connects at once and holds it with the plain Wi-Fi request`() {
        platform.granted.clear()

        assertTrue(link.adopt(Net(5), ScopeAccessPoint("Suear-1b0b", BSSID)))

        assertEquals(LinkState.Connected(Net(5), "Suear-1b0b"), link.state)
        assertEquals(listOf("hold"), platform.registered.map { it.kind })
    }

    @Test
    fun `adopting while connected keeps the live request`() {
        link.connect()
        events().onAvailable(Net(1))

        assertTrue(link.adopt(Net(5), null))

        assertEquals(LinkState.Connected(Net(1), null), link.state)
        assertEquals(1, platform.registered.size)
    }

    @Test
    fun `adopting replaces a searching request and ignores its late callbacks`() {
        link.connect()
        val dialog = events()

        assertTrue(link.adopt(Net(5), null))
        dialog.onUnavailable()

        assertEquals(LinkState.Connected(Net(5), null), link.state)
        assertEquals(listOf("hold"), platform.live.map { it.kind })
    }

    @Test
    fun `adopting gives false when the hold request is refused`() {
        platform.failNextRequest = SecurityException("CHANGE_NETWORK_STATE")

        assertFalse(link.adopt(Net(5), null))
        assertEquals(LinkState.Unavailable(Reason.PermissionDenied), link.state)
    }

    @Test
    fun `an adopted network that is lost goes Lost and stays so when another network turns up`() {
        link.adopt(Net(5), null)

        events().onLost(Net(5))
        events().onAvailable(Net(6))

        assertEquals(LinkState.Lost, link.state)
    }

    @Test
    fun `Wi-Fi turned off while searching ends the request with WifiOff, and connect starts over`() {
        link.connect()
        platform.wifiEnabled = false
        events().onWifiDisabled()

        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
        assertTrue(platform.live.isEmpty())

        platform.wifiEnabled = true
        link.connect()
        assertEquals(LinkState.Searching, link.state)
        assertEquals(1, platform.live.size)
    }

    @Test
    fun `Wi-Fi turned off after connecting leaves the state to onLost`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onWifiDisabled()

        assertEquals(LinkState.Connected(Net(1), null), link.state)
        assertEquals(1, platform.live.size)
    }

    /** A link started after [SCOPE] was remembered in an earlier run. */
    private fun linkKnowingScope(approved: Boolean = true, confirmed: Boolean = false): ScopeLink<Net> {
        platform.stored = KnownScope(SCOPE, approved, confirmed)
        return newLink()
    }

    /** Connects through the dialog request and lets the camera name [SCOPE]. */
    private fun connectThroughDialog(network: Net = Net(1)) {
        link.connect()
        events().onAvailable(network)
        platform.identified(network, SCOPE)
    }

    @Test
    fun `the camera naming its access point after a dialog connection is remembered as approved and shown`() {
        connectThroughDialog()

        assertEquals(LinkState.Connected(Net(1), "Suear-1b0b"), link.state)
        assertEquals(KnownScope(SCOPE, approved = true, confirmed = false), platform.stored)
    }

    @Test
    fun `the same access point named again is not saved again`() {
        connectThroughDialog()
        platform.identified(Net(1), SCOPE)

        assertEquals(1, platform.saves)
    }

    @Test
    fun `an answer that arrives after the network was lost or released is ignored`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onLost(Net(1))
        platform.identified(Net(1), SCOPE)
        assertNull(platform.stored)

        link.connect()
        events().onAvailable(Net(2))
        link.release()
        platform.identified(Net(2), SCOPE)
        assertNull(platform.stored)
    }

    @Test
    fun `an answer about a network the request has since replaced is ignored`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onLost(Net(1))
        events().onAvailable(Net(2))

        platform.identified(Net(1), SCOPE)

        assertEquals(LinkState.Connected(Net(2), null), link.state)
        assertNull(platform.stored)
    }

    @Test
    fun `the already-joined path learns the access point too, as not approved`() {
        platform.current = CurrentWifi(Net(7), "\"Suear-1b0b\"")
        link.connect()

        platform.identified(Net(7), SCOPE)

        assertEquals(KnownScope(SCOPE, approved = false, confirmed = false), platform.stored)
    }

    @Test
    fun `a joined network naming an approved, confirmed pair keeps what is known about it`() {
        linkKnowingScope(approved = true, confirmed = true)
        val link = newLink()
        platform.current = CurrentWifi(Net(7), "\"Suear-1b0b\"")
        link.connect()

        platform.identified(Net(7), SCOPE)

        assertEquals(KnownScope(SCOPE, approved = true, confirmed = true), platform.stored)
    }

    @Test
    fun `an exact request that connects confirms the pair`() {
        val link = linkKnowingScope(approved = false)

        link.connect()
        events().onAvailable(Net(1))

        assertEquals(KnownScope(SCOPE, approved = true, confirmed = true), platform.stored)
        assertEquals(LinkState.Connected(Net(1), null), link.state)
    }

    @Test
    fun `a lost network is asked for again by its exact access point, with no time limit, and comes back`() {
        connectThroughDialog()

        events().onLost(Net(1))
        assertEquals(LinkState.Lost, link.state)
        val again = platform.live.single()
        assertEquals("exact", again.kind)
        assertEquals(SCOPE, again.exact)
        assertNull(again.giveUpAfter)

        again.events.onAvailable(Net(2))
        assertEquals(LinkState.Connected(Net(2), null), link.state)
    }

    @Test
    fun `connect while the lost network is being asked for again keeps that request and the pair`() {
        connectThroughDialog()
        events().onLost(Net(1))
        val again = platform.live.single()

        link.connect()

        assertEquals(listOf(again), platform.live)
        assertEquals(LinkState.Lost, link.state)
        assertEquals(SCOPE, platform.stored?.accessPoint)
    }

    @Test
    fun `a lost network whose pair was never approved is not asked for again`() {
        link.adopt(Net(5), SCOPE)

        events().onLost(Net(5))

        assertEquals(LinkState.Lost, link.state)
        assertEquals(listOf("hold"), platform.registered.map { it.kind })
    }

    @Test
    fun `a lost network is not asked for again without the permission`() {
        connectThroughDialog()
        platform.granted.clear()

        events().onLost(Net(1))

        assertEquals(listOf("scope"), platform.registered.map { it.kind })
        assertEquals(LinkState.Lost, link.state)
    }

    /** Connects through the dialog, learns [SCOPE], loses the network, and returns the reconnect request. */
    private fun loseConnectedScope(): FakePlatform.Request {
        connectThroughDialog()
        events().onLost(Net(1))
        return platform.live.single()
    }

    @Test
    fun `Wi-Fi turned off while reconnecting shows WifiOff, keeps the request, and connect leaves it alone`() {
        val reconnect = loseConnectedScope()

        reconnect.events.onWifiDisabled()
        link.connect()

        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
        assertEquals(listOf(reconnect), platform.live)
    }

    @Test
    fun `Wi-Fi back on after that registers the reconnect afresh and goes back to Lost`() {
        val reconnect = loseConnectedScope()
        reconnect.events.onWifiDisabled()

        reconnect.events.onWifiEnabled()

        assertTrue(reconnect.cancelled)
        val fresh = platform.live.single()
        assertEquals(SCOPE, fresh.exact)
        assertEquals(LinkState.Lost, link.state)
        fresh.events.onAvailable(Net(2))
        assertEquals(LinkState.Connected(Net(2), null), link.state)
    }

    /** A link whose listener calls connect() the moment Lost is published, as the view model does on the main thread. */
    private fun linkThatReconnectsOnLost(): ScopeLink<Net> {
        platform.stored = KnownScope(SCOPE, approved = true, confirmed = true)
        lateinit var reentrant: ScopeLink<Net>
        reentrant = ScopeLink(platform, sdkInt = 36) { if (it == LinkState.Lost) reentrant.connect() }
        reentrant.connect()
        platform.live.single().events.onAvailable(Net(1))
        return reentrant
    }

    @Test
    fun `a listener that calls connect when Lost is published finds the reconnect live and leaves it alone`() {
        val reentrant = linkThatReconnectsOnLost()

        platform.live.single().events.onLost(Net(1))

        assertEquals(LinkState.Lost, reentrant.state)
        assertEquals(1, platform.live.size, "one request, not a second one beside the reconnect")
        assertEquals(1, platform.timers.count { !it.cancelled }, "and its re-arm is scheduled")
    }

    @Test
    fun `a listener that calls connect when Wi-Fi comes back finds the reconnect live and leaves it alone`() {
        val reentrant = linkThatReconnectsOnLost()
        platform.live.single().events.onLost(Net(1))
        platform.live.single().events.onWifiDisabled()
        assertEquals(LinkState.Unavailable(Reason.WifiOff), reentrant.state)

        platform.live.single().events.onWifiEnabled()

        assertEquals(LinkState.Lost, reentrant.state)
        assertEquals(1, platform.live.size)
        assertEquals(1, platform.timers.count { !it.cancelled })
    }

    @Test
    fun `Wi-Fi reported on from inside the registration of the reconnect is the sticky report and starts nothing over`() {
        val reconnect = loseConnectedScope()
        reconnect.events.onWifiDisabled()
        var reports = 0
        platform.onRegister = {
            reports++
            it.onWifiEnabled()
        }

        reconnect.events.onWifiEnabled()

        assertEquals(1, reports, "one registration, not a chain of them")
        assertEquals(LinkState.Lost, link.state)
        assertEquals(1, platform.live.size)
    }

    @Test
    fun `Wi-Fi reported off from inside the registration of the reconnect after a loss shows WifiOff`() {
        connectThroughDialog()
        platform.onRegister = { it.onWifiDisabled() }

        events().onLost(Net(1))

        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
        assertEquals(1, platform.live.size)
    }

    @Test
    fun `listeners hear one state for a loss, the one it ends in`() {
        connectThroughDialog()
        platform.onRegister = { it.onWifiDisabled() }
        published.clear()

        events().onLost(Net(1))

        assertEquals(listOf<LinkState<Net>>(LinkState.Unavailable(Reason.WifiOff)), published)
    }

    @Test
    fun `a lost network counts as reconnecting only while its request is registered`() {
        connectThroughDialog()
        assertFalse(link.isReconnecting, "connected, nothing to retry")

        events().onLost(Net(1))
        assertTrue(link.isReconnecting)
        assertEquals(LinkState.Lost, link.state)

        link.release()
        assertFalse(link.isReconnecting)
    }

    @Test
    fun `a reconnect that connected again is not reconnecting any more`() {
        loseConnectedScope()
        assertTrue(link.isReconnecting)

        platform.live.single().events.onAvailable(Net(2))

        assertEquals(LinkState.Connected(Net(2), null), link.state)
        assertFalse(link.isReconnecting)
    }

    @Test
    fun `a reconnect that ended without a network is not reconnecting any more`() {
        loseConnectedScope()

        platform.live.single().events.onUnavailable()

        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state)
        assertFalse(link.isReconnecting)
    }

    @Test
    fun `a reconnect waiting for Wi-Fi counts as reconnecting`() {
        val reconnect = loseConnectedScope()

        reconnect.events.onWifiDisabled()

        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
        assertTrue(link.isReconnecting)
    }

    @Test
    fun `retrying now registers the lost network's request afresh through the re-arm path`() {
        val first = loseConnectedScope()
        val firstTimer = platform.timers.single { !it.cancelled }

        link.retryNow()

        assertTrue(first.cancelled)
        assertTrue(firstTimer.cancelled)
        val fresh = platform.live.single()
        assertEquals(SCOPE, fresh.exact)
        assertEquals(1, platform.timers.count { !it.cancelled }, "the re-arm is scheduled again")
        assertEquals(LinkState.Lost, link.state)
        assertTrue(link.isReconnecting)
        fresh.events.onAvailable(Net(2))
        assertEquals(LinkState.Connected(Net(2), null), link.state)
    }

    @Test
    fun `tapping more often than there are re-arms keeps a live request`() {
        loseConnectedScope()

        repeat(MAX_REARMS + 5) { link.retryNow() }

        assertEquals(LinkState.Lost, link.state)
        assertEquals(1, platform.live.size)
        assertTrue(link.isReconnecting)
    }

    @Test
    fun `a tap with the re-arm budget used up gets a fresh budget instead of giving up`() {
        loseConnectedScope()
        repeat(MAX_REARMS) { platform.timers.single { !it.cancelled }.fire() }
        assertEquals(LinkState.Lost, link.state, "the last re-arm is still to come")

        link.retryNow()

        assertEquals(LinkState.Lost, link.state)
        repeat(MAX_REARMS) { platform.timers.single { !it.cancelled }.fire() }
        assertEquals(LinkState.Lost, link.state, "a whole new budget of re-arms")
        assertEquals(1, platform.live.size)
        platform.timers.single { !it.cancelled }.fire()
        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state, "and the give-up still comes after it")
    }

    @Test
    fun `a tap whose request cannot be registered gives up`() {
        loseConnectedScope()
        platform.failNextRequest = IllegalStateException("too many requests")

        link.retryNow()

        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state)
        assertFalse(link.isReconnecting)
    }

    @Test
    fun `retrying now does nothing unless a lost network is being asked for`() {
        connectThroughDialog()
        val registered = platform.registered.size
        link.retryNow()
        assertEquals(registered, platform.registered.size, "connected")

        val reconnect = loseConnectedScope()
        reconnect.events.onWifiDisabled()
        val afterOff = platform.registered.size
        link.retryNow()
        assertEquals(afterOff, platform.registered.size, "Wi-Fi is off, so the request waits")
        assertFalse(reconnect.cancelled)
    }

    @Test
    fun `retrying now does nothing for a loss that is not asked for again`() {
        platform.current = CurrentWifi(Net(7), "\"Suear-1b0b\"")
        link.connect()
        platform.live.single().events.onLost(Net(7))
        val registered = platform.registered.size

        link.retryNow()

        assertEquals(registered, platform.registered.size)
        assertEquals(LinkState.Lost, link.state, "no give-up either")
    }

    @Test
    fun `isReconnecting only changes together with a published state`() {
        connectThroughDialog()
        val steps = listOf<Pair<String, () -> Unit>>(
            "lost" to { events().onLost(Net(1)) },
            "Wi-Fi off" to { platform.live.single().events.onWifiDisabled() },
            "Wi-Fi on" to { platform.live.single().events.onWifiEnabled() },
            "re-arm" to { platform.timers.single { !it.cancelled }.fire() },
            "retry" to { link.retryNow() },
            "connected" to { platform.live.single().events.onAvailable(Net(2)) },
            "lost again" to { platform.live.single().events.onLost(Net(2)) },
            "re-arm that cannot register" to {
                platform.failNextRequest = IllegalStateException("too many requests")
                platform.timers.single { !it.cancelled }.fire()
            },
            "lost once more" to {
                platform.stored = KnownScope(SCOPE, approved = true, confirmed = true)
                link.connect()
                platform.live.single().events.onAvailable(Net(3))
                platform.live.single().events.onLost(Net(3))
            },
            "released" to { link.release() },
        )
        steps.forEach { (name, step) ->
            val reconnectingBefore = link.isReconnecting
            val publishedBefore = published.size
            step()
            if (link.isReconnecting != reconnectingBefore) {
                assertTrue(published.size > publishedBefore, "$name changed isReconnecting without publishing a state")
            }
        }
    }

    @Test
    fun `a loss that is not asked for again is not reconnecting`() {
        platform.current = CurrentWifi(Net(7), "\"Suear-1b0b\"")
        link.connect()

        platform.live.single().events.onLost(Net(7))

        assertEquals(LinkState.Lost, link.state)
        assertFalse(link.isReconnecting, "an adopted network's pair is not approved")
    }

    @Test
    fun `by the time Lost is published the reconnect is live, or known not to be`() {
        platform.stored = KnownScope(SCOPE, approved = true, confirmed = true)
        val seen = mutableListOf<Boolean>()
        lateinit var observing: ScopeLink<Net>
        observing = ScopeLink(platform, sdkInt = 36) { if (it == LinkState.Lost) seen += observing.isReconnecting }
        observing.connect()
        platform.live.single().events.onAvailable(Net(1))

        platform.live.single().events.onLost(Net(1))
        platform.live.single().events.onAvailable(Net(2))
        platform.failNextRequest = IllegalStateException("too many requests")
        platform.live.single().events.onLost(Net(2))

        assertEquals(listOf(true, false), seen)
    }

    @Test
    fun `a re-arm whose request cannot be registered gives up instead of waiting for nothing`() {
        loseConnectedScope()
        platform.failNextRequest = IllegalStateException("too many requests")

        platform.timers.single { !it.cancelled }.fire()

        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state)
        assertFalse(link.isReconnecting)
    }

    @Test
    fun `a network that turns up while the reconnect registers is not overwritten by Lost`() {
        connectThroughDialog()
        platform.onRegister = { it.onAvailable(Net(2)) }

        events().onLost(Net(1))

        assertEquals(LinkState.Connected(Net(2), null), link.state)
    }

    @Test
    fun `Wi-Fi back on with a network that turns up while the reconnect registers is not overwritten by Lost`() {
        val reconnect = loseConnectedScope()
        reconnect.events.onWifiDisabled()
        platform.onRegister = { it.onAvailable(Net(2)) }

        reconnect.events.onWifiEnabled()

        assertEquals(LinkState.Connected(Net(2), null), link.state)
    }

    @Test
    fun `the Wi-Fi state reported right after registering does not start the reconnect over`() {
        val reconnect = loseConnectedScope()

        reconnect.events.onWifiEnabled()

        assertEquals(listOf(reconnect), platform.live)
        assertEquals(2, platform.registered.size)
    }

    @Test
    fun `the reconnect ending while Wi-Fi is off waits for Wi-Fi instead of giving up`() {
        val reconnect = loseConnectedScope()
        reconnect.events.onWifiDisabled()

        reconnect.events.onUnavailable()
        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)

        reconnect.events.onWifiEnabled()
        assertEquals(LinkState.Lost, link.state)
        assertEquals(SCOPE, platform.live.single().exact)
    }

    @Test
    fun `Wi-Fi back on with the permission revoked leaves Lost with no request, so connect can start over`() {
        val reconnect = loseConnectedScope()
        reconnect.events.onWifiDisabled()
        platform.granted.clear()

        reconnect.events.onWifiEnabled()
        assertTrue(platform.live.isEmpty())
        assertEquals(LinkState.Lost, link.state)

        link.connect()
        assertEquals(LinkState.Unavailable(Reason.PermissionDenied), link.state)
    }

    @Test
    fun `a lost network is asked for again even when Wi-Fi is already going off`() {
        connectThroughDialog()
        platform.wifiEnabled = false

        events().onLost(Net(1))

        assertEquals(SCOPE, platform.live.single().exact)
    }

    @Test
    fun `Wi-Fi turned off after a loss with nothing to reconnect to stays Lost`() {
        link.connect()
        events().onAvailable(Net(1))
        events().onLost(Net(1))

        events().onWifiDisabled()

        assertEquals(LinkState.Lost, link.state)
    }

    @Test
    fun `while Lost the reconnect is registered afresh every interval, then gives up and keeps the pair`() {
        loseConnectedScope()
        assertEquals(REARM_EVERY, platform.timers.single().delay)

        repeat(MAX_REARMS) {
            val before = platform.live.single()
            platform.timers.last().fire()
            assertTrue(before.cancelled)
            assertEquals(SCOPE, platform.live.single().exact)
            assertEquals(LinkState.Lost, link.state)
        }
        platform.timers.last().fire()

        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state)
        assertTrue(platform.live.isEmpty())
        assertEquals(SCOPE, platform.stored?.accessPoint)
        assertEquals(2 + MAX_REARMS, platform.registered.size)
    }

    @Test
    fun `the interval passing while Wi-Fi is off does nothing`() {
        val reconnect = loseConnectedScope()
        reconnect.events.onWifiDisabled()

        platform.timers.single().fire()

        assertEquals(listOf(reconnect), platform.live)
        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
    }

    @Test
    fun `releasing stops the interval`() {
        loseConnectedScope()
        val timer = platform.timers.single()

        link.release()

        assertTrue(timer.cancelled)
    }

    @Test
    fun `a failing request to get a lost network back is logged and leaves Lost without passing through Idle`() {
        connectThroughDialog()
        platform.failNextRequest = IllegalStateException("too many requests")
        published.clear()

        events().onLost(Net(1))

        assertEquals(listOf<LinkState<Net>>(LinkState.Lost), published)
        assertTrue(platform.live.isEmpty())
        assertEquals("too many requests", logged.single().message)

        link.connect()
        assertEquals(1, platform.live.size)
    }

    @Test
    fun `a request for a lost network that ends without one goes Unavailable and keeps the pair`() {
        connectThroughDialog()
        events().onLost(Net(1))

        events().onUnavailable()

        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state)
        assertEquals(SCOPE, platform.stored?.accessPoint)
    }

    @Test
    fun `connect asks for a remembered access point exactly, with a time limit`() {
        val link = linkKnowingScope()

        link.connect()

        val request = platform.registered.single()
        assertEquals(SCOPE, request.exact)
        assertEquals(EXACT_CONNECT_TIMEOUT, request.giveUpAfter)
        assertEquals(LinkState.Searching, link.state)
    }

    @Test
    fun `connect without a remembered access point asks for any scope with no time limit`() {
        link.connect()

        val request = platform.registered.single()
        assertNull(request.exact)
        assertNull(request.giveUpAfter)
    }

    @Test
    fun `an unconfirmed pair whose exact connect finds nothing is forgotten and not learned again`() {
        val link = linkKnowingScope(confirmed = false)
        link.connect()
        events().onUnavailable()

        assertEquals(LinkState.Unavailable(Reason.NotFound), link.state)
        assertNull(platform.stored)

        link.connect()
        assertEquals("scope", platform.registered.last().kind)
        events().onAvailable(Net(1))
        platform.identified(Net(1), SCOPE)
        assertNull(platform.stored)

        val other = ScopeAccessPoint("Suear-2c2c", "44:73:07:00:00:01")
        platform.identified(Net(1), other)
        assertEquals(other, platform.stored?.accessPoint)
    }

    @Test
    fun `a confirmed pair whose exact connect finds nothing is kept, and only the next connect uses the dialog`() {
        val link = linkKnowingScope(confirmed = true)
        link.connect()
        events().onUnavailable()

        assertEquals(KnownScope(SCOPE, approved = true, confirmed = true), platform.stored)

        link.connect()
        assertEquals("scope", platform.registered.last().kind)
        events().onUnavailable()

        link.connect()
        assertEquals("exact", platform.registered.last().kind)
    }

    @Test
    fun `a hold request that ends keeps the remembered access point`() {
        link.adopt(Net(5), SCOPE)

        events().onUnavailable()

        assertEquals(SCOPE, platform.stored?.accessPoint)
    }

    @Test
    fun `release keeps the remembered access point for the next connect`() {
        link.adopt(Net(5), SCOPE)
        link.release()

        link.connect()

        assertEquals(SCOPE, platform.registered.last().exact)
    }

    @Test
    fun `a joined network whose hold request is refused is not probed`() {
        platform.current = CurrentWifi(Net(7), "\"Suear-1b0b\"")
        platform.failNextRequest = SecurityException("CHANGE_NETWORK_STATE")

        link.connect()

        assertTrue(platform.identifying.isEmpty())
    }

    @Test
    fun `an exact request ending after the camera named another pair leaves that pair alone`() {
        val link = linkKnowingScope(confirmed = false)
        link.connect()
        events().onAvailable(Net(1))
        val other = ScopeAccessPoint("Suear-2c2c", "44:73:07:00:00:01")
        platform.identified(Net(1), other)

        events().onUnavailable()

        assertEquals(other, platform.stored?.accessPoint)
    }

    @Test
    fun `the interval passing after the reconnect connected changes nothing`() {
        val reconnect = loseConnectedScope()
        reconnect.events.onAvailable(Net(2))

        platform.timers.single().fire()

        assertEquals(LinkState.Connected(Net(2), null), link.state)
        assertEquals(listOf(reconnect), platform.live)
    }

    @Test
    fun `the reconnect ending because Wi-Fi went off, before the broadcast says so, still comes back with Wi-Fi`() {
        val reconnect = loseConnectedScope()
        platform.wifiEnabled = false

        reconnect.events.onUnavailable()
        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
        reconnect.events.onWifiDisabled()
        link.connect()
        assertEquals(listOf(reconnect), platform.live)

        platform.wifiEnabled = true
        reconnect.events.onWifiEnabled()

        assertEquals(LinkState.Lost, link.state)
        assertEquals(SCOPE, platform.live.single().exact)
        assertTrue(reconnect.cancelled)
    }

    @Test
    fun `a dialog request that ended with Wi-Fi off does not turn into a reconnect when Wi-Fi comes back`() {
        platform.stored = KnownScope(SCOPE, approved = true, confirmed = true)
        val link = newLink()
        link.connect()
        platform.timers.clear()
        platform.wifiEnabled = false
        events().onUnavailable()
        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)

        platform.wifiEnabled = true
        events().onWifiEnabled()

        assertEquals(LinkState.Unavailable(Reason.WifiOff), link.state)
        assertEquals(1, platform.registered.size)
    }

    @Test
    fun `Wi-Fi going off and on twice while Lost comes back each time`() {
        val first = loseConnectedScope()
        first.events.onWifiDisabled()
        first.events.onWifiEnabled()
        val second = platform.live.single()

        second.events.onWifiEnabled()
        assertEquals(listOf(second), platform.live)

        second.events.onWifiDisabled()
        second.events.onWifiEnabled()
        assertTrue(second.cancelled)
        assertEquals(LinkState.Lost, link.state)
        assertEquals(SCOPE, platform.live.single().exact)
    }
}
