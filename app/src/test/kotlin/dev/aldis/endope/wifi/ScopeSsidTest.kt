package dev.aldis.endope.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val NEARBY = "android.permission.NEARBY_WIFI_DEVICES"
private const val FINE = "android.permission.ACCESS_FINE_LOCATION"
private const val COARSE = "android.permission.ACCESS_COARSE_LOCATION"
private const val LOCAL = "android.permission.ACCESS_LOCAL_NETWORK"

class ScopeSsidTest {
    @Test
    fun `normalizeSsid strips the quotes WifiInfo puts around a UTF-8 name`() {
        assertEquals("Suear-1A2B", normalizeSsid("\"Suear-1A2B\""))
    }

    @Test
    fun `normalizeSsid treats the unknown marker, null, empty and a bare pair of quotes as unknown`() {
        assertNull(normalizeSsid(UNKNOWN_SSID))
        assertNull(normalizeSsid(null))
        assertNull(normalizeSsid(""))
        assertNull(normalizeSsid("\"\""))
    }

    @Test
    fun `normalizeSsid keeps an unquoted name and a name with only one quote as they are`() {
        assertEquals("Suear-1A2B", normalizeSsid("Suear-1A2B"))
        assertEquals("\"Suear-1A2B", normalizeSsid("\"Suear-1A2B"))
        assertEquals("\"", normalizeSsid("\""))
    }

    @Test
    fun `isScopeSsid needs the exact Suear- prefix`() {
        assertTrue(isScopeSsid("Suear-1A2B"))
        assertFalse(isScopeSsid("suear-1A2B"))
        assertFalse(isScopeSsid("Suear1A2B"))
        assertFalse(isScopeSsid("My Suear-1A2B"))
        assertFalse(isScopeSsid(null))
    }

    @Test
    fun `a quoted scope name matches only after normalizing`() {
        assertFalse(isScopeSsid("\"Suear-1A2B\""))
        assertTrue(isScopeSsid(normalizeSsid("\"Suear-1A2B\"")))
    }

    @Test
    fun `specifierPermissions picks nearby devices from API 33 and location below`() {
        assertEquals(listOf(FINE), specifierPermissions(29))
        assertEquals(listOf(FINE), specifierPermissions(30))
        assertEquals(listOf(FINE, COARSE), specifierPermissions(31))
        assertEquals(listOf(FINE, COARSE), specifierPermissions(32))
        assertEquals(listOf(NEARBY), specifierPermissions(33))
        assertEquals(listOf(NEARBY), specifierPermissions(36))
    }

    @Test
    fun `missingSpecifierPermissions is empty once the gating permission is granted`() {
        assertEquals(emptyList(), missingSpecifierPermissions(36) { it == NEARBY })
        assertEquals(emptyList(), missingSpecifierPermissions(32) { it == FINE })
    }

    @Test
    fun `missingSpecifierPermissions asks for fine and coarse again when only coarse was granted`() {
        assertEquals(listOf(FINE, COARSE), missingSpecifierPermissions(31) { it == COARSE })
    }

    @Test
    fun `missingSpecifierPermissions ignores permissions of other API levels`() {
        assertEquals(listOf(NEARBY), missingSpecifierPermissions(33) { it == FINE })
        assertEquals(listOf(FINE), missingSpecifierPermissions(29) { it == NEARBY })
    }

    @Test
    fun `the local network permission is only asked for from API 37`() {
        assertNull(localNetworkPermission(29))
        assertNull(localNetworkPermission(36))
        assertEquals(LOCAL, localNetworkPermission(37))
        assertEquals(LOCAL, localNetworkPermission(38))
    }

    @Test
    fun `local traffic counts as denied only from API 37 without the permission`() {
        assertFalse(localNetworkDenied(36) { false })
        assertTrue(localNetworkDenied(37) { it == NEARBY })
        assertFalse(localNetworkDenied(37) { it == LOCAL })
    }

    @Test
    fun `missingScopePermissions adds the local network permission to what joining needs`() {
        assertEquals(listOf(NEARBY, LOCAL), missingScopePermissions(37, joined = false) { false })
        assertEquals(listOf(LOCAL), missingScopePermissions(37, joined = false) { it == NEARBY })
        assertEquals(listOf(NEARBY), missingScopePermissions(37, joined = false) { it == LOCAL })
        assertEquals(emptyList(), missingScopePermissions(37, joined = false) { true })
        assertEquals(listOf(LOCAL), missingScopePermissions(37, joined = true) { false })
    }

    @Test
    fun `missingScopePermissions below API 37 is what joining needs, and nothing once joined`() {
        assertEquals(listOf(NEARBY), missingScopePermissions(36, joined = false) { false })
        assertEquals(listOf(FINE), missingScopePermissions(29, joined = false) { false })
        assertEquals(emptyList(), missingScopePermissions(36, joined = false) { it == NEARBY })
        assertEquals(emptyList(), missingScopePermissions(36, joined = true) { false })
    }
}
