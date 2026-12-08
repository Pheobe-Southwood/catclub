#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
GO_DIR="${SCRIPT_DIR}/src/main/golang"
OUT_JNILIBS="${SCRIPT_DIR}/build/go-jniLibs"
OUT_HEADERS="${SCRIPT_DIR}/build/go-headers"

TAILSCALE_GO="${TAILSCALE_GO:-go}"
ABIS="${ABIS:-arm64-v8a armeabi-v7a x86 x86_64}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  if [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk" ]]; then
    ANDROID_NDK_HOME="$(ls -1d "${ANDROID_HOME}"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
  elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "${ANDROID_SDK_ROOT}/ndk" ]]; then
    ANDROID_NDK_HOME="$(ls -1d "${ANDROID_SDK_ROOT}"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
  echo "ERROR: ANDROID_NDK_HOME is not set and could not be auto-detected" >&2
  exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
HOST_ARCH="$(uname -m)"
case "${HOST_OS}" in
  linux) HOST_TAG="linux-x86_64" ;;
  darwin)
    if [[ "${HOST_ARCH}" == "arm64" ]]; then
      HOST_TAG="darwin-arm64"
    else
      HOST_TAG="darwin-x86_64"
    fi
    ;;
  *)
    echo "ERROR: Unsupported host OS: ${HOST_OS}" >&2
    exit 1
    ;;
esac

TOOLCHAIN_BIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}/bin"
if [[ ! -d "${TOOLCHAIN_BIN}" ]]; then
  TOOLCHAIN_BIN="$(ls -1d "${ANDROID_NDK_HOME}"/toolchains/llvm/prebuilt/*/bin 2>/dev/null | head -n 1 || true)"
fi
if [[ -z "${TOOLCHAIN_BIN}" || ! -d "${TOOLCHAIN_BIN}" ]]; then
  echo "ERROR: NDK LLVM toolchain bin not found under ${ANDROID_NDK_HOME}" >&2
  exit 1
fi

TS_VER="$(awk '/^[[:space:]]*tailscale\.com[[:space:]]+/ { print $2; exit }' "${GO_DIR}/go.mod" || true)"
TS_VER="${TS_VER:-v1.106.4}"

# Safe ts_omit_* tags verified against tailscale/tailscale feature/buildfeatures.
# Strips telemetry, metrics, taildrive, taildrop, SSH, webclient, serve, and desktop/server-only subsystems.
TS_BUILD_TAGS="ts_omit_aws,ts_omit_bird,ts_omit_c2n,ts_omit_cachenetmap,ts_omit_capture,ts_omit_clientmetrics,ts_omit_clientupdate,ts_omit_cloud,ts_omit_completion,ts_omit_completion_scripts,ts_omit_dbus,ts_omit_desktop_sessions,ts_omit_doctor,ts_omit_drive,ts_omit_flashappliance,ts_omit_iptables,ts_omit_kube,ts_omit_linuxdnsfight,ts_omit_logtail,ts_omit_networkmanager,ts_omit_portlist,ts_omit_qrcodes,ts_omit_relayserver,ts_omit_resolved,ts_omit_runtimemetrics,ts_omit_sdnotify,ts_omit_serve,ts_omit_ssh,ts_omit_synology,ts_omit_syslog,ts_omit_systray,ts_omit_taildrop,ts_omit_tap,ts_omit_tpm,ts_omit_wakeonlan,ts_omit_webbrowser,ts_omit_webclient,ts_omit_acme,ts_omit_appconnectors,ts_omit_advertiseexitnode,ts_omit_advertiseroutes"

pushd "${GO_DIR}" >/dev/null

if [[ ! -f go.sum ]]; then
  echo "Generating go.sum via ${TAILSCALE_GO} mod tidy..."
  GOTOOLCHAIN=local "${TAILSCALE_GO}" mod tidy
fi

for ABI in ${ABIS}; do
  case "${ABI}" in
    arm64-v8a)
      GOARCH="arm64"
      GOARM=""
      CC_BIN="${TOOLCHAIN_BIN}/aarch64-linux-android21-clang"
      ;;
    armeabi-v7a)
      GOARCH="arm"
      GOARM="7"
      CC_BIN="${TOOLCHAIN_BIN}/armv7a-linux-androideabi21-clang"
      ;;
    x86)
      GOARCH="386"
      GOARM=""
      CC_BIN="${TOOLCHAIN_BIN}/i686-linux-android21-clang"
      ;;
    x86_64)
      GOARCH="amd64"
      GOARM=""
      CC_BIN="${TOOLCHAIN_BIN}/x86_64-linux-android21-clang"
      ;;
    *)
      echo "ERROR: Unknown ABI: ${ABI}" >&2
      exit 1
      ;;
  esac

  if [[ ! -x "${CC_BIN}" ]]; then
    echo "ERROR: NDK compiler not found: ${CC_BIN}" >&2
    exit 1
  fi

  mkdir -p "${OUT_JNILIBS}/${ABI}" "${OUT_HEADERS}/${ABI}"
  OUT_SO="${OUT_JNILIBS}/${ABI}/libcatts.so"
  OUT_H_TMP="${OUT_JNILIBS}/${ABI}/libcatts.h"
  OUT_H="${OUT_HEADERS}/${ABI}/libcatts.h"

  echo "Building libcatts.so (${TS_VER}) for ${ABI} (GOARCH=${GOARCH})..."

  env \
    CGO_ENABLED=1 \
    GOOS=android \
    GOARCH="${GOARCH}" \
    ${GOARM:+GOARM="${GOARM}"} \
    GOTOOLCHAIN=local \
    CC="${CC_BIN}" \
    CXX="${CC_BIN}++" \
    CGO_LDFLAGS="-Wl,-soname,libcatts.so -Wl,-z,max-page-size=16384" \
    "${TAILSCALE_GO}" build \
      -buildmode=c-shared \
      -trimpath \
      -tags "${TS_BUILD_TAGS}" \
      -ldflags "-s -w -buildid= -X main.TailscaleVersion=${TS_VER} -extldflags=-Wl,-soname,libcatts.so,-z,max-page-size=16384" \
      -o "${OUT_SO}" \
      .

  if [[ -f "${OUT_H_TMP}" ]]; then
    mv -f "${OUT_H_TMP}" "${OUT_H}"
  fi

  ls -lh "${OUT_SO}" "${OUT_H}"
done

popd >/dev/null
echo "All requested Tailscale ABIs built successfully."
