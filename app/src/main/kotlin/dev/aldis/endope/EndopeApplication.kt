package dev.aldis.endope

import android.app.Application

class EndopeApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}
