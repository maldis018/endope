package dev.aldis.endope

import android.content.Intent

/** Release builds always talk to the scope at its own address; nothing can override it. */
@Suppress("UnusedReceiverParameter")
internal fun Intent.cameraHostOverride(): String? = null
