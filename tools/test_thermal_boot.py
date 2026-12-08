#!/usr/bin/env python3
"""Exercise hongkong boot dispatch with isolated files on host or Android shell."""

import argparse
from pathlib import Path
import subprocess

RUNNER = Path(__file__).resolve().parents[1] / "app/src/main/assets/thermal/runner.sh"

PREAMBLE = r'''
getprop() {
  case "$1" in
    ro.product.device) echo hongkong;;
    sys.boot_completed) echo 1;;
    init.svc.*) echo running;;
  esac
}
'''

FAKES = r'''
ksu_boot_available() { return 0; }
frequency_tables() { cat "$B/device-frequencies"; }
upnow() { now=40; }
discover() { :; }
readings() { :; }
cmd() { cat "$B/installed-owner"; }
start_fixture() {
  if [ -e "$B/reject-start" ]; then echo ERROR PREFLIGHT_BATTERY_LIMIT; return 1; fi
  dest="$B/sessions/$1"
  cmp "$old_dir/policy.env" "$dest/policy.env" &&
    cmp "$old_dir/original.bin" "$dest/original.bin" &&
    cmp "$old_dir/trial.bin" "$dest/trial.bin" || return 1
  [ ! -e "$dest/runtime.env" ] && [ ! -e "$dest/watch.pid" ] || return 1
  cat "$B/device-boot.id" > "$dest/boot.id"
  echo active > "$dest/phase"
  echo "$1" > "$B/current"
  echo started >> "$B/starts"
}
'''

CHECKS = r'''
runner() { sh "$PULSE_BOOT_TEST/runner.sh" "$@"; }
assert() { [ "$1" = "$2" ] || { echo "FAIL $3: '$1' != '$2'"; exit 1; }; }
setup() {
  work="$PULSE_BOOT_TEST/$1"; export work
  D="$work/sessions/100"
  mkdir -p "$D"
  echo 100 > "$work/current"
  echo "$2" > "$D/boot.id"
  echo active > "$D/phase"
  echo 1 > "$D/start.uptime"
  echo boot-new > "$work/device-boot.id"
  echo 'package:dev.pulse.monitor uid:10284' > "$work/installed-owner"
  printf 'verified tables\n' > "$work/device-frequencies"
  cp "$work/device-frequencies" "$D/frequency.tables"
  printf 'original\n' > "$D/original.bin"
  printf 'trial\n' > "$D/trial.bin"
  cat > "$D/policy.env" <<EOF
battery_limit=450
body_limit=52000
cpu_limit=0
body_mode=performance
duration=$3
resume_boot=$4
cap0=3744000
cap3=4032000
cap6=4704000
owner_uid=10284
mode=fullmax
trial_hash=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
trial_cipher_hash=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
EOF
}
setup same boot-new 0 0
assert "$(runner set-resume 1)" 'OK UPDATED' hook_enabled
[ -x "$work/hook" ] && grep -q -- 'nsenter -t 1 -m --' "$work/hook"
runner boot
[ ! -e "$work/starts" ]
assert "$(runner set-resume 0)" 'OK UPDATED' hook_disabled
[ ! -e "$work/hook" ]
grep -qx resume_boot=0 "$D/policy.env"

setup cross-boot boot-old 0 1
printf '#!/system/bin/sh\n' > "$work/hook"; chmod 700 "$work/hook"
runner reconcile | grep -qx state=boot_pending
assert "$(cat "$D/phase")" active observer_does_not_retire
printf 'initial_balance=99\n' > "$D/runtime.env"; printf '1234\n' > "$D/watch.pid"
runner boot
assert "$(cat "$D/phase")" restored old_session_retired
next=$(cat "$work/current")
assert "$(cat "$work/sessions/$next/boot.parent")" 100 boot_parent
runner boot
assert "$(cat "$work/starts")" started duplicate_boot_no_restart

if [ -x /system/bin/flock ]; then
  setup racing boot-old 0 1
  runner boot & first=$!
  runner boot & second=$!
  wait "$first"; wait "$second"
  assert "$(cat "$work/starts")" started concurrent_boot_no_restart
fi

setup stopped boot-old 0 1
printf '#!/system/bin/sh\n' > "$work/hook"; chmod 700 "$work/hook"
runner stop
runner boot
assert "$(cat "$D/reason")" MANUAL user_stop
[ ! -e "$work/hook" ] && [ ! -e "$work/starts" ]

setup paused boot-old 0 1
echo thermal_paused > "$D/phase"
runner boot
assert "$(cat "$D/phase")" restored paused_stays_factory
[ ! -e "$work/starts" ]

setup opted-out boot-old 0 0
runner boot
assert "$(cat "$D/reason")" REBOOT_RECOVERY opts_out
[ ! -e "$work/starts" ]

setup missing-hook boot-old 0 1
runner reconcile | grep -qx reason=BOOT_HOOK_MISSED
assert "$(cat "$D/phase")" active missing_hook_read_only

setup timed boot-new 300 0
assert "$(runner set-resume 1)" 'OK SAVED' timed_session_cannot_change
grep -qx resume_boot=0 "$D/policy.env"
[ ! -e "$work/hook" ]

setup changed boot-old 0 1
echo changed > "$work/device-frequencies"
if runner boot; then exit 1; fi
assert "$(cat "$D/reason")" FIRMWARE_CHANGED frequency_table_changed
[ ! -e "$work/starts" ]

setup removed boot-old 0 1
echo 'package:dev.pulse.monitor.other uid:10284' > "$work/installed-owner"
runner boot
assert "$(cat "$D/reason")" APP_REMOVED other_package_rejected
[ ! -e "$work/starts" ]

setup rejected boot-old 0 1
touch "$work/reject-start"
if runner boot; then exit 1; fi
assert "$(cat "$D/reason")" BOOT_RECHECK_FAILED preflight_refusal
[ ! -e "$work/starts" ]

printf '%s\n' 'PASS: hook toggle, same boot, boot/status race, fresh session, duplicate boot, stop, thermal pause, timed policy, CPU table, app ownership and thermal preflight refusal'
'''


