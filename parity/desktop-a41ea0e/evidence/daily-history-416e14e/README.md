# Daily-history replay evidence — 416e14e

`416e14e` seeds generated archives through the production `DailyHistoryStore`, then replays the real
`MeloXDesktopDailyHistory` composable with real Compose pointer events.

Command:

```
python tools/capture_desktop_daily_history.py replay desktop/build/parity/daily-history-home desktop/build/parity/daily-history
PASS Desktop daily history replay: 14 scenes / 10 assertions
```

The replay covers opening Settings → Daily recommendation history, today's archived date, previous
month paging, an unarchived date, opening the archived playlist, back navigation, and the neutral
empty-month hint. `capture.json`, `steps.txt`, `expect.txt` and the generated `manifest.json` are
included here.

The generated archive contains no account data: it uses the anonymous account key and three
generated songs. Screenshots stay in the build artifact directory.
