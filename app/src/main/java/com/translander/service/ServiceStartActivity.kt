package com.translander.service

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.translander.TranslanderApp
import com.translander.settings.SettingsActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Invisible (translucent) trampoline activity behind the "tap to start"
 * notification. One tap starts whatever could not be started in the background.
 *
 * It is only needed when the accessibility service is not enabled, because then
 * the floating mic runs in FloatingMicService, a `microphone` foreground service.
 * Such a service only gets microphone access if it is started while the app is
 * visible, so the services are started from onResume() and the activity finishes
 * only after the foreground service is up.
 */
class ServiceStartActivity : ComponentActivity() {

    companion object {
        private const val TAG = "ServiceStartActivity"
        private const val FGS_START_TIMEOUT_MS = 3000L
    }

    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        started = savedInstanceState?.getBoolean("started") ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("started", started)
    }

    override fun onResume() {
        super.onResume()
        if (started) {
            finish()
            return
        }
        started = true

        val app = TranslanderApp.instance
        lifecycleScope.launch {
            try {
                // Dismiss first: a service that fails to start re-posts the alert
                app.serviceAlertNotification.dismiss()

                val serviceEnabled = app.settingsRepository.serviceEnabled.first()
                val audioMonitorEnabled = app.settingsRepository.audioMonitorEnabled.first()

                if (audioMonitorEnabled) {
                    Log.i(TAG, "Starting AudioMonitorService via TranscribeManager")
                    app.transcribeManager.setAudioMonitorEnabled(true)
                }

                if (serviceEnabled && !TextInjectionService.isEnabledInSettings(this@ServiceStartActivity)) {
                    if (FloatingMicService.isNeeded(this@ServiceStartActivity)) {
                        Log.i(TAG, "Starting FloatingMicService")
                        startForegroundService(Intent(this@ServiceStartActivity, FloatingMicService::class.java))
                        // Stay resumed until startForeground() has run in the service
                        withTimeoutOrNull(FGS_START_TIMEOUT_MS) {
                            while (!FloatingMicService.isRunning) delay(50)
                        }
                    } else {
                        // Neither accessibility service nor overlay permission:
                        // the user has to fix the setup in the app.
                        startActivity(Intent(this@ServiceStartActivity, SettingsActivity::class.java))
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start services", e)
            } finally {
                finish()
            }
        }
    }
}
