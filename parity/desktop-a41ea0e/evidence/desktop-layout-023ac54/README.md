# Desktop layout replay evidence — 023ac54

Windows implementation commit: `023ac54` (startup tab-restore fix; fixture pinned to current layout).
Reference desktop baseline: `a41ea0e1e1fa69fb543d827b853fe3aff5420951`.

## Replays

Run on 2026-12-09 with the production offscreen entry point and real Compose pointer events:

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

Each mode used its own isolated home; `controls`/`reload` shared the persisted home that ends with
Desktop layout on, and `restore`/`reload-current` shared the home that ends in the current layout.
`cold-controls` started a fresh JVM directly in Desktop layout already on.

## Independent readback

```
python tools/verify_desktop_layout_capture.py desktop/build/parity --require-cold-controls --output desktop/build/verification/desktop-layout.json
{"status": "PASSED", "replays": 8, "scenes": 90, "assertions": 167}
```

`desktop-layout.json` in this directory is that output. The verifier recounts scene/step pairs and
assertions, checks source geometry for the sidebar/bottom player/inspectors, hashes PCM output,
checks frame counts, RMS and the strongest test frequency, and verifies persisted-home pairing.

## Scope

This is Windows implementation replay and software PCM evidence. Native-window pointer input,
physical speaker output, real accounts and pixel comparison against macOS frames remain separate
acceptance items.
