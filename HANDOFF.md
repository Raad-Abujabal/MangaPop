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