def script() -> str:
    runner = RUNNER.read_text(encoding="utf-8")
    edits = {
        "B=/data/adb/pulse-thermal": 'B=$work\n[ -d "$B" ] || exit 99',
        "SELF=$B/runner.sh": "SELF=$PULSE_BOOT_TEST/runner.sh",
        "HOOK=/data/adb/boot-completed.d/70-pulse-thermal.sh": "HOOK=$B/hook",
        "/proc/sys/kernel/random/boot_id": '"$B/device-boot.id"',
        '/system/bin/sh "$SELF" start "$next" boot': 'start_fixture "$next"',
        "\ncommand=$1\n": FAKES + "\ncommand=$1\n",
    }
    for old, new in edits.items():
        if old not in runner:
            raise RuntimeError(f"Runner no longer matches test fixture: {old}")
        runner = runner.replace(old, new)
    return (
        'set -e\nPULSE_BOOT_TEST=$(mktemp -d "${TMPDIR:-/tmp}/pulse-boot.XXXXXX")\n'
        "export PULSE_BOOT_TEST\ntrap 'rm -rf \"$PULSE_BOOT_TEST\"' EXIT\n"
        'cat > "$PULSE_BOOT_TEST/runner.sh" <<\'PULSE_RUNNER\'\n'
        + PREAMBLE + runner + "\nPULSE_RUNNER\n" + CHECKS
    )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--shell", default="/bin/sh")
    parser.add_argument("--adb")
    parser.add_argument("--serial")
    args = parser.parse_args()
    test = script().encode("utf-8")
    subprocess.run([args.shell, "-s"], input=test, check=True)
    if args.adb:
        device = [args.adb] + (["-s", args.serial] if args.serial else [])
        subprocess.run(device + ["shell", "-T", "TMPDIR=/data/local/tmp /system/bin/sh -s"], input=test, check=True)


if __name__ == "__main__":
    main()
