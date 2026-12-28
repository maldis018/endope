package dev.aldis.endope.viewer.snapshot

import android.app.Application
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory

/** Keeps the [SnapshotCamera] across configuration changes, so a save started before the tablet turned still lands. */
internal class SnapshotViewModel(taker: SnapshotTaker) : ViewModel() {
    val camera = SnapshotCamera(taker, viewModelScope)

    companion object {
        val Factory = viewModelFactory {
            initializer {
                val application = this[APPLICATION_KEY] as Application
                SnapshotViewModel(
                    SnapshotTaker(
                        renderer = BitmapSnapshotRenderer,
                        writer = MediaStoreSnapshotWriter(application.contentResolver),
                        log = { message, error -> Log.w("Snapshots", message, error) },
                    ),
                )
            }
        }
    }
}
