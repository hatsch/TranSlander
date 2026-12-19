package com.translander.service

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.view.WindowManager
import android.os.Build
import android.os.PowerManager
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.translander.R
import com.translander.TranslanderApp
import com.translander.asr.AudioRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class TextInjectionService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recorderMutex = Mutex()
    private var audioRecorder: AudioRecorder? = null
    private var recordingJob: Job? = null
    private val isRecording = AtomicBoolean(false)

    private var accessibilityButtonCallback: AccessibilityButtonController.AccessibilityButtonCallback? = null

    // Floating mic button, shown as an accessibility overlay while enabled in settings
    private var floatingMic: FloatingMicButton? = null
    private var floatingMicJob: Job? = null
    private var hiddenForKeyguard = false
    private var screenReceiver: BroadcastReceiver? = null
    private var unlockWatchJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Accessibility service connected")

        // Register accessibility button callback
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            accessibilityButtonCallback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
                override fun onClicked(controller: AccessibilityButtonController) {
                    Log.i(TAG, "Accessibility button clicked")
                    toggleRecording()
                }

                override fun onAvailabilityChanged(controller: AccessibilityButtonController, available: Boolean) {
                    Log.i(TAG, "Accessibility button availability: $available")
                }
            }
            accessibilityButtonCallback?.let { callback ->
                accessibilityButtonController.registerAccessibilityButtonCallback(callback)
            }
        }

        // The system binds this service by itself after every boot (once the user
        // has unlocked), after app updates and after a crash. Hosting the floating
        // button here is what makes it come back without any user interaction.
        observeFloatingMicSetting()
        registerScreenReceiver()

        // Also (re)start folder monitoring if enabled. BOOT_COMPLETED normally does
        // this; here it is a fallback for devices that withhold the boot broadcast.
        // Failure is caught inside and only logged.
        TranslanderApp.instance.transcribeManager.startEnabledTriggers()
    }

    private fun observeFloatingMicSetting() {
        floatingMicJob?.cancel()
        floatingMicJob = serviceScope.launch {
            val settings = TranslanderApp.instance.settingsRepository
            combine(settings.serviceEnabled, settings.floatingButtonSize) { enabled, size -> enabled to size }
                .distinctUntilChanged()
                .collect { (enabled, size) ->
                    if (enabled) showFloatingMic(size) else removeFloatingMic()
                }
        }
    }

    private fun showFloatingMic(size: String) {
        // Take over from the fallback host, without clearing the user's setting
        if (FloatingMicService.isRunning) {
            stopService(Intent(this, FloatingMicService::class.java))
        }

        val button = floatingMic ?: FloatingMicButton(
            this,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            serviceScope
        ) { toggleRecording() }.also { floatingMic = it }

        if (!button.show(size)) {
            floatingMic = null
            return
        }
        button.setRecording(isRecording.get())
        updateFloatingMicVisibility()
    }

    private fun removeFloatingMic() {
        floatingMic?.remove()
        floatingMic = null
    }

    /**
     * An accessibility overlay is drawn above the lock screen, unlike the old
     * application overlay. Keep the previous behaviour: no button while locked.
     *
     * The state is re-read from KeyguardManager every time instead of being
     * derived from broadcasts. After a reboot the system binds this service only
     * once the user has unlocked, i.e. after USER_PRESENT was already sent, so a
     * broadcast-driven state would keep the button hidden until the next unlock.
     *
     * @param screenOff the screen just turned off: hide regardless of keyguard
     *   state, so the button never flashes on the lock screen at wake-up.
     */
    private fun updateFloatingMicVisibility(screenOff: Boolean = false) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val locked = screenOff || keyguard?.isKeyguardLocked == true
        hiddenForKeyguard = locked
        floatingMic?.setHidden(locked)

        // Backstop while the screen is on and the device is locked: re-check until
        // unlocked, in case an unlock event was missed or arrived out of order.
        // Stops as soon as the device is unlocked or the screen turns off.
        unlockWatchJob?.cancel()
        unlockWatchJob = null
        val screenOn = getSystemService(PowerManager::class.java)?.isInteractive != false
        if (locked && !screenOff && screenOn && floatingMic != null) {
            unlockWatchJob = serviceScope.launch {
                while (keyguard?.isKeyguardLocked == true) {
                    delay(UNLOCK_POLL_MS)
                    // SCREEN_OFF cancels this job; this also stops it if that was missed
                    if (getSystemService(PowerManager::class.java)?.isInteractive == false) return@launch
                }
                updateFloatingMicVisibility()
            }
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> updateFloatingMicVisibility(screenOff = true)
                    else -> updateFloatingMicVisibility()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // These are protected system broadcasts; NOT_EXPORTED still receives them.
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiver = receiver
    }

    private fun initializeRecognizer() {
        Log.i(TAG, "initializeRecognizer called")
        serviceScope.launch(Dispatchers.IO) {
            val recognizerManager = TranslanderApp.instance.recognizerManager
            val modelManager = TranslanderApp.instance.modelManager
            Log.i(TAG, "Model ready: ${modelManager.isModelReady()}, recognizer ready: ${recognizerManager.isInitialized()}")

            if (!modelManager.isModelReady()) {
                withContext(Dispatchers.Main) {
                    showToast(getString(R.string.toast_model_not_downloaded))
                }
                return@launch
            }

            if (!recognizerManager.isInitialized()) {
                val success = recognizerManager.initialize()
                withContext(Dispatchers.Main) {
                    if (success) {
                        showToast(getString(R.string.toast_voice_ready))
                    } else {
                        showToast(getString(R.string.toast_model_load_failed))
                    }
                }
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
            showToast(getString(R.string.toast_mic_required_open_app))
            return
        }

        val recognizerManager = TranslanderApp.instance.recognizerManager
        Log.i(TAG, "startRecording called, recognizer ready=${recognizerManager.isInitialized()}")

        if (!recognizerManager.isInitialized()) {
            Log.w(TAG, "Recognizer not initialized, trying to initialize")
            showToast(getString(R.string.toast_loading_model))
            initializeRecognizer()
            return
        }

        isRecording.set(true)
        // The floating button turns red; only the accessibility button needs a toast
        floatingMic?.setRecording(true) ?: showToast(getString(R.string.state_recording))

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
        floatingMic?.setRecording(false) ?: showToast(getString(R.string.state_processing))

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

    companion object {
        private const val TAG = "TextInjectionService"
        private const val UNLOCK_POLL_MS = 500L
        @Volatile
        var instance: TextInjectionService? = null
            private set

        fun isEnabled(): Boolean = instance != null

        /**
         * Whether the user has this accessibility service switched on in system
         * settings. Unlike [isEnabled] this does not depend on the service already
         * being connected in this process, so it is safe to use at boot.
         */
        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val me = ComponentName(context, TextInjectionService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }

    private suspend fun transcribeAudio(audioData: ShortArray) {
        Log.i(TAG, "transcribeAudio called with ${audioData.size} samples")
        val result = TranslanderApp.instance.recognizerManager.transcribe(audioData)
        Log.i(TAG, "Transcription result: '$result'")

        if (!result.isNullOrBlank()) {
            withContext(Dispatchers.Main) {
                injectText(result)
            }
        } else {
            withContext(Dispatchers.Main) {
                showToast(getString(R.string.toast_no_speech))
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We don't need to process events, just inject text.
        // Safety net in case the unlock broadcast was missed: the user is clearly
        // interacting with an app, so re-check whether the button may show again.
        if (hiddenForKeyguard && floatingMic != null) {
            updateFloatingMicVisibility()
        }
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        super.onDestroy()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            accessibilityButtonCallback?.let { callback ->
                accessibilityButtonController.unregisterAccessibilityButtonCallback(callback)
            }
        }
        screenReceiver?.let {
            try { unregisterReceiver(it) } catch (_: IllegalArgumentException) {}
        }
        screenReceiver = null
        unlockWatchJob?.cancel()
        removeFloatingMic()
        recordingJob?.cancel()
        // Note: Not using mutex here since we're shutting down and coroutine scope is being cancelled
        audioRecorder?.release()
        audioRecorder = null
        serviceScope.cancel()
        instance = null
    }

    fun injectText(text: String) {
        Log.i(TAG, "injectText called with: $text")
        val focusedNode = findFocusedEditText()
        if (focusedNode != null) {
            Log.i(TAG, "Found focused node, injecting text")
            insertTextIntoNode(focusedNode, text)
        } else {
            Log.w(TAG, "No focused text field found, copying to clipboard")
            showToast(getString(R.string.toast_no_field_clipboard))
            copyToClipboard(text)
        }
    }

    private fun findFocusedEditText(): AccessibilityNodeInfo? {
        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            Log.w(TAG, "rootInActiveWindow is null")
            return null
        }

        // First try to find input-focused editable node
        val inputFocused = rootNode.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocused != null && inputFocused.isEditable) {
            Log.i(TAG, "Found input-focused editable node")
            return inputFocused
        }

        // Fallback to searching the tree
        return findFocusedNode(rootNode)
    }

    private fun findFocusedNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused && node.isEditable) {
            Log.i(TAG, "Found focused editable node: ${node.className}")
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findFocusedNode(child)
            if (result != null) {
                return result
            }
        }
        return null
    }

    private fun insertTextIntoNode(node: AccessibilityNodeInfo, text: String) {
        // Get current text - but check if it's just placeholder/hint text
        val rawText = node.text?.toString() ?: ""
        val hintText = node.hintText?.toString() ?: ""

        // If current text equals hint text, field is empty (showing placeholder)
        val currentText = if (rawText == hintText || rawText.isEmpty()) "" else rawText

        Log.d(TAG, "Current text: '$currentText', hint: '$hintText', raw: '$rawText'")

        // Try to get selection/cursor position
        val selectionStart = if (node.textSelectionStart >= 0 && currentText.isNotEmpty())
            node.textSelectionStart else currentText.length
        val selectionEnd = if (node.textSelectionEnd >= 0 && currentText.isNotEmpty())
            node.textSelectionEnd else selectionStart

        // Build new text with insertion
        val newText = if (currentText.isEmpty()) {
            text  // Just set the text directly if field is empty
        } else {
            StringBuilder(currentText)
                .replace(selectionStart, selectionEnd, text)
                .toString()
        }

        // Try ACTION_SET_TEXT first
        val arguments = Bundle()
        arguments.putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
            newText
        )
        val setTextSuccess = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        Log.d(TAG, "ACTION_SET_TEXT result: $setTextSuccess")

        // If ACTION_SET_TEXT failed or isn't supported, try clipboard paste fallback
        if (!setTextSuccess) {
            Log.d(TAG, "ACTION_SET_TEXT failed, trying clipboard paste fallback")
            tryClipboardPaste(node, text)
            return
        }

        // Move cursor to end of inserted text
        val newCursorPosition = if (currentText.isEmpty()) text.length else selectionStart + text.length
        val selectionArgs = Bundle()
        selectionArgs.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursorPosition)
        selectionArgs.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursorPosition)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
    }

    private fun tryClipboardPaste(node: AccessibilityNodeInfo, text: String) {
        // Save current clipboard content
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val oldClip = clipboard.primaryClip

        // Set our text to clipboard
        val clip = android.content.ClipData.newPlainText("Transcription", text)
        clipboard.setPrimaryClip(clip)

        // Try to paste
        val pasteSuccess = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        Log.d(TAG, "ACTION_PASTE result: $pasteSuccess")

        // Restore old clipboard after a short delay
        if (oldClip != null) {
            serviceScope.launch {
                delay(500)
                clipboard.setPrimaryClip(oldClip)
            }
        }

        if (!pasteSuccess) {
            showToast(getString(R.string.toast_copied_clipboard_paste))
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = android.content.ClipData.newPlainText("Transcription", text)
        clipboard.setPrimaryClip(clip)
    }

    fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
