# MangaPop measurement protocol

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

## Browser content and scroll regressions

The app changes are pinned at [681824af](https://github.com/Raad-Abujabal/MangaPop/commit/681824af3a716f80b38a5b24c8f826282ba7909d). [The test workflow](https://github.com/Raad-Abujabal/MangaPop/actions/runs/52602004729) builds the release variant and runs it on API 34. [Scroll Lab packaging](https://github.com/Raad-Abujabal/MangaPop/actions/runs/52603680997) changes the launcher name and application ID in a disposable checkout. The app sources are unchanged between those commits.

- Run the `VisionRequestSlotTest` class under `testDebugUnitTest`. Its loopback test uses a real OkHttp POST with a 92,000-byte synthetic body and a local 1,200 ms header delay. Three notifications 200 ms apart refer to identical pixels. Five alternating pairs compare cancellation on each hint with one verified handoff path. The five baseline trials made 20 requests and had a median completion time of 1,812 ms. The candidate made 5 requests with a median of 1,243 ms. The 31.4% reduction applies to this notification pattern on loopback. The fixture does not exercise Android capture, real credentials or provider inference.
- In `RepeatedPageTest`, a two-bubble bitmap moves by 280 px in both directions. Only one bubble remains unchanged. Check its translated position, its cavity, the transparent pixels at the other position and rejection of a single changed source pixel. The separate 168 px test concerns a whole page moving between solid margins. Neither test sends a screenshot anywhere.
- When grouping `MangaPopPerf` records, `vision_join origin_page` points to the page that owns the network request. Count network records across all generations including the superseded one. A joined generation can report zero newly created calls. Track `scroll_prepare`, `scroll_verify` and `scroll_preview` separately. A carried bubble is not a fresh translation. `settle_refresh changed=1` means the provider received a later frame. No raw screenshots, provider responses or API keys belong in a report.
- For a physical retest, compare matched runs on the same reader with the same page sequence and network. Separate fixed pages, completed scrolling gestures, continuous scrolling, exact returns and new requests. Confirm burst cancellation, alignment and readability by hand before promoting a build.

All 92 unit tests and 26 Android tests passed in the linked run. On the API 34 emulator the unchanged bubble returned on 20 of 20 moves. No changed bubble was carried over. Median verification plus bitmap drawing took 5.065 ms (P95 5.497 ms), excluding capture and provider time. The general OCR fixtures matched 88 of 96 lines in both arms. Japanese at 54 px accounted for the eight misses in each arm. Real-device latency and live translation quality remain unmeasured in this run.
