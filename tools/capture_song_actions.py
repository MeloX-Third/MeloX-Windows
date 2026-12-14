#!/usr/bin/env python3
"""Production action-sheet pointer replay with generated real PCM and UTF-8 parameters.

Usage: capture_song_actions.py HOME OUTPUT FIXTURE_DIRECTORY [reload]
"""
import os
from pathlib import Path
import shutil
import subprocess
import sys

repo = Path(__file__).resolve().parents[1]
home, output, fixtures = map(lambda p: Path(p).resolve(), sys.argv[1:4])
reload = len(sys.argv) > 4 and sys.argv[4] == 'reload'
gradle = os.environ.get('MELOX_GRADLE') or shutil.which('gradle')
if not gradle:
    raise SystemExit('Set MELOX_GRADLE')
if not reload:
    if home.exists():
        raise SystemExit('Use a new isolated home for the controls run')
    (home / '.melox').mkdir(parents=True)
    (home / '.melox/prefs_melox_app_settings.properties').write_text('onboarding_completed=true\n', encoding='utf-8')
output.mkdir(parents=True, exist_ok=True)
steps, checks = [], []

def add(name, action, *assertions):
    steps.append(f'{name}:{action}')
    if assertions:
        checks.append(name + '=' + ','.join(assertions))

if not reload:
    add('consent', 'tap@remote-reject', 'cloud-choice:true')
add('player', 'tap@mini-player-expand', 'tag:now-playing')
add('pause', 'tap@mini-player-play-pause', 'playing:false')
if reload:
    add('favorite-persisted', 'wait@200', 'local-favorite:true')
else:
    add('favorite-initial', 'wait@200', 'local-favorite:false')
add('actions', 'tap@player-actions', 'tag:desktop-song-menu')
add('quality-open', 'tap@desktop-song-quality', 'absent:desktop-song-menu', 'tag:quality-dialog')
add('quality-close', 'escape', 'absent:quality-dialog')
add('actions-after-quality', 'tap@player-actions', 'tag:desktop-song-menu')
if reload:
    add('favorite-reset', 'tap@desktop-song-favorite', 'local-favorite:false')
else:
    add('favorite-write', 'tap@desktop-song-favorite', 'local-favorite:true')
add('actions-after-favorite', 'tap@player-actions', 'tag:desktop-song-menu')
add('output-open', 'tap@desktop-song-output', 'absent:desktop-song-menu', 'tag:lan-output-panel')
add('output-close', 'tap@lan-output-close', 'absent:lan-output-panel')
add('actions-after-output', 'tap@player-actions', 'tag:desktop-song-menu')
add('download-unavailable', 'wait@100', 'disabled:desktop-song-download')
add('menu-close', 'escape', 'absent:desktop-song-menu')
add('collapse', 'escape', 'tag:settings-root')
add('general', 'tap@settings-open-general', 'tag:settings-general')
add('font-reveal', 'reveal@setting-system_font')
if reload:
    add('font-persisted', 'wait@100', 'pref-bool:system_font:true', 'ui-font:system')
    add('font-reset', 'tap@setting-system_font', 'pref-bool:system_font:false', 'ui-font:pinned')
else:
    add('font-enable', 'tap@setting-system_font', 'pref-bool:system_font:true', 'ui-font:system')
add('general-back', 'escape', 'tag:settings-root')
steps_file, expect_file = output / 'steps.txt', output / 'expect.txt'
steps_file.write_text('\n'.join(steps) + '\n', encoding='utf-8')
expect_file.write_text('\n'.join(checks) + '\n', encoding='utf-8')
args = ['--locale', 'en-US', '--source', 'Local', '--start-tab', 'Settings', '--theme', 'Dark',
        # Keep enough room for the desktop sidebar and the 700dp bottom player.
        # At phone widths Compose measures the player body at zero width, so the
        # mini-player-expand semantic exists but cannot be tapped.
        '--width', '1024', '--height', '768', '--output', str(output), '--wait-ms', '300',
        '--startup-wait-ms', '1200', '--local-wavs', str(fixtures / 'generated-1000hz.wav'),
        '--scan-local-dir', str(fixtures), '--capture-pcm', '--steps-file', str(steps_file), '--expect-file', str(expect_file)]
argfile = output / 'arguments.txt'
argfile.write_text('\n'.join(args) + '\n', encoding='utf-8')
command = [gradle, ':desktop:captureUi', '--no-daemon', '--max-workers=1', '--console=plain',
           '-Pkotlin.compiler.execution.strategy=in-process', '-Dorg.gradle.jvmargs=-Xmx1024m -XX:+UseSerialGC',
           f'-PcaptureHome={home}', f'-PcaptureArgsFile={argfile}']
with (output / 'gradle.log').open('w', encoding='utf-8') as log:
    result = subprocess.run(command, cwd=repo, stdout=log, stderr=subprocess.STDOUT)
if result.returncode:
    print('\n'.join((output / 'gradle.log').read_text(encoding='utf-8', errors='replace').splitlines()[-70:]), file=sys.stderr)
print('song-actions', 'reload' if reload else 'controls', result.returncode)
sys.exit(result.returncode)
