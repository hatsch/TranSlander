# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.5.0] - 2026-12-20

### Changed
- **sherpa-onnx 1.12.23 → 2.0.4, ONNX Runtime 1.17.1 → 1.32.0** (newest maintained runtime; 1.17.1 has had no patches since 2024). Transcripts are identical across runtimes. On an x86_64 host, 1.32.0 is as fast as 1.17.1 with 4+ threads; 1.28.2 (2.0.4's default) was ~50% slower, so the build pins 1.32.0. ARM speed still to be measured on a phone. Model loading is faster; peak memory on long audio is lower (160 s: 2.8 GB vs 3.7 GB). The runtime zip is checksum-verified. Release APK grows from 22.6 MB to 36.5 MB (native libs are stored uncompressed).
- Settings shows the last transcription's audio length and decode time, to compare speed on a real device.
- `build-sherpa-onnx-aar.sh` refuses a cached `sherpa-onnx-src` checkout of another version instead of silently building old sources.

### Fixed
- **Better accuracy for shared/opened audio files**: they were resampled to 16 kHz by linear interpolation without a low-pass filter, which aliased high frequencies into the speech band (Spanish "qué" became "que", "tú" became "King"). Now band-limited resampling, the same method sherpa-onnx uses.
- Audio files whose codec output differs from the container header (HE-AAC decodes to twice the sample rate) were transcribed at the wrong speed.
- Reproducible native build (F-Droid): no absolute paths or build ID in `libsherpa-onnx-jni.so`.

## [1.4.1] - 2026-12-19

### Fixed
- Model download failed with "File verification failed" on new installs: HuggingFace re-uploaded the Parakeet encoder on 2026-12-14. Downloads now come from a pinned repository revision, so later re-uploads can no longer break them. "Import from folder" accepts every published version of the model files.
- Floating button could stay hidden after the screen turned on without a lock screen (no screen lock, or within the lock delay) until the next unlock. The lock state is now re-checked instead of relying on the order of system broadcasts.

## [1.4.0] - 2026-12-19

### Changed
- **Floating mic comes back by itself after reboot and unlock.** When the accessibility service is enabled, the floating button is now an accessibility overlay owned by the accessibility service instead of a separate `microphone` foreground service. Android re-binds accessibility services on its own after every boot (once unlocked), after app updates and after crashes, so no notification tap, no overlay permission and no persistent notification are needed any more. The button is hidden while the device is locked and its size setting now applies live.
- Without the accessibility service, the floating mic still runs in the old foreground service (overlay permission required). After a reboot this mode needs one tap on the "Tap to start" notification on Android 11+ (previously the service was started at boot on Android 11–13 but could not get microphone access).
- Folder monitoring is also restarted after app updates (`MY_PACKAGE_REPLACED`) and when the accessibility service connects, not only on `BOOT_COMPLETED`.
- The floating mic toggle can always be switched off, and the overlay permission row is only shown when it is actually needed.

### Added
- Accessibility disclosure dialog explains Android's "Allow restricted settings" step for sideloaded installs.
- Settings → Accessibility Service → **Battery Optimization**: one-tap request to exempt the app from battery optimization, so background services survive reboot and standby on devices with aggressive battery management (new permission `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).

### Fixed
- Opening the app shortly after a reboot silently switched the floating mic off (the check looked at whether the model was loaded in memory instead of present on disk), so the next reboot started nothing and showed no notification.
- "Tap to start" notification: the invisible trampoline activity now stays in the foreground until the microphone foreground service has actually started, instead of finishing first.

## [1.3.1] - 2026-12-08

### Fixed
- Model download: HuggingFace re-uploaded the Parakeet v3 int8 files, so the hard-coded SHA-256 checksums in ModelManager no longer matched and new installs hit "File verification failed" around 25% of the way through the download. Update to the current HuggingFace SHAs.

## [1.3.0] - 2026-12-08

### Fixed
- Dictionary word boundary now uses Unicode `\b` via `(?U)` — correction rules containing non-ASCII letters (Köln, naïve, Straße, café) no longer silently fail to match.
- European Portuguese wording in the model import dialog (ficheiros, numa, transferência, em seguida) — thanks @jepharaujo.

### Changed
- **Privacy**: transcribed speech is stripped from release logs. ProGuard now removes Log.v/d/i in release builds at the 9+ call sites that previously wrote transcription text to logcat.
- **Backup**: the ~600 MB Parakeet model and personal `replacements.json` are excluded from Google Backup and device-to-device transfer via explicit `fullBackupContent` and `dataExtractionRules`.
- **Boot restart**: AudioMonitorService (specialUse foreground service) now auto-restarts on Android 14+. Only the floating-mic microphone FGS still requires a notification tap after reboot.
- **AudioMonitorService**: returns `START_NOT_STICKY`, guards against null-intent restarts, tighter path-traversal check.
- **Toolchain**: AGP 8.7.2 → 9.5.3, Kotlin 2.0.21 → 2.5.0, Gradle 8.12.1 → 9.9.3, Compose BOM 2024.02 → 2026.12, `compileSdk` 35 → 37, `targetSdk` 35 → 37. Updated core-ktx, appcompat, activity-compose, lifecycle, DataStore, documentfile, coroutines.
- Migrated Compose `ListItem` call sites to the Material3 1.5.0 trailing-content lambda.

### Added
- Scaffolding for a future "boost recognition" hotwords feature: `app/src/main/assets/bpe.vocab` plus `scripts/generate_bpe_vocab.py` and `scripts/parity_check_bpe_vocab.py`. The feature itself is not yet enabled — blocked on sherpa-onnx 2.0.4+ with the TDT modified-beam-search fix.

### Removed
- 26 unused `lang_*` strings (the in-app language dropdown was removed in an earlier release).
- Dead `SettingsActivity.checkAndStartService()`.

## [1.2.4] - 2026-02-07

### Fixed
- Boot notification UX: tap to start services silently via trampoline activity
- Thread safety: ReadWriteLock on native recognizer, ConcurrentHashMap for debounce jobs
- Memory: replace boxed MutableList<Short> with ShortArray chunks in AudioRecorder and AudioDecoder
- Fix text injection into wrong field (remove aggressive editable+focusable fallback)
- Fix AudioMonitorService state tracking with static isRunning flag

### Changed
- Service notification: swipeable (IMPORTANCE_MIN), no stop button
- Boot alert notification: auto-cancel on tap, IMPORTANCE_LOW
- Recording overlay adapts to system dark/light mode
- Lazy-init OkHttpClient to avoid idle thread pools
- Extract hardcoded English strings to resources
- Remove dead code in RecognizerManager.initialize()

## [1.2.3] - 2026-02-04

### Fixed
- Thread safety: use AtomicBoolean for recording state, @Volatile for singleton
- Replace deprecated onBackPressed() with OnBackPressedDispatcher
- Remove deprecated AccessibilityNodeInfo.recycle()/obtain() calls
- Fix mutex scoping and properly cancel debounce jobs
- Fix race condition in recognizer initialization

### Changed
- Use CopyOnWriteArrayList for file observers
- Replace Handler.postDelayed with coroutine delay
- Add explicit ServiceInfo type for Android 14+ foreground services
- Remove non-functional language setting
- Dismiss audio notification when closing transcription popup

## [1.2.2] - 2026-02-03

### Fixed
- Fix folder monitor 6-hour timeout on Android 15+ (switch to specialUse FGS type)
- Clean up dead code for minSdk 26 compatibility

### Changed
- Extract ServiceAlertNotification for better code organization
- Add documentation for Android 14/15/16 FGS restrictions

## [1.2.1] - 2026-02-03

### Fixed
- Harden service startup for Android 14+ boot restrictions
- Show notification when service fails to start at boot (tap to open app and restart)
- Request notification permission when enabling floating mic or folder monitor (Android 13+)

## [1.2.0] - 2026-02-02

### Added
- Import model from local folder instead of downloading over the internet
- Separate "Download model" and "Import from folder" options in UI
- Copy progress indicator ("Copying to app storage")
- User-friendly localized error messages for checksum, network, and storage errors
- Model file validation on resume and before loading
- NVIDIA Parakeet TDT CC-BY-4.0 attribution

### Fixed
- Wrap browser intent in try-catch for devices without a browser app
- Prevent UI from getting stuck if model files are deleted outside the app

## [1.1.1] - 2025-05-01

### Fixed
- Catch `UnsatisfiedLinkError` in speech recognizer initialization
- Guard foreground service startup against `IllegalStateException` on Android 12+
- Prevent `Application.onCreate()` crash if background services fail to start at boot

## [1.1.0] - 2025-04-15

### Added
- UI localization for 23 languages (Bulgarian, Croatian, Czech, Danish, Dutch, Estonian, Finnish, French, German, Greek, Hungarian, Italian, Latvian, Lithuanian, Maltese, Polish, Portuguese, Romanian, Slovak, Slovenian, Spanish, Swedish, Ukrainian)
- Store listings in German, French, Spanish, Italian, and Portuguese

### Fixed
- Language count in descriptions (25, not 26+)

## [1.0.2] - 2025-02-10

### Fixed
- Fix floating button crash when overlay permission is missing
- Overlay permission setting now always visible with tap-to-manage shortcut
- Folder monitor automatically restarts when adding or removing watched folders

## [1.0.1] - 2025-02-05

### Added
- Accessibility service disclosure dialog for Google Play compliance

### Fixed
- Fix model download source in privacy policy (HuggingFace, not GitHub)

## [1.0.0] - 2025-02-01

### Added
- Offline speech recognition using Parakeet TDT v3 model (~600MB)
- Floating microphone button (draggable overlay)
- Accessibility button support (system navigation bar)
- Voice message transcription — share audio files from WhatsApp, Signal, etc.
- Word corrections feature — fix recurring recognition errors with custom rules
- Audio monitor — watches Downloads folder for new voice messages
- Support for OPUS, AAC, OGG, M4A, MP3 audio formats
- Multi-language support (25 languages with auto-detection)
- Material 3 UI with dark/light theme support
- Keyboard integration for HeliBoard and others
- Model integrity verification with SHA256 checksums

[1.2.2]: https://github.com/hatsch/TranSlander/compare/v1.2.1...v1.2.2
[1.2.1]: https://github.com/hatsch/TranSlander/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/hatsch/TranSlander/compare/v1.1.1...v1.2.0
[1.1.1]: https://github.com/hatsch/TranSlander/compare/v1.1.0...v1.1.1
[1.1.0]: https://github.com/hatsch/TranSlander/compare/v1.0.2...v1.1.0
[1.0.2]: https://github.com/hatsch/TranSlander/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/hatsch/TranSlander/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/hatsch/TranSlander/releases/tag/v1.0.0
