# MangaPop 2.2.0 (28) development build

## Reading while scrolling

- Retain one Vision upload through a debounced browser content notification. Reconnect the UI only after validating the exact screen, language, model and credential. A scroll, pause, resize or window switch cancels the previous request.
- Check for a newer frame once before sending an early scroll capture to the provider. Reuse the owned bitmap when possible. Completed page hits bypass this check.
- On Android 9 and newer, verify the pixels of a translated bubble and its surroundings at the reported scroll offset before briefly showing it again. Fresh responses take priority. Carried bubbles never enter the new page cache as final translations.
- Build MangaPop Scroll Lab as a separate package alongside the original Lab build. Both packages have temporary CI signatures. Neither requires removing another installation.

See [the repeatable checks](BENCHMARK.md#browser-content-and-scroll-regressions) for measurement details.

## Recovery and rendering

- Use native-resolution English and auto manga OCR for Vision recovery. Isolate recovery entries from ordinary OCR, Google and successful Gemini page results.
- Handle multiline server-sent events. Keep the STOP and complete-array checks. Trace the failure phase and counts without response text.
- Reflow Arabic before truncation. Show the lines that fit, preserve long-press access to the complete translation and cover source corners inside the bounds. Reuse unchanged manga layouts during streaming.
- Reduce initial silence on 128–512 KiB Vision uploads only after three validated responses in that range. Give slow connections extra time and reset the medium-size sample count on a watchdog timeout.
- Reuse a shifted page only if the entire content matches and the only difference is redistribution of identical solid margins. Move boxes and cavities together. Count up to 40 ms of Android event delivery time toward the existing content-change window.

This is a test branch. The emulator uses synthetic pages and controlled provider replies. Phone latency and translation quality need a new field run. CI signs Lab with a temporary certificate. Keep the installed app and its data if signatures differ.

# MangaPop 2.1.0 (27)

This branch targets Android 8 or newer. The Android 14 build is compiled with SDK 34. Device builds use the separate application ID `com.raad.mangatranslator.perf`. A temporary CI signing certificate is only for clean validation installs. Updating an installed test build requires its original local signing identity. Keep all signing files and provider credentials outside the repository.

## Screen translation

- Capture the newest available frame. Copy the active rows at full resolution and reuse the temporary row buffer when padding is present.
- Check an exact pixel digest, the capture session, crop, dimensions, mode, language, target and provider before reusing an overlay. Skip allocating the cropped bitmap on a completed page hit. Store at most 24 completed pages and eight OCR results in memory.
- Invalidate obsolete work on page turns, scrolling, configuration changes and visibility changes. Adapt the scroll window to the spacing of events.
- Exclude the MangaPop activity from translation and cancel its launch notice when the reader takes focus. Existing reading lists, controls and settings remain available.

## Recognition and translation

- Retain native image ownership through cancellation and close recognizers after native processing. Retry an empty automatic Latin scan with the bundled Korean and Japanese recognizers, requiring matching script evidence. Explicit language choices remain authoritative.
- Stream valid Gemini text regions in a single page request with the existing model. Keep Arabic dialogue context and order. Require a verified final array and STOP before replaying a complete streamed response. A terminal candidate can finish before the server closes its connection.
- Reuse HTTP connections, bound Google jobs, group short requests, deduplicate identical source lines and keep original indices. Split malformed delimiter responses without multiplying requests during an outage. Handle provider throttling independently.
- Preserve the existing English novel text route and the Google fallback. No offline translation model was added.

## Instrumentation

- Record stage timings with monotonic clocks, page and generation IDs, response status, byte counts and first and complete overlay draw callbacks. These metrics omit page contents, URLs, images and keys.
- Add tests for truncated streams, Arabic escaping, delayed responses, loss of connectivity, retries, pixel padding, cancellation and language fallback. Run Android 14 release instrumentation with synthetic images and controlled responses.
- See [BENCHMARK.md](BENCHMARK.md) for how measurements are defined. A real network and a device are necessary for user-facing latency comparisons.
