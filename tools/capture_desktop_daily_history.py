#!/usr/bin/env python3
"""Replay the production Desktop daily-recommendation history against a generated archive.

The archive is written by the real production DailyHistoryStore through a dedicated
javaexec task, then the replay opens the real Settings entry and checks the calendar,
month paging, the neutral empty-month hint and the date preview. No account data or
fake provider state is injected.
"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

mode, home, output = sys.argv[1:4]
assert mode in ("replay", "replay-light", "replay-zh")
repo = Path(__file__).resolve().parents[1]
home, output = Path(home).resolve(), Path(output).resolve()
output.mkdir(parents=True, exist_ok=True)
home.mkdir(parents=True, exist_ok=True)
seed = output / "seed"
seed.mkdir(exist_ok=True)

gradle = os.environ.get("MELOX_GRADLE") or shutil.which("gradle")
assert gradle, "Set MELOX_GRADLE"
property_flag = "-Pmelox.dailyHistorySeed=" + str(seed)
with (output / "seed.log").open("w", encoding="utf-8") as log:
    seeded = subprocess.run([gradle, ":desktop:seedDailyHistory", "--no-daemon", "--console=plain", property_flag],
        cwd=repo, stdout=log, stderr=subprocess.STDOUT)
if seeded.returncode:
    print("\n".join((output / "seed.log").read_text(encoding="utf-8", errors="replace").splitlines()[-40:]))
    raise SystemExit(seeded.returncode)
manifest = json.loads((seed / "manifest.json").read_text(encoding="utf-8"))
today, previous = manifest["today"], manifest["previous_month"]

steps = [
    "open-history:tap@settings-open-dailyhistory",
    "history:wait@400",
    f"today-date:tap@daily-history-calendar-date:{today}",
    "today-preview:wait@300",
]
checks = {
    "open-history": ["tag:desktop-daily-history", "tag:daily-history-calendar"],
    "today-date": ["absent:daily-history-empty-month"],
    "today-preview": ["tag:daily-history-open-playlist"],
}
if previous:
    key = previous["date"]
    steps += [
        "previous-month:tap@daily-history-previous-month",
        f"previous-date:tap@daily-history-calendar-date:{key}",
        "previous-preview:wait@300",
        "open-playlist:tap@daily-history-open-playlist",
        "playlist:wait@300",
        "back:tap@desktop-collection-back",
    ]
    checks["previous-date"] = ["absent:daily-history-empty-month"]
    checks["previous-preview"] = ["tag:daily-history-open-playlist"]
    checks["open-playlist"] = ["tag:desktop-daily-history-detail"]
    checks["back"] = ["tag:desktop-daily-history"]

# Two months back has no archive: the calendar keeps a neutral selection hint.
steps += ["empty-month:tap@daily-history-previous-month", "empty-month-again:tap@daily-history-previous-month",
    "empty-month-hint:wait@300"]
checks["empty-month-hint"] = ["tag:daily-history-empty-month", "absent:daily-history-open-playlist"]
(output / "steps.txt").write_text("\n".join(steps) + "\n", encoding="utf-8")
(output / "expect.txt").write_text("\n".join(f"{name}={','.join(values)}" for name, values in checks.items()) + "\n", encoding="utf-8")
args = ["--locale", "zh-CN" if mode == "replay-zh" else "en-US", "--source", "Local", "--start-tab", "Settings",
    "--theme", "Light" if mode in ("replay-light", "replay-zh") else "Dark", "--width", "1280", "--height", "900",
    "--density", "1", "--wait-ms", "1200", "--startup-wait-ms", "1200", "--daily-history-dir", str(seed),
    "--steps-file", str(output / "steps.txt"), "--expect-file", str(output / "expect.txt"), "--output", str(output)]
argfile = output / "arguments.txt"
argfile.write_text("\n".join(args) + "\n", encoding="utf-8")
with (output / "gradle.log").open("w", encoding="utf-8") as log:
    # The replay reads the argument file so Windows' non-UTF-8 child command line cannot mangle paths.
    result = subprocess.run([gradle, ":desktop:captureDailyHistory", "--no-daemon", "--console=plain",
        "-Pmelox.dailyHistoryArgsFile=" + str(argfile)], cwd=repo, stdout=log, stderr=subprocess.STDOUT)
if result.returncode:
    print("\n".join((output / "gradle.log").read_text(encoding="utf-8", errors="replace").splitlines()[-65:]))
    raise SystemExit(result.returncode)
assert "Exception in thread" not in (output / "gradle.log").read_text(encoding="utf-8", errors="replace"), \
    "Background UI exception invalidates replay"
data = json.loads((output / "capture.json").read_text(encoding="utf-8"))
assert len(data["scenes"]) == len(data["steps"]) + 1
failed = [a for scene in data["scenes"] for a in scene.get("assertions", []) if not a["passed"]]
assert not failed, f"Expectation failures: {failed[:5]}"
assert sum(len(scene.get("assertions", [])) for scene in data["scenes"]) > 0, "Replay recorded no assertions"
print(f"PASS Desktop daily history {mode}: {len(data['scenes'])} scenes / "
    f"{sum(len(scene.get('assertions', [])) for scene in data['scenes'])} assertions")
