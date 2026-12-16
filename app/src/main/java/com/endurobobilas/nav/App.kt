package com.endurobobilas.nav

import android.app.Application
import org.osmdroid.config.Configuration
import org.osmdroid.mapsforge.MapsForgeTileSource
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val cfg = Configuration.getInstance()
        cfg.load(this, getSharedPreferences("osmdroid", MODE_PRIVATE))
        cfg.userAgentValue = "EndurobobilasNav/" + BuildConfig.VERSION_NAME
        val base = File(getExternalFilesDir(null) ?: filesDir, "osmdroid")
        cfg.osmdroidBasePath = base
        cfg.osmdroidTileCache = File(base, "tiles")
        // Big tile cache: areas you have viewed online stay available offline.
        cfg.tileFileSystemCacheMaxBytes = 2L * 1024 * 1024 * 1024
        cfg.tileFileSystemCacheTrimBytes = 1800L * 1024 * 1024
        MapsForgeTileSource.createInstance(this)
    }

    companion object {
        fun gpxDir(app: android.content.Context) = File(app.filesDir, "gpx").apply { mkdirs() }
        fun mapsDir(app: android.content.Context) =
            File(app.getExternalFilesDir(null) ?: app.filesDir, "maps").apply { mkdirs() }
    }
}
