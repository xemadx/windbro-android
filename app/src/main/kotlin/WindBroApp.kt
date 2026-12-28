package app.windbro

import android.app.Application

class WindBroApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // The Quick Settings tile mirrors the real connection state:
        // every transition asks SystemUI to re-read the tile.
        TunnelBus.onStateChanged = { BadbanTileService.requestUpdate(this) }
    }
}
