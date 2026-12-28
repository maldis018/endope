package dev.aldis.endope

import android.content.Intent

/** Intent extra naming the host of a mock camera, for example `--es camera_host 10.0.2.2` with `am start`. */
private const val EXTRA_CAMERA_HOST = "camera_host"

/** Debug builds can point the app at a mock camera; the release variant of this file always returns null. */
internal fun Intent.cameraHostOverride(): String? = getStringExtra(EXTRA_CAMERA_HOST)
