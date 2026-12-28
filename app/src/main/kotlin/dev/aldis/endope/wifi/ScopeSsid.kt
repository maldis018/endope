package dev.aldis.endope.wifi

import android.Manifest
import android.annotation.SuppressLint

/** Every Suear scope's access point is named `Suear-` followed by an id (docs/protocol.md "Network"). */
internal const val SCOPE_SSID_PREFIX = "Suear-"

/** What `WifiInfo.getSSID()` returns when there is no Wi-Fi connection or the app may not read the SSID. */
internal const val UNKNOWN_SSID = "<unknown ssid>"

/**
 * The plain network name from an SSID as `WifiInfo.getSSID()` reports it, or null when it is unknown. Android wraps
 * names that decode as UTF-8 in double quotes and reports others as bare hex digits, which are returned as they are.
 */
internal fun normalizeSsid(reported: String?): String? {
    if (reported.isNullOrEmpty() || reported == UNKNOWN_SSID) return null
    val name = if (reported.length >= 2 && reported.startsWith('"') && reported.endsWith('"')) {
        reported.substring(1, reported.length - 1)
    } else {
        reported
    }
    return name.ifEmpty { null }
}

/** True when the network name (already normalized) is a scope's. */
internal fun isScopeSsid(name: String?): Boolean = name != null && name.startsWith(SCOPE_SSID_PREFIX)

/**
 * The runtime permissions a `WifiNetworkSpecifier` request needs on this API level. API 33 and up: nearby Wi-Fi
 * devices. API 31 and 32: fine location, which Android only grants when coarse is asked for in the same request.
 * API 29 and 30: fine location.
 */
// NEARBY_WIFI_DEVICES is a string constant copied into the app, and it is only returned on API 33 and up.
@SuppressLint("InlinedApi")
internal fun specifierPermissions(sdkInt: Int): List<String> = when {
    sdkInt >= 33 -> listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    sdkInt >= 31 -> listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
}

/**
 * The permissions to ask for before a specifier request, or an empty list when the one that matters is granted. Only
 * the first permission of [specifierPermissions] gates the request: coarse location on its own (the user picked
 * "approximate") is not enough, so both are asked for again.
 */
internal fun missingSpecifierPermissions(sdkInt: Int, isGranted: (String) -> Boolean): List<String> {
    val needed = specifierPermissions(sdkInt)
    return if (isGranted(needed.first())) emptyList() else needed
}

/**
 * The runtime permission that traffic to a local address needs on this API level, or null when there is none. From API
 * 37 Android drops the local traffic of an app that targets 37 and lacks ACCESS_LOCAL_NETWORK: UDP sends fail with
 * EPERM and nothing is received. Older versions don't know the permission and never grant it, so it must not be asked
 * for there.
 */
// ACCESS_LOCAL_NETWORK is a string constant copied into the app, and it is only returned on API 37 and up.
@SuppressLint("InlinedApi")
internal fun localNetworkPermission(sdkInt: Int): String? =
    if (sdkInt >= 37) Manifest.permission.ACCESS_LOCAL_NETWORK else null

/** True when the app's traffic to the scope is blocked for want of [localNetworkPermission]. */
internal fun localNetworkDenied(sdkInt: Int, isGranted: (String) -> Boolean): Boolean =
    localNetworkPermission(sdkInt)?.let { !isGranted(it) } ?: false

/**
 * The runtime permissions still to ask for before the scope can be used: those for joining its network, unless the
 * phone has [joined] it already, and the one for talking to it.
 */
internal fun missingScopePermissions(sdkInt: Int, joined: Boolean, isGranted: (String) -> Boolean): List<String> =
    (if (joined) emptyList() else missingSpecifierPermissions(sdkInt, isGranted)) +
        listOfNotNull(localNetworkPermission(sdkInt)?.takeUnless(isGranted))
