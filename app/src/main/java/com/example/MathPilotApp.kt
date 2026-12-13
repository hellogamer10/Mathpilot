package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import com.example.data.HistoryRepository
import com.example.data.SettingsRepository
import com.example.scanner.ScannerSessionRepository

/**
 * Lightweight Application container without DI framework reflection overhead.
 * Releases transient buffers when the OS signals memory pressure on 2 GB RAM devices.
 */
class MathPilotApp : Application() {

    val settingsRepository: SettingsRepository by lazy { SettingsRepository(this) }
    val historyRepository: HistoryRepository by lazy { HistoryRepository(this) }
    val scannerSessionRepository: ScannerSessionRepository by lazy { ScannerSessionRepository() }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            scannerSessionRepository.trimTransientState()
        }
    }
}
