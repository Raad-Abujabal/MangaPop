# Infinix session • 2026-12-30

Development only. No release or package migration. Start at the tip of perf/infinix-session-2.2.
The office device reported Android 16 (API 36). Query again before comparing another session.
The previous physical comparison ran in the same locally signed .perf.lab.device installation.
The CI key is disposable. Never uninstall a copy to resolve an update failure.

| Matched reader visits | Control | First patch |
|---|---:|---:|
| Completed visits | 22/22 | 22/22 |
| First draw from capture (median, 11 first visits) | 2230 ms | 2225 ms |
| Complete from capture (median, 11 first visits) | 2777 ms | 2775 ms |
| Gesture release to first draw (median, 10 new) | 2242 ms | 2442 ms |
| Release P95 / max (10 new, nearest rank) | 15733 ms | 3429 ms |
| Exact or verified cache returns / revisits | 7/11 | 8/11 |
| Release to cached draw (median, hits only) | 285 ms | 297 ms |
| HTTP attempts across all generations | 20 | 16 |

The control includes a long provider timeout. These short series do not establish a P95 trend.
Control is based on 2c80aef5 and the first patch on 4997dfcb. Timings from office field notes.
The separate 5165d303 cache change passed 99 JVM and 26 Android tests. Physical validation is pending.
At the last office test the manual mode had been exercised. Check the explicit pause choice before testing auto mode.
Recheck the same pages and network after the next update. Keep the phone key in the installed app only.

## Follow-up

The effective 50 ms cap bypassed the existing adaptive pause on long sequences. Respect it from the third spaced signal.
An accessibility rebind while paused must retain a pending manual tap. No change to translation model or content.
Validate with fixed input timings, then validate final draw latency and visual stability on device before promotion.

## 2027-01-01 validation checkpoint

The last tested application source is [5f266229](https://github.com/Raad-Abujabal/MangaPop/commit/5f266229fbb91d13c01b980cead89bfc636b3ed5). Keep app changes on hold until the installed Device build has a fresh physical baseline.

- [Android checks](https://github.com/Raad-Abujabal/MangaPop/actions/runs/52802540930) passed 101 JVM tests (zero skipped) and 27 tests on an API 34 emulator.
- With four fixed event spacings and 40 ms delivery age, 76 of 76 inter-event windows previously permitted a mid-gesture cache lookup. The revised schedule permitted 8 of 76. This counts deadlines, not rendered frames, API calls or measured phone latency. The longer quiet window can also delay a final cache hit. Check both effects on hardware.
- Against e67b7501 on that emulator, each build matched 88/96 OCR lines exactly. Warm OCR median was 2688.5 vs 2697 ms and P95 was 2927 vs 2831 ms (36 per build). No median speedup established. No external provider was timed.
- [Device build](https://github.com/Raad-Abujabal/MangaPop/actions/runs/52802540857) produced a distinct CI-signed Device APK. SHA-256 of lab.apk is `c8d36c57101537de5d32b9dbc6d4830367461b1bbce0fa3a10a637353e481f5b`. Its v2 certificate SHA-256 is `954638d246b2326038d9abd6cc822daa43f3a5e58dab89d7879a2c3109c3a622`. Do not use this artifact to replace the locally signed field installation.

Next physical run: record the installed package, version, public signer fingerprint, overlay grant, live scroll binding and user pause choice. Use MangaPop Pages if populated. Record gesture release and final draw separately from service signal times. Compare fresh pages, returns and burst cancellation under identical conditions. Keep raw device data and credentials out of Git. No fresh phone measurements, update or reboot-persistence verification at this checkpoint.
