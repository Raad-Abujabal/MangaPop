# MangaPop 2.0.1

This build is based on the available 1.8 source. Its simplified interface is reconstructed using the supplied 2.0 APK as a visual reference; it is not the original 2.0 source and does not reproduce every 2.0 change. The debug application ID ends in `.diagnostics` so it updates the previous diagnostic installation without touching a separately installed original application.

In novel mode with English selected and a configured Gemini key, the experimental pipeline first runs local OCR and sends recognized text to Gemini. If this attempt fails or takes more than five seconds, the existing Vision path is tried. Other modes retain the previous path. Replies must contain the correct number of non-empty translations; successful results are cached. Existing free translation also uses its previous cache and parallel fallback.

## Validation

- Android device: Infinix X6853, Android 16. The diagnostic package was installed alongside the existing 2.0 package.
- Unit tests: 45 passed locally, including two new mocked Gemini-text tests. One additional local cancellation test is not present on this branch because automated review blocked uploading its existing test file.
- Sample free-translation run: capture 23 ms, local OCR 672 ms, text translation 1,864 ms, pipeline 2,850 ms. A later sample after an update was 1,776 ms overall, but cache and page conditions were not controlled, so the numbers do not establish an improvement.
- One rate-limit response (HTTP 429) was observed from the free translation service. Gemini with a real key, equivalent before/after trials, multilingual accuracy and extended scroll stability remain unverified.
- Device debug logs use the `MangaPopPerf` tag for stage durations. `render_submit` measures submission to the renderer, not display scanout.

## Text route backoff experiment

After a text-only Gemini request fails or reaches its five-second deadline, the text route is temporarily skipped for 30 seconds and the existing Vision path is attempted instead. This avoids repeating the same waiting period on every new frame, but does not shorten the first timeout and can use Vision more often. Cancellation caused by a new screen is not counted as a failure.

The updated build passed 47 local unit tests. On-device sample Gemini-text runs took 2,660 ms and 1,942 ms overall, with different content/cache state. No text timeout occurred in that short device session, so the backoff branch was verified by unit tests only; the samples do not establish an improvement versus the previous build.

## Version 2.0.1 check

This version aligns the launcher icon with the in-app book logo and changes the displayed version; it does not modify translation algorithms. The installed previous build recorded a single 4,295 ms run and the 2.0.1 build a single 2,161 ms run. The OCR warm-up, page state and caching were not controlled, so those samples cannot establish that 2.0.1 is faster. The updated app was installed over the existing diagnostic package without clearing its data, and its launcher icon and visible version were checked on-device.

The reading tab now provides separate user-editable Arabic and English site lists. They are stored in the diagnostic app's own preferences, start empty, and are not automatically copied from the original 2.0 installation. Links open in the device's chosen browser. Older site code and bundled defaults remain in the project but are not shown in these new lists. Do not treat this build as a replacement for the user's 2.0 installation.
