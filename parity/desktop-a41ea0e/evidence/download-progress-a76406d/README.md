# Download progress parity evidence — a76406d

Windows implementation commit: `a76406d` (real-time download progress).
Android reference commit: `6d1f1847` (`feat(download): show real-time download progress across song menus and lists`, #150).
Reference desktop baseline: `a41ea0e1e1fa69fb543d827b853fe3aff5420951`.

## Ported behavior

- New `MeloXDownloadProgressFormat.kt`: fraction, binary byte/speed formatting and the
  `speed · received / expected` detail string, with the preparing fallback.
- NetEase store: initial progress publish, 64 KiB / 120 ms throttle, final forced publish
  before the temporary file is committed, aggregate speed, and Compose-state error text.
- Provider store: `MeloXProviderActiveDownload`, immediate preparing entry, resume-aware
  publisher, aggregate speed, and cleanup in `remove()` and the job `finally`.
- `PluginDownloadTransfer.run`: `onProgress(received, total)` callback that includes the
  resume offset and the final length.
- Desktop and mobile song menus: active downloads show percentage plus detail and a cancel
  action; paused downloads show percentage plus detail and resume/cancel actions.
- Download lists: thin 2 dp progress bars, active detail rows, paused section in the mobile
  downloads page, and provider active rows in both layouts.

## Scope notes

- Android's collection-detail batch download and Sonify download page have no Windows
  equivalent surface yet.
- Provider search rows start downloads by swipe; progress is shown on the downloads page,
  not inline in the search row.
- Real-account credentialed transfers, native window input and pixel parity remain external
  acceptance items.

## Tests — 2026-12-09, D: drive

- `:shared:desktopTest`: 696 tests, 0 failures, 0 errors, 0 skipped (168 result files).
- `:desktop:desktopTest`: 22 tests, 0 failures, 0 errors, 6 conditional skips.
- Focused `melox.download.*` tests: passed, including the new formatter tests and a plugin
  transfer test that verifies progress from a 3-byte resume offset through the final length.
- `:desktop:desktopJar`: 200,964,651 bytes, built 12:51:35.

## Desktop layout replay

Fresh isolated homes; `controls`/`reload` and `restore`/`reload-current` share one home per
pair. The capture tool now seeds `onboarding_completed=true` for layout modes that start
after onboarding, plus `general_desktop_layout=false` for `controls`, `restore` and
`lyrics-light`; `home-*` and `cold-controls` keep the runtime Desktop default (`true`).
This is test-fixture state only and does not change production defaults.

| mode | scenes | assertions |
|---|---:|---:|
| controls | 29 | 68 |
| reload | 7 | 6 |
| restore | 8 | 15 |
| reload-current | 5 | 6 |
| home-dark | 3 | 8 |
| home-light | 3 | 8 |
| lyrics-light | 12 | 15 |
| cold-controls | 23 | 41 |

## Independent readback

```
python tools/verify_desktop_layout_capture.py desktop/build/parity-download --require-cold-controls --output desktop/build/verification/desktop-layout-download.json
{"status": "PASSED", "replays": 8, "scenes": 90, "assertions": 167}
```

`desktop-layout.json` in this directory is the verifier output. Scene geometry, PCM bytes,
spectra and home pairing are re-read independently from the capture artifacts.
