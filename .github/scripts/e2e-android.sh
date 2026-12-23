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
#   3. Real app APK: required geo assets + JNI libraries are actually packaged
#   4. Launch MainActivity and the Tailscale settings screen, capture UI state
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

dump_logcat() {
  local tag="$1"
  adb logcat -d -b all >"$ARTIFACTS/logcat-$tag.txt" 2>/dev/null || true
  adb logcat -d -b crash >"$ARTIFACTS/crash-$tag.txt" 2>/dev/null || true
}

# Capture logs even when Gradle exits early on a failed instrumented test.
trap 'dump_logcat early-exit' EXIT

dump_state() {
  local tag="$1"
  dump_logcat "$tag"
  adb shell dumpsys activity activities >"$ARTIFACTS/activities-$tag.txt" 2>/dev/null || true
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

section "Device info"
adb shell getprop ro.build.version.sdk | tr -d '\r' || true
adb shell getprop ro.product.cpu.abi | tr -d '\r' || true

section "Build + tailscale instrumented test + app install"
# `:app:installAlphaDebug` does not depend on `downloadGeoFiles` (only assemble*
# tasks do), so request it explicitly or the app will crash with
# `FileNotFoundException: geoip.metadb`.
if ! ./gradlew --no-daemon \
  :app:downloadGeoFiles \
  :tailscale:connectedAlphaDebugAndroidTest \
  :app:installAlphaDebug; then
  echo "::error::Gradle build or :tailscale instrumented test failed"
  exit 1
fi

echo "--- packaged geo assets ---"
for f in geoip.metadb geosite.dat ASN.mmdb BundleMRS.7z; do
  if [ -s "app/src/main/assets/$f" ]; then
    echo "OK  app/src/main/assets/$f"
  else
    fail "Missing build asset app/src/main/assets/$f"
  fi
done

echo "--- connected test result summary ---"
find tailscale/build/outputs/androidTest-results -name '*.xml' -print 2>/dev/null || true
find tailscale/build/outputs/androidTest-results -name '*.xml' -exec grep -hE '<testsuite ' {} \; 2>/dev/null || true

# Keep the instrumented-test logcat (engine logs are emitted before the app is
# launched and would otherwise be wiped by the later `adb logcat -c`).
dump_logcat instrumented-test

section "Installed APK content"
adb shell pm path "$PKG" | tr -d '\r' | sed 's/^package://' >"$ARTIFACTS/apk-paths.txt" || true
: >"$ARTIFACTS/apk-contents.txt"
while IFS= read -r remote_apk; do
  [ -n "$remote_apk" ] || continue
  local_apk="$ARTIFACTS/$(basename "$remote_apk")"
  if adb pull "$remote_apk" "$local_apk" >/dev/null 2>&1; then
    echo "## $local_apk" >>"$ARTIFACTS/apk-contents.txt"
    unzip -l "$local_apk" >>"$ARTIFACTS/apk-contents.txt" 2>&1 || true
  else
    fail "adb pull $remote_apk failed"
  fi
done <"$ARTIFACTS/apk-paths.txt"

for entry in \
  "lib/x86_64/libclash.so" \
  "lib/x86_64/libcattsjni.so" \
  "assets/geoip.metadb" \
  "assets/geosite.dat" \
  "assets/ASN.mmdb" \
  "assets/BundleMRS.7z"; do
  if grep -qE "[[:space:]]${entry}$" "$ARTIFACTS/apk-contents.txt"; then
    echo "OK  $entry"
  else
    fail "Missing $entry in installed APK(s)"
  fi
done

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

  if [ -f "$ARTIFACTS/tailscale-window.xml" ]; then
    if ! grep -q 'text="Tailscale"' "$ARTIFACTS/tailscale-window.xml"; then
      fail "Tailscale settings screen did not render its title"
    fi
  else
    fail "Could not dump the Tailscale settings screen UI"
  fi
else
  fail "adb root unavailable; cannot open the non-exported TailscaleActivity"
fi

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
if grep -qE "ANR in $PKG" "$ARTIFACTS"/logcat-*.txt; then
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
