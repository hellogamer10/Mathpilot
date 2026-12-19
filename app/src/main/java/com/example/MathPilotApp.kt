package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import com.example.data.HistoryRepository
import com.example.data.SettingsRepository
import com.example.knowledge.AiProviderManager
import com.example.scanner.ScannerSessionRepository
import com.example.security.SecureKeyStore
import com.example.updater.AppUpdateManager

/**
 * Lightweight Application container without DI framework reflection overhead.
 * Releases transient buffers when the OS signals memory pressure on 2 GB RAM devices.
 */
class MathPilotApp : Application() {

    val settingsRepository: SettingsRepository by lazy { SettingsRepository(this) }
    val historyRepository: HistoryRepository by lazy { HistoryRepository(this) }
    val scannerSessionRepository: ScannerSessionRepository by lazy { ScannerSessionRepository() }
    val secureKeyStore: SecureKeyStore by lazy { SecureKeyStore(this) }
    val aiProviderManager: AiProviderManager by lazy { AiProviderManager(secureKeyStore) }
    val appUpdateManager: AppUpdateManager by lazy { AppUpdateManager(this) }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            scannerSessionRepository.trimTransientState()
        }
    }
}
