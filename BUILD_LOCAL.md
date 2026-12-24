# Build and device validation

Requires JDK 17 and Android SDK platform/build tools 34. Do not reuse the supplied 1.4.7 APK: it does not include these changes.

Windows:
```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Linux/macOS:
```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

An update requires the same debug signing key as the installed app. Do not uninstall/clear data just to bypass a signature mismatch: that loses user settings. Use the original development machine/signing key instead.

Device acceptance: grant fresh screen-sharing consent; verify novel + manga translations, touch through the overlay, rapid scrolling, page changes without scrolling, partial network failure, rotation, stop/start, and stop sharing from Android. Check logcat for crashes and memory over an extended session. XOS can still terminate the process; a new capture session needs new consent.
