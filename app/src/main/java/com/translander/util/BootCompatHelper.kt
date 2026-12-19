package com.translander.util

import android.os.Build

/**
 * Centralizes API level checks for starting foreground services (FGS) at boot.
 *
 * The floating mic normally does not need any of this: when the accessibility
 * service is enabled, the button is an accessibility overlay owned by
 * TextInjectionService, which the system binds by itself after boot. The rules
 * below only matter for the fallback FloatingMicService (accessibility service
 * off) and for AudioMonitorService.
 *
 * | Android | API   | `microphone` FGS started from BOOT_COMPLETED                      |
 * |---------|-------|-------------------------------------------------------------------|
 * | 8 - 10  | 26-29 | Starts and can record                                             |
 * | 11 - 13 | 30-33 | Starts, but gets NO microphone access (while-in-use restriction)  |
 * | 14+     | 34+   | Throws ForegroundServiceStartNotAllowedException / SecurityException |
 *
 * `specialUse` (AudioMonitorService) is not a while-in-use type and is not in the
 * Android 15 list of types that BOOT_COMPLETED receivers may not start
 * (dataSync, camera, mediaPlayback, phoneCall, mediaProjection, microphone).
 * BOOT_COMPLETED and MY_PACKAGE_REPLACED are documented exemptions from the
 * Android 12 background FGS start restriction.
 *
 * @see <a href="https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start">FGS Background Start Restrictions</a>
 * @see <a href="https://developer.android.com/about/versions/15/behavior-changes-15#fgs-boot-completed">Android 15 BOOT_COMPLETED FGS restrictions</a>
 */
object BootCompatHelper {
    /**
     * Whether a `microphone` FGS (FloatingMicService) started from
     * BOOT_COMPLETED would actually be able to record. Since Android 11 a
     * foreground service started while the app is in the background does not
     * get microphone access, so from API 30 on a user tap is required.
     */
    val canStartMicrophoneFgsFromBoot: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.R

    /**
     * Whether a `specialUse` FGS (AudioMonitorService) can be started from
     * BOOT_COMPLETED. Callers still catch failures and fall back to a
     * notification in case a future Android release tightens this.
     */
    const val canStartSpecialUseFgsFromBoot: Boolean = true
}
