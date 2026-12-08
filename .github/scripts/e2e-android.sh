#!/usr/bin/env bash
# Emulator E2E for the CatClub + Tailscale integration.
#
# This script runs inside the reactivecircus/android-emulator-runner step on a
# throwaway `ci/tailscale-e2e` branch. It deliberately does not live on main.
#
# Covered:
#   1. Go engine unit tests + native build (previous workflow step)
#   2. `:tailscale:connectedAlphaDebugAndroidTest` - cross-process AIDL engine
#      lifecycle, SOCKS5 handshake, status JSON decode ("Invalid status payload"
#      regression guard)
#   3. Install the real app APK and launch MainActivity
#   4. Launch the Tailscale settings screen and capture its UI state
#   5. Fail on FATAL EXCEPTION / ANR / netlinkrib / "Invalid status payload"
set -uo pipefail

PKG="com.catclub.network.alpha"
MAIN_ACTIVITY="$PKG/com.github.kr328.clash.MainActivity"
TS_ACTIVITY="$PKG/com.github.kr328.clash.TailscaleActivity"

ARTIFACTS="${GITHUB_WORKSPACE:-$PWD}/e2e-artifacts"
mkdir -p "$ARTIFACTS"

FAILURES=0

fail() {
  echo "::error::$*"
  FAILURES=$((FAILURES + 1))
}

section() {
  echo
  echo "=== $* ==="
}

dump_state() {
  local tag="$1"
  adb logcat -d -b all >"$ARTIFACTS/logcat-$tag.txt" 2>/dev/null || true
  adb logcat -d -b crash >"$ARTIFACTS/crash-$tag.txt" 2>/dev/null || true
  adb shell dumpsys activity activities >"$ARTIFACTS/activities-$tag.txt" 2>/dev/null || true
  adb shell dumpsys package "$PKG" >"$ARTIFACTS/package-$tag.txt" 2>/dev/null || true
}

print_crash_traces() {
  local f
  for f in "$ARTIFACTS"/crash-*.txt "$ARTIFACTS"/logcat-*.txt; do
    [ -f "$f" ] || continue
    if grep -qE "FATAL EXCEPTION|ANR in" "$f"; then
      echo "----- crash trace from $f -----"
      grep -nE -A 60 "FATAL EXCEPTION|ANR in" "$f" || true
    fi
  done
}

app_pid() {
  adb shell pidof "$PKG" 2>/dev/null | tr -d '\r'
}

section "Build + tailscale instrumented test + app install"
if ! ./gradlew --no-daemon :tailscale:connectedAlphaDebugAndroidTest :app:installAlphaDebug; then
  echo "::error::Gradle build or :tailscale instrumented test failed"
  exit 1
fi

echo "--- connected test result summary ---"
find tailscale/build/outputs/androidTest-results -name '*.xml' -print 2>/dev/null || true
find tailscale/build/outputs/androidTest-results -name '*.xml' -exec grep -oE 'tests="[0-9]+" skipped="[0-9]+" failures="[0-9]+" errors="[0-9]+"' {} \; 2>/dev/null || true

section "Launch MainActivity"
adb shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb logcat -c || true

if ! adb shell am start -W -n "$MAIN_ACTIVITY"; then
  fail "Failed to launch MainActivity"
fi
sleep 20

if [ -z "$(app_pid)" ]; then
  fail "Main process is not alive 20s after launching MainActivity"
fi
dump_state main

section "Open Tailscale settings screen (non-exported, requires root adb)"
if adb root >/dev/null 2>&1; then
  adb wait-for-device
  sleep 2
  if ! adb shell am start -W -n "$TS_ACTIVITY"; then
    fail "Failed to launch TailscaleActivity"
  fi
  sleep 10

  adb exec-out screencap -p >"$ARTIFACTS/tailscale-screen.png" 2>/dev/null || true
  adb shell uiautomator dump /sdcard/window.xml >/dev/null 2>&1 || true
  adb pull /sdcard/window.xml "$ARTIFACTS/tailscale-window.xml" >/dev/null 2>&1 || true

  if [ -z "$(app_pid)" ]; then
    fail "Main process died while opening the Tailscale screen"
  fi
  dump_state tailscale
else
  fail "adb root unavailable; cannot open the non-exported TailscaleActivity"
fi

section "Checks"
if grep -q "Invalid status payload" "$ARTIFACTS"/logcat-*.txt; then
  fail "Detected 'Invalid status payload'"
fi
if grep -q "netlinkrib" "$ARTIFACTS"/logcat-*.txt; then
  fail "Detected 'netlinkrib' permission error"
fi
if grep -q "FATAL EXCEPTION" "$ARTIFACTS"/logcat-*.txt; then
  fail "Detected FATAL EXCEPTION"
fi
if grep -q "ANR in $PKG" "$ARTIFACTS"/logcat-*.txt; then
  fail "Detected ANR in $PKG"
fi

print_crash_traces

section "Tailscale engine log lines"
grep -h "CatClubTailscale" "$ARTIFACTS"/logcat-*.txt 2>/dev/null | head -120 || true

section "Tailscale screen UI dump"
if [ -f "$ARTIFACTS/tailscale-window.xml" ]; then
  grep -oE 'text="[^"]+"' "$ARTIFACTS/tailscale-window.xml" | head -80 || true
fi

if [ "$FAILURES" -ne 0 ]; then
  echo "::error::E2E failed with $FAILURES issue(s); diagnostics are in the e2e-diagnostics artifact"
  exit 1
fi

echo "E2E passed"
