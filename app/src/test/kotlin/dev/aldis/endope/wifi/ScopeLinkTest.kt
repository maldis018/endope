package dev.aldis.endope.wifi

import dev.aldis.endope.wifi.ScopeNetwork.Reason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val NEARBY = "android.permission.NEARBY_WIFI_DEVICES"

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

    inner class Request(val kind: String, val events: LinkEvents<Net>) : Registration {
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

    override fun requestScope(events: LinkEvents<Net>) = register("scope", events)

    override fun holdWifi(events: LinkEvents<Net>) = register("hold", events)

    private fun register(kind: String, events: LinkEvents<Net>): Registration {
        failNextRequest?.let {
            failNextRequest = null
            throw it
        }
        onRegister(events)
        return Request(kind, events).also { registered += it }
    }
}

class ScopeLinkTest {
    private val platform = FakePlatform()
    private val published = mutableListOf<LinkState<Net>>()
    private val link = ScopeLink(platform, sdkInt = 36) { published += it }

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

        assertTrue(link.adopt(Net(5), "Suear-1b0b"))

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
}
