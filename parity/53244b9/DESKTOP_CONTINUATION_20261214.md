# Desktop migration continuation — 2026-12-14

## Scope

Desktop only. `parity/desktop-a41ea0e/MATRIX.md` remains the sole desktop UI
baseline. This record does not claim mobile UI parity, native-window parity,
physical speaker acceptance, or pixel-perfect parity against Android captures.

## Verified increments

- `8e15623` ports AutoMix defaults and confidence options, offline analysis
  gating, and full-track download rejection for preview-only results.
- `3ff2296` unifies downloaded lyrics, provider download/playback resolution,
  download concurrency, local-file policy, and download UI gating.
- `232d2b9` ports font-scope preference behavior and lyric timing behavior.
- `4e1d5be` corrects the song-actions replay for the actual desktop layout.
  The old 427×924 viewport compressed the fixed desktop sidebar/player layout;
  the desktop player and menu replay now uses 1024×768 and asserts the desktop
  popup tags. Mobile-only sheet assertions were removed rather than treating
  them as desktop behavior.
- `2f7b22a` adds a real local-favorite persistence check through the desktop
  song menu, including an independent-JVM reload and reset.
- `77486b1` aligns the compact desktop lyrics focus row with the a41ea0e source
  geometry: measured row top at 69.734375dp (clamped to the viewport) and
  39dp paragraph spacing. The lyrics replay now asserts the measured top.
- `efa5d85` adds the a41ea0e full-player lyric viewport mask: transparent at
  the top, opaque by 8%, held through 86%, then fading at the bottom. Compact
  inspector lyrics remain unmasked, matching the source branch.
- `cdc39e0` applies the a41ea0e per-character lift profile to timed lyric
  glyphs: 2dp in compact lyrics and 3dp in Now Playing, with source character
  grouping and the existing 320ms lift continuation. This override is
  desktop-local and does not change shared/Android rendering.
- `bfb5648` applies the source's 0.98 deselected-line scale and line-change
  spring (mass 1, stiffness 100, damping 18; Compose damping ratio 0.9) to the
  desktop lyric profile, leaving other lyric surfaces' settings untouched.
- `a459b0e` applies source annotation typography to desktop lyrics: romanization
  coefficient 0.46 and translation coefficient 0.46 compact / 0.57 full size,
  retaining the 13pt minimum and using the same values for focus-row height
  estimation.
- `540d128` adds the source's deselected/selected lyric opacity endpoints
  (0.4→1.0) and selected upcoming opacity (0.5), without changing the legacy
  distance/dim behavior outside the desktop source profile.
- `3e7ce24` preserves TTML background-vocal records in the local cached lyric
  JSON; old cache entries still decode with an empty accompaniment list.
  `LocalMusicLyricsPersistenceTest` verifies a parser → disk cache → repository
  reload round trip, including timed syllables and duet alignment.
- `6c28242` expands the lyrics replay fixture to timed TTML with romanization,
  Chinese translations and background vocals, and exercises the desktop
  annotation/accompaniment typography profile.
- `19d657d` matches background-vocal styling: 0.63 font coefficient, 15dp
  spacing on the lyric-facing edge, and 0.9 scale for non-current vocal rows.
- `bdedf29` adds hover-driven desktop bottom-player progress expansion, elapsed
  and remaining time labels, metadata blur, and collapse on pointer exit.
- `dd2ef4c` adds the source's bottom-artwork hover affordance: 1.18× scale,
  dimmed artwork and expand glyph, with state reset after pointer exit.
- `3bf2c1a` adds immediate mouse drag-reordering for upcoming Desktop queue
  entries while retaining stable entry IDs and the current-track boundary.
- `a4f7f01` exposes the player quality detail and audio-output panel from the
  desktop song menu, with replay coverage for opening and closing both panels.

The code increments above are committed and pushed. Dynamic-source live-account
401/403/410 recovery, OAuth refresh, network switching, and native-window
acceptance remain pending user-side verification; see `COMPLETION_LOG.md`.

## Verification on 2026-12-14

- `:desktop:compileKotlinDesktop`, `:shared:desktopTest`, and
  `:desktop:desktopTest`: successful. XML results: 706 shared tests (0 failures,
  0 errors, 0 skipped) and 28 desktop tests (0 failures, 0 errors, 6 skipped).
- Desktop layout replay with the full TTML lyric fixture, player progress/artwork
  hover and queue reorder: 8 modes, 100 scenes, 181 assertions passed. The set
  covers controls, independent-process reload, layout restore, current-layout
  reload, dark/light home, lyrics-light, and cold controls.
- Song-actions desktop replay: controls and reload passed, 42 scenes and 45
  assertions total, with actual decoded PCM. The desktop popup, quality detail,
  audio-output panel, local favorite persistence/reset, and disabled local-track
  download state are asserted.
  Recognition microphone matching and two-account Listen Together are not
  exercised by this replay.
- Compact lyric focus: the measured selected-row top is within 2dp of the
  source's 69.734375dp anchor; the replay also confirms the real pointer seek
  and playback remain functional. `DesktopLyricsFocusGeometryTest` covers
  measured placement, small/oversized viewport clamping, and 2/3dp glyph-lift
  amplitude scaling, 0.98-to-1.0 line scaling, and source annotation font
  breakpoints and focus opacity endpoints. A targeted post-profile lyrics-light
  replay passed 12 scenes and 19 assertions, including parsed timed lines,
  translation records, and cached accompaniment data after reload.
- Full-player lyric viewport masking is exercised in the lyrics-light replay;
  the archived expanded-player image shows the production result. The visual
  profile still lacks the rest of the source animation phases and full
  expanded-window parity.
- Optimistic seek audit: `PlaybackCommands.seekTo` records the requested
  position before dispatching to `AudioPlayer.seekTo`; the decoder-facing
  `pendingSeekMs` is retained until decoding resumes, and
  `AudioPlayer.displayedPosition` returns the pending target while it is set.
  `PlaybackLinkTest` covers the displayed-position calculation, and the
  `lyrics-light` / `cold-controls` replays verify pointer seeking and playback
  recovery. No Windows-specific UI polling timeout was added.

Machine-readable reports and representative replay captures are in
`evidence/desktop-migration-20261214/`. Reports reference the 2026-12-14 local
capture homes under `desktop/build`; generated build directories are not
committed.

## Remaining acceptance

- Desktop pixel parity remains partial; remaining lyric visuals still require
  comparison against the a41ea0e desktop source captures.
- Real-account media recovery, OAuth refresh, and physical network-switch
  acceptance await user results in `COMPLETION_LOG.md`.
- Physical audible output, native-window plugin click, real NAS, QR/session
  login, playlist writes, and real recognition remain outside the software
  replay evidence.
- Keep mobile entry closed. Do not treat the desktop menu replay as acceptance
  of mobile sheet behavior.
