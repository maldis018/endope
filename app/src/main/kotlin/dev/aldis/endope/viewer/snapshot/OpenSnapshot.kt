package dev.aldis.endope.viewer.snapshot

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri

/** Opens the saved picture at [uri] in the system viewer. False when no app can show it. */
internal fun openSnapshot(context: Context, uri: String): Boolean {
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri.toUri(), "image/jpeg")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(view)
        true
    } catch (e: ActivityNotFoundException) {
        Log.w("Snapshots", "No app opens $uri", e)
        false
    }
}
