package com.translander.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import com.translander.R
import com.translander.TranslanderApp
import com.translander.service.FloatingMicService
import com.translander.service.TextInjectionService
import com.translander.transcribe.AudioMonitorService
import com.translander.util.BootCompatHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
        // BroadcastReceiver timeout is 10s, use 8s to leave margin for finish()
        private const val BOOT_TIMEOUT_MS = 8000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        // BOOT_COMPLETED is only delivered after the first unlock (the app is not
        // direct-boot aware), so the settings DataStore in credential-encrypted
        // storage is readable here. MY_PACKAGE_REPLACED covers app updates, which
        // kill the running services.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        Log.i(TAG, "${intent.action}: checking if services should start")

        val pendingResult = goAsync()

        // Use runBlocking to ensure pendingResult.finish() is called reliably
        // within the BroadcastReceiver timeout
        runBlocking {
            try {
                withTimeoutOrNull(BOOT_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        handleBootCompleted(context)
                    }
                } ?: Log.w(TAG, "Boot handling timed out")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check service enabled state", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleBootCompleted(context: Context) = coroutineScope {
        val app = TranslanderApp.instance
        // Parallel DataStore reads to minimize boot delay
        val floatingMicDeferred = async {
            withTimeoutOrNull(5000L) { app.settingsRepository.serviceEnabled.first() } ?: false
        }
        val audioMonitorDeferred = async {
            withTimeoutOrNull(5000L) { app.settingsRepository.audioMonitorEnabled.first() } ?: false
        }
        val floatingMicEnabled = floatingMicDeferred.await()
        val audioMonitorEnabled = audioMonitorDeferred.await()

        val accessibilityEnabled = TextInjectionService.isEnabledInSettings(context)
        val hasOverlayPermission = Settings.canDrawOverlays(context)

        Log.i(TAG, "floatingMicEnabled=$floatingMicEnabled, audioMonitorEnabled=$audioMonitorEnabled, " +
            "accessibility=$accessibilityEnabled, hasOverlay=$hasOverlayPermission")

        // With the accessibility service enabled, the system binds it by itself and
        // it shows the floating button as an accessibility overlay: nothing to do.
        // Only the fallback host (FloatingMicService) has to be started from here.
        var micNeedsTap = false
        if (floatingMicEnabled && !accessibilityEnabled) {
            if (hasOverlayPermission && BootCompatHelper.canStartMicrophoneFgsFromBoot) {
                Log.i(TAG, "Starting FloatingMicService")
                try {
                    context.startForegroundService(Intent(context, FloatingMicService::class.java))
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to start FloatingMicService from boot", e)
                    micNeedsTap = true
                }
            } else {
                // Android 11+: a microphone FGS started from the background gets no
                // microphone access (and is refused outright on Android 14+).
                micNeedsTap = true
            }
        }

        // AudioMonitorService uses foregroundServiceType=specialUse, which may be
        // started from BOOT_COMPLETED / MY_PACKAGE_REPLACED.
        var monitorNeedsTap = false
        if (audioMonitorEnabled && !AudioMonitorService.isRunning) {
            Log.i(TAG, "Starting AudioMonitorService")
            try {
                context.startForegroundService(Intent(context, AudioMonitorService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start AudioMonitorService from boot", e)
                monitorNeedsTap = true
            }
        }

        // If we couldn't start everything the user had enabled, show the
        // "tap to start" notification once.
        val message = when {
            micNeedsTap && monitorNeedsTap -> R.string.service_start_services
            micNeedsTap -> R.string.service_start_floating_mic
            monitorNeedsTap -> R.string.service_start_folder_monitor
            else -> null
        }
        if (message != null) {
            Log.i(TAG, "Showing tap-to-start notification for blocked services")
            app.serviceAlertNotification.show(message)
        }
    }
}
