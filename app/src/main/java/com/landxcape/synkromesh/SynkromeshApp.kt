package com.landxcape.synkromesh

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import org.osmdroid.config.Configuration
import java.io.File

@HiltAndroidApp
class SynkromeshApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val osmConfig = Configuration.getInstance()
        osmConfig.userAgentValue = "Synkromesh/${BuildConfig.VERSION_NAME}"
        val osmBaseDir = File(cacheDir, "osmdroid").apply {
            if (!exists()) mkdirs()
        }
        val tileCacheDir = File(osmBaseDir, "tiles").apply {
            if (!exists()) mkdirs()
        }
        osmConfig.osmdroidBasePath = osmBaseDir
        osmConfig.osmdroidTileCache = tileCacheDir
        osmConfig.tileFileSystemCacheMaxBytes = 100L * 1024L * 1024L
    }
}
