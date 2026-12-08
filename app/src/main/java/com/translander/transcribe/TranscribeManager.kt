package com.translander.transcribe

import android.content.Context
import android.content.Intent
import android.util.Log
import com.translander.TranslanderApp
import com.translander.util.BootCompatHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Interface for transcription access methods.
 * Allows adding new ways to trigger transcription (Quick Settings tile, widget, etc.)
 */
interface TranscriptionTrigger {
    fun start()
    fun stop()
    val isActive: Boolean
}

/**
 * Manages all transcription access methods.
 * Currently supports:
 * - Folder monitoring (AudioMonitorService)
 *
 * Future options (documented in CLAUDE.md):
 * - Quick Settings tile
 * - Home screen widget
 * - File picker button in Settings
 */
class TranscribeManager(private val context: Context) {

    companion object {
        private const val TAG = "TranscribeManager"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val triggers = mutableListOf<TranscriptionTrigger>()

    // Audio monitor trigger wrapper
    private val audioMonitorTrigger = object : TranscriptionTrigger {
        override fun start() {
            if (AudioMonitorService.isRunning) return
            try {
                val intent = Intent(context, AudioMonitorService::class.java)
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start AudioMonitorService", e)
            }
        }

        override fun stop() {
            if (!AudioMonitorService.isRunning) return
            val intent = Intent(context, AudioMonitorService::class.java).apply {
                action = AudioMonitorService.ACTION_STOP
            }
            context.startService(intent)
        }

        override val isActive: Boolean get() = AudioMonitorService.isRunning
    }

    init {
        registerTrigger(audioMonitorTrigger)
    }

    fun registerTrigger(trigger: TranscriptionTrigger) {
        if (trigger !in triggers) {
            triggers.add(trigger)
        }
    }

    fun unregisterTrigger(trigger: TranscriptionTrigger) {
        trigger.stop()
        triggers.remove(trigger)
    }

    /**
     * Start all enabled triggers based on settings.
     * specialUse FGS (AudioMonitorService) is not in the Android 14/15 boot
     * blocklist, so it can be started directly. The service itself catches
     * ForegroundServiceStartNotAllowedException if a future Android tightens this.
     */
    fun startEnabledTriggers() {
        scope.launch {
            val settings = TranslanderApp.instance.settingsRepository
            val monitorEnabled = settings.audioMonitorEnabled.first()

            if (monitorEnabled && BootCompatHelper.canStartSpecialUseFgsFromBoot) {
                audioMonitorTrigger.start()
            }
        }
    }

    /**
     * Stop all triggers.
     */
    fun stopAll() {
        for (trigger in triggers) {
            trigger.stop()
        }
    }

    /**
     * Enable/disable the audio monitor specifically.
     */
    fun setAudioMonitorEnabled(enabled: Boolean) {
        if (enabled) {
            audioMonitorTrigger.start()
        } else {
            audioMonitorTrigger.stop()
        }
    }

    /**
     * Check if audio monitoring is currently active.
     */
    fun isAudioMonitorActive(): Boolean = audioMonitorTrigger.isActive
}
