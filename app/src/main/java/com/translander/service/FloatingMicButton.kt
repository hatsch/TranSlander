package com.translander.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import com.translander.R
import com.translander.TranslanderApp
import com.translander.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The draggable floating mic button window. It only owns the view: the host
 * decides what a tap does and tells the button whether it is recording.
 *
 * Two hosts exist:
 * - [TextInjectionService] with [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY].
 *   The system binds the accessibility service itself after every boot/unlock,
 *   so this needs no foreground service, no overlay permission and no boot receiver.
 * - [FloatingMicService] with [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY],
 *   as a fallback when the accessibility service is not enabled.
 *
 * @param context the hosting service. Its WindowManager must be used, because an
 *   accessibility overlay is only accepted with the accessibility service's window token.
 */
class FloatingMicButton(
    private val context: Context,
    private val windowType: Int,
    private val scope: CoroutineScope,
    private val onTap: () -> Unit
) {

    companion object {
        private const val TAG = "FloatingMicButton"
        private const val DEFAULT_X = 100
        private const val DEFAULT_Y = 300
        private const val TAP_SLOP_PX = 10
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var floatingView: View? = null
    private var micButton: ImageView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    val isShowing: Boolean get() = floatingView != null

    /**
     * Add the button window, or just apply [size] if it is already showing.
     * @return false if the window could not be added.
     */
    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show(size: String): Boolean {
        if (floatingView != null) {
            applySize(size)
            return true
        }

        val view = LayoutInflater.from(context).inflate(R.layout.floating_mic, null)
        val button: ImageView = view.findViewById(R.id.floating_mic_button)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = DEFAULT_X
            y = DEFAULT_Y
        }

        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            // BadTokenException / SecurityException: missing overlay permission or window token
            Log.e(TAG, "Failed to add floating mic window", e)
            return false
        }

        floatingView = view
        micButton = button
        layoutParams = params
        applySize(size)

        // Load saved position asynchronously and update layout
        scope.launch {
            val (savedX, savedY) = TranslanderApp.instance.settingsRepository.buttonPosition.first()
            if (savedX >= 0 && savedY >= 0 && floatingView === view) {
                params.x = savedX
                params.y = savedY
                updateLayout()
            }
        }

        button.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    updateLayout()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val deltaX = event.rawX - initialTouchX
                    val deltaY = event.rawY - initialTouchY
                    if (kotlin.math.abs(deltaX) < TAP_SLOP_PX && kotlin.math.abs(deltaY) < TAP_SLOP_PX) {
                        // This was a tap, not a drag
                        onTap()
                    } else {
                        // Save new position
                        scope.launch {
                            TranslanderApp.instance.settingsRepository.setButtonPosition(params.x, params.y)
                        }
                    }
                    true
                }
                else -> false
            }
        }
        return true
    }

    private fun applySize(size: String) {
        val button = micButton ?: return
        val sizeDp = when (size) {
            SettingsRepository.BUTTON_SIZE_SMALL -> 44
            SettingsRepository.BUTTON_SIZE_LARGE -> 72
            else -> 56  // MEDIUM (default)
        }
        val sizePx = (sizeDp * context.resources.displayMetrics.density).toInt()
        val params = button.layoutParams
        if (params.width != sizePx || params.height != sizePx) {
            params.width = sizePx
            params.height = sizePx
            button.layoutParams = params
        }
    }

    fun setRecording(recording: Boolean) {
        val button = micButton ?: return
        button.setImageResource(if (recording) R.drawable.ic_mic_recording else R.drawable.ic_mic)
        button.setBackgroundResource(
            if (recording) R.drawable.mic_button_recording_bg else R.drawable.mic_button_bg
        )
    }

    /** Hide or show the button without removing its window (used while the device is locked). */
    fun setHidden(hidden: Boolean) {
        floatingView?.visibility = if (hidden) View.GONE else View.VISIBLE
    }

    fun remove() {
        val view = floatingView ?: return
        floatingView = null
        micButton = null
        layoutParams = null
        try {
            windowManager.removeView(view)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove floating mic window", e)
        }
    }

    private fun updateLayout() {
        val view = floatingView ?: return
        val params = layoutParams ?: return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update floating mic layout", e)
        }
    }
}
