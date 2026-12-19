package com.translander.service

import android.app.Service
import android.util.Log
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.WindowManager
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.translander.R
import com.translander.TranslanderApp
import com.translander.asr.AudioRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fallback host for the floating mic button, used only while the accessibility
 * service ([TextInjectionService]) is NOT enabled. When it is enabled, the button
 * is an accessibility overlay owned by that service, which the system brings back
 * by itself after every reboot, and this foreground service is not started at all.
 *
 * This host needs the overlay permission and a `microphone` foreground service, and
 * a microphone FGS only gets microphone access if it was started while the app was
 * visible (Android 11+). So after a reboot it needs one tap on a notification.
 */
class FloatingMicService : Service() {

    companion object {
        private const val TAG = "FloatingMicService"
        const val ACTION_STOP = "at.webformat.translander.STOP_SERVICE"

        /**
         * Whether this fallback host is the one that has to show the button:
         * the accessibility service is not enabled and overlays are permitted.
         */
        fun isNeeded(context: android.content.Context): Boolean =
            !TextInjectionService.isEnabledInSettings(context) && Settings.canDrawOverlays(context)

        @Volatile
        var isRunning = false
            private set
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recorderMutex = Mutex()

    private var floatingMic: FloatingMicButton? = null

    private var audioRecorder: AudioRecorder? = null
    private var recordingJob: Job? = null

    private val isRecording = AtomicBoolean(false)
    private var isIntentionalStop = false

    override fun onCreate() {
        super.onCreate()

        // Check overlay permission before setting up floating view. If the
        // accessibility service is connected it shows the button itself.
        if (!Settings.canDrawOverlays(this) || TextInjectionService.instance != null) {
            stopSelf()
            return
        }

        setupFloatingView()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // If restarted by system (intent is null), don't restart - user must explicitly enable
        if (intent == null) {
            Log.i(TAG, "Service restarted by system, stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                isIntentionalStop = true
                stopSelf()
                return START_NOT_STICKY
            }
        }

        try {
            val notification = TranslanderApp.instance.buildServiceNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(TranslanderApp.NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(TranslanderApp.NOTIFICATION_ID, notification)
            }
            isRunning = true
            TranslanderApp.instance.updateServiceNotification()
            // Dismiss any failure notification from previous boot attempt
            getSystemService(android.app.NotificationManager::class.java)
                ?.cancel(TranslanderApp.SERVICE_ALERT_NOTIFICATION_ID)
        } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
            // Android 14+ blocks microphone FGS from BOOT_COMPLETED or background
            Log.w(TAG, "Cannot start foreground service from boot/background", e)
            showFailureNotification()
            stopSelf()
            return START_NOT_STICKY
        } catch (e: SecurityException) {
            // Missing RECORD_AUDIO permission for microphone FGS type
            Log.w(TAG, "Missing permission for foreground service", e)
            showFailureNotification()
            stopSelf()
            return START_NOT_STICKY
        } catch (e: IllegalStateException) {
            // Race condition: app went to background before startForeground completed
            Log.w(TAG, "Cannot start foreground service, app in background", e)
            showFailureNotification()
            stopSelf()
            return START_NOT_STICKY
        }
        if (floatingMic == null) {
            // No button was added in onCreate (accessibility service owns it, or
            // no overlay permission). startForeground() had to be called first to
            // honour the startForegroundService() contract.
            stopSelf()
        }
        return START_NOT_STICKY  // Don't auto-restart
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        // Only sync preference to false if intentionally stopped (not restarting for size change)
        if (isIntentionalStop) {
            TranslanderApp.instance.applicationScope.launch {
                TranslanderApp.instance.settingsRepository.setServiceEnabled(false)
            }
        }
        recordingJob?.cancel()
        // Note: Not using mutex here since we're shutting down and coroutine scope is being cancelled
        audioRecorder?.release()
        audioRecorder = null
        floatingMic?.remove()
        floatingMic = null
        serviceScope.cancel()
        TranslanderApp.instance.updateServiceNotification()
    }

