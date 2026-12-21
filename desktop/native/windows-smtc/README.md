# Windows system media transport (private QA build)

This experimental optional bridge ships with **no native module in the default build**.
Settings → Playback can opt in only when a matching ABI 3 x64 DLL from the same app JAR
is present. Consent does not persist across launches. The main app window owns the
session. Turning it off, hiding or disposing the window, or a known account/source
transition invalidates pending input. The original music playback works without it.

It uses Microsoft's [system media transport controls](https://learn.microsoft.com/en-us/windows/apps/develop/media-playback/system-media-transport-controls)
and [position request event](https://learn.microsoft.com/en-us/uwp/api/windows.media.systemmediatransportcontrols.playbackpositionchangerequested).
The OS receives just sanitized current title/artist, current status/capabilities and the
current seekable duration/position. No album art, audio, URL, file path, history, account
or provider ID is sent. Position updates reuse the current subscription; a new
occurrence, lost decoder ownership, revoked consent or incorrect bounds cannot seek.
Unknown duration leaves timeline controls unarmed. Linux/MPRIS is unchanged by the
Windows-only patch.

## Private test on Windows x64

Use a checked-out tree, a locally installed Rust 1.93.1 with Windows x64 MSVC target
and toolchain, and the Cargo.lock dependencies already in the local cache:

```powershell
cargo +1.93.1 build --manifest-path desktop/native/windows-smtc/Cargo.toml --target x86_64-pc-windows-msvc --release --offline --locked
$dll = (Resolve-Path 'desktop/native/windows-smtc/target/x86_64-pc-windows-msvc/release/melox_smtc.dll').Path
$hash = (Get-FileHash -Algorithm SHA256 $dll).Hash.ToLowerInvariant()
.\gradlew.bat :desktop:createDistributable "-PmeloxWindowsSmtcQaDll=$dll" "-PmeloxWindowsSmtcQaSha256=$hash"
```

Use the private app image (not a development class directory). Use self-generated WAVs with
harmless titles. Inspect the stock system transport after enabling the setting, then try:
play/pause, previous/next, seek at both ends, repeated copies of the same resource, a track
change during a seek, an unknown duration, rapid off–on and signed-out/source changes,
hide-to-tray/restore, stopping, and normal quit. Check no system entry or metadata survives
the app, and verify that rebuilding without the two Gradle properties omits the DLL. Keep
the private QA build separate from releases until native Windows validation passes.

GNU x64 cross-compilation and synthetic JVM/mailbox tests do not execute WinRT on Windows,
prove OS panel rendering or media keys, test an MSVC app image, or verify physical audio.
