# MangaPop 2.1.0 measurement protocol

Use only synthetic pages in a dedicated test window. Keep the original application and signing identity. Never clear application storage, disable the phone's network or modify accounts for this test.

## Build and validation

Build with JDK 17, Android SDK 34 and build-tools 34.0.0.

```sh
bash gradlew --no-daemon -PdeviceBuild=true testDebugUnitTest assembleDebug assembleRelease assembleReleaseAndroidTest
```

This branch's GitHub Actions workflow checks the Gradle wrapper digest, verifies the package and non-debuggable manifest, runs JVM tests and exercises the release with its matching test runner on an API 34 emulator. A CI APK is not signed with the private installation key of a physical test device. Never uninstall a user's application to work around a signature mismatch.

## Physical device

1. Use the same viewport, brightness, language, crop, mode and model. Keep provider credentials in the device's settings. Let browser download notices and animations finish first.
2. Run `python3 benchmark/serve.py > shown.csv` and `adb reverse tcp:17938 tcp:17938`. Alternatively serve the same fixture on the device's loopback interface. The test page has no third-party resources.
3. Collect `adb logcat -v epoch -s MangaPopPerf:I` in a fresh file. Use one process per measurement series. Authorize capture and open `http://127.0.0.1:17938/mp` in the reader browser. With the right edge advance from page 0 through 9. Return down to 0 with the left edge and perform two quick upward swipes and one slower swipe. Wait for each page to finish, fail or time out. Test continuous gestures separately.
4. Correlate page and device time from the most recent page show or scroll end event with the overlay draw logged on the device. Group by process and generation, keeping cancelled generations separate. Never count an error or a missing final draw as zero. Inspect positions, meaning and duplicates on the synthetic pages. Stop screen sharing when finished. Remove only this test's ADB reverse mapping if created.
5. Report sample counts, mean, median and nearest-rank P95. Keep fresh pages, returns, cold startup, failures, and swipes separate. Repeat in interleaved runs to control for network drift.

`detect` starts at the most recent accessibility signal. It includes scheduling and stabilization. `capture` includes frame acquisition and image preparation. `image_prep` includes the digest. `network` includes connection, transfer and service latency. `wait_headers` runs from request completion to response headers. A streaming `draw_first` can precede the final response. `render_submit` measures submission to the view. `draw_complete` is the overlay drawing callback, not the physical display scanout. These intervals overlap and must not be added.

Bundled OCR is exercised with synthetic lines in English, Japanese and Korean at 54 and 28 pixels. The optional Google comparison sends only the fixed fixture strings. With a matching APK and runner on a dedicated Android test device, use `adb shell am instrument -w -e online yes com.raad.mangatranslator.perf.test/androidx.test.runner.AndroidJUnitRunner`. The opt-in network test can consume provider quota. Read only the `MPDevice` log tag and verify that accessibility is connected after instrumentation.