    private fun setupFloatingView() {
        val button = FloatingMicButton(
            this,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            serviceScope
        ) { toggleRecording() }
        floatingMic = button

        // Default size first so the window exists synchronously, then the saved size
        if (!button.show(com.translander.settings.SettingsRepository.BUTTON_SIZE_MEDIUM)) {
            floatingMic = null
            return
        }
        serviceScope.launch {
            val size = TranslanderApp.instance.settingsRepository.floatingButtonSize.first()
            button.show(size)
        }
    }

    private fun initializeRecognizer() {
        Log.i(TAG, "initializeRecognizer called")
        serviceScope.launch(Dispatchers.IO) {
            val recognizerManager = TranslanderApp.instance.recognizerManager
            val modelManager = TranslanderApp.instance.modelManager
            Log.i(TAG, "Model ready: ${modelManager.isModelReady()}, recognizer ready: ${recognizerManager.isInitialized()}")

            if (modelManager.isModelReady() && !recognizerManager.isInitialized()) {
                val success = recognizerManager.initialize()
                Log.i(TAG, "Recognizer initialization: $success")
            }
        }
    }

    private fun toggleRecording() {
        Log.i(TAG, "toggleRecording called, isRecording=${isRecording.get()}")
        if (isRecording.get()) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        // Check mic permission first
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Microphone permission not granted")
            android.widget.Toast.makeText(this, getString(R.string.toast_mic_required), android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val recognizerManager = TranslanderApp.instance.recognizerManager
        Log.i(TAG, "startRecording called, recognizer ready=${recognizerManager.isInitialized()}")

        if (!recognizerManager.isInitialized()) {
            Log.w(TAG, "Recognizer not initialized, trying to load")
            TextInjectionService.instance?.showToast(getString(R.string.toast_loading_model))
                ?: android.widget.Toast.makeText(this, getString(R.string.toast_loading_model), android.widget.Toast.LENGTH_SHORT).show()
            initializeRecognizer()
            return
        }

        isRecording.set(true)
        updateMicButtonState()

        recordingJob = serviceScope.launch(Dispatchers.IO) {
            val recorder = recorderMutex.withLock {
                AudioRecorder().also { audioRecorder = it }
            }
            Log.i(TAG, "Starting audio recording")
            recorder.startRecording()
        }
    }

    private fun stopRecording() {
        Log.i(TAG, "stopRecording called")
        isRecording.set(false)
        updateMicButtonState()

        recordingJob?.cancel()

        serviceScope.launch(Dispatchers.IO) {
            val audioData = recorderMutex.withLock {
                val data = audioRecorder?.stopRecording()
                audioRecorder?.release()
                audioRecorder = null
                data
            }

            Log.i(TAG, "Audio data size: ${audioData?.size ?: 0}")
            if (audioData != null && audioData.isNotEmpty()) {
                transcribeAudio(audioData)
            } else {
                withContext(Dispatchers.Main) {
                    showToast(getString(R.string.toast_no_speech))
                }
            }
        }
    }

    private suspend fun transcribeAudio(audioData: ShortArray) {
        Log.i(TAG, "transcribeAudio called with ${audioData.size} samples")
        val result = TranslanderApp.instance.recognizerManager.transcribe(audioData)
        Log.i(TAG, "Transcription result: '$result'")

        withContext(Dispatchers.Main) {
            if (!result.isNullOrBlank()) {
                injectText(result)
            } else {
                showToast(getString(R.string.toast_no_speech))
            }
        }
    }

    private fun injectText(text: String) {
        Log.i(TAG, "injectText called with: '$text'")
        val injectionService = TextInjectionService.instance
        Log.i(TAG, "TextInjectionService.instance is ${if (injectionService != null) "available" else "null"}")
        if (injectionService != null) {
            injectionService.injectText(text)
        } else {
            Log.w(TAG, "No injection service, falling back to clipboard")
            copyToClipboard(text)
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("Transcription", text)
        clipboard.setPrimaryClip(clip)
        TextInjectionService.instance?.showToast(getString(R.string.toast_copied, text))
            ?: android.widget.Toast.makeText(this, getString(R.string.toast_copied, text), android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun updateMicButtonState() {
        floatingMic?.setRecording(isRecording.get())
    }

    private fun showFailureNotification() {
        TranslanderApp.instance.serviceAlertNotification.show(R.string.service_start_floating_mic)
    }


    private fun showToast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }
}
