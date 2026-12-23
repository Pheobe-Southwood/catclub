#!/usr/bin/env bash
# Emulator E2E for the CatClub + Tailscale integration.
#
# This script runs inside the reactivecircus/android-emulator-runner step on the
# throwaway `ci/tailscale-e2e` branch. It deliberately does not live on main.
#
# Covered:
#   1. Go engine unit tests + native build (previous workflow step)
#   2. `:tailscale:connectedAlphaDebugAndroidTest` - cross-process AIDL engine
#      lifecycle, SOCKS5 handshake, status JSON decode ("Invalid status payload"
#      regression guard)
#   3. Fail on FATAL EXCEPTION / ANR / netlinkrib / "Invalid status payload"
set -uo pipefail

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

dump_logcat() {
  local tag="$1"
  adb logcat -d -b all >"$ARTIFACTS/logcat-$tag.txt" 2>/dev/null || true
  adb logcat -d -b crash >"$ARTIFACTS/crash-$tag.txt" 2>/dev/null || true
}

# Capture logs even when Gradle exits early on a failed instrumented test.
trap 'dump_logcat early-exit' EXIT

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

section "Device info"
adb shell getprop ro.build.version.sdk | tr -d '\r' || true
adb shell getprop ro.product.cpu.abi | tr -d '\r' || true

section "Tailscale instrumented test"
if ! timeout 900 ./gradlew --no-daemon \
  :tailscale:connectedAlphaDebugAndroidTest; then
  echo "::error::Tailscale instrumented test failed or timed out"
  exit 1
fi

echo "--- connected test result summary ---"
find tailscale/build/outputs/androidTest-results -name '*.xml' -print 2>/dev/null || true
find tailscale/build/outputs/androidTest-results -name '*.xml' -exec grep -hE '<testsuite ' {} \; 2>/dev/null || true

dump_logcat instrumented-test

section "Checks"
for pattern in \
  "Invalid status payload" \
  "TailscaleJson.decodeStatus failed" \
  "netmon.New:" \
  "netlinkrib"; do
  if grep -qF "$pattern" "$ARTIFACTS"/logcat-*.txt; then
    fail "Detected '$pattern' in logcat"
  fi
done
if grep -qE "FATAL EXCEPTION" "$ARTIFACTS"/logcat-*.txt; then
  fail "Detected FATAL EXCEPTION"
fi
if grep -qE "ANR in " "$ARTIFACTS"/logcat-*.txt; then
  fail "Detected ANR"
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
