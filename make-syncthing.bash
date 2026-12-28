#!/usr/bin/env bash

set -euo pipefail

ROOT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"
APP_GRADLE="${ROOT_DIR}/app/build.gradle"
BUILD_DIR="${ROOT_DIR}/gobuild"
OUT_BASE_DIR="${ROOT_DIR}/app/src/main/jniLibs"
OUT_NAME="libsyncthingnative.so"
SYNCTHING_SRC="${ROOT_DIR}/go/src/github.com/syncthing/syncthing"

MIN_SDK=$(grep -E "minSdkVersion|minSdk" "${APP_GRADLE}" | head -n 1 | grep -oE "[0-9]+" || echo "21")
TARGET_SDK=$(grep -E "targetSdkVersion|targetSdk" "${APP_GRADLE}" | head -n 1 | grep -oE "[0-9]+" || echo "36")
API_LEVEL=$(( MIN_SDK < 21 ? 21 : MIN_SDK ))

find_ndk() {
    if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
        echo "${ANDROID_NDK_HOME}"
        return
    fi
    if [[ -n "${ANDROID_NDK_ROOT:-}" && -d "${ANDROID_NDK_ROOT}" ]]; then
        echo "${ANDROID_NDK_ROOT}"
        return
    fi
    local sdk_root
    for sdk_root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "${HOME}/Library/Android/sdk" "${HOME}/Android/Sdk"; do
        if [[ -n "${sdk_root}" && -d "${sdk_root}/ndk" ]]; then
            local latest
            latest="$(find "${sdk_root}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
            if [[ -n "${latest}" ]]; then
                echo "${latest}"
                return
            fi
        fi
    done
    return 1
}

NDK_DIR="$(find_ndk || true)"
if [[ -z "${NDK_DIR}" ]]; then
    echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or install NDK via Android Studio." >&2
    exit 1
fi

case "$(uname -s)" in
    Darwin)
        HOST_TAG="darwin-x86_64"
        ;;
    Linux)
        HOST_TAG="linux-x86_64"
        ;;
    *)
        echo "ERROR: Unsupported host OS: $(uname -s)" >&2
        exit 1
        ;;
esac

TOOLCHAIN_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/${HOST_TAG}/bin"
if [[ ! -d "${TOOLCHAIN_BIN}" ]]; then
    echo "ERROR: NDK LLVM toolchain not found at ${TOOLCHAIN_BIN}" >&2
    exit 1
fi

if ! command -v go >/dev/null 2>&1; then
    echo "ERROR: 'go' toolchain not found on PATH." >&2
    exit 1
fi

echo "Using NDK: ${NDK_DIR} (API ${API_LEVEL}, targetSdk ${TARGET_SDK})"
echo "Using Go:  $(go version)"

export GOPATH="${ROOT_DIR}/go/"
cd "${SYNCTHING_SRC}"

# Make sure all tags are available for git describe
# https://github.com/syncthing/syncthing-android/issues/872
git fetch --tags || true

for ANDROID_ARCH in armeabi-v7a arm64-v8a x86 x86_64; do
    echo -e "\nStarting build for ${ANDROID_ARCH}"
    EXTRA_GO_ENV=()
    CGO_LDFLAGS_VAL=""

    case "${ANDROID_ARCH}" in
        armeabi-v7a)
            GOARCH="arm"
            JNI_DIR="armeabi-v7a"
            CLANG="${TOOLCHAIN_BIN}/armv7a-linux-androideabi${API_LEVEL}-clang"
            EXTRA_GO_ENV+=("GOARM=7")
            ;;
        arm64-v8a)
            GOARCH="arm64"
            JNI_DIR="arm64-v8a"
            CLANG="${TOOLCHAIN_BIN}/aarch64-linux-android${API_LEVEL}-clang"
            CGO_LDFLAGS_VAL="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
            ;;
        x86)
            GOARCH="386"
            JNI_DIR="x86"
            CLANG="${TOOLCHAIN_BIN}/i686-linux-android${API_LEVEL}-clang"
            ;;
        x86_64)
            GOARCH="amd64"
            JNI_DIR="x86_64"
            CLANG="${TOOLCHAIN_BIN}/x86_64-linux-android${API_LEVEL}-clang"
            CGO_LDFLAGS_VAL="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
            ;;
        *)
            echo "ERROR: Invalid architecture ${ANDROID_ARCH}" >&2
            exit 1
            ;;
    esac

    if [[ ! -x "${CLANG}" ]]; then
        echo "ERROR: Clang compiler not found: ${CLANG}" >&2
        exit 1
    fi

    echo "Building Syncthing for ${ANDROID_ARCH} (GOARCH=${GOARCH})"
    env \
        CGO_ENABLED=1 \
        CC="${CLANG}" \
        CGO_LDFLAGS="${CGO_LDFLAGS_VAL}" \
        "${EXTRA_GO_ENV[@]+"${EXTRA_GO_ENV[@]}"}" \
        go run build.go -goos android -goarch "${GOARCH}" -pkgdir "${BUILD_DIR}/go-packages" -no-upgrade build

    TARGET_DIR="${OUT_BASE_DIR}/${JNI_DIR}"
    mkdir -p "${TARGET_DIR}"
    mv syncthing "${TARGET_DIR}/${OUT_NAME}"

    if [[ "${ANDROID_ARCH}" == "arm64-v8a" || "${ANDROID_ARCH}" == "x86_64" ]]; then
        if [[ -x "${TOOLCHAIN_BIN}/llvm-readelf" ]]; then
            echo "Verifying 16 KB ELF alignment for ${TARGET_DIR}/${OUT_NAME}"
            if ! "${TOOLCHAIN_BIN}/llvm-readelf" -lW "${TARGET_DIR}/${OUT_NAME}" | awk '
                function hex2dec(h,  i, c, v) {
                    sub(/^0[xX]/, "", h)
                    v = 0
                    for (i = 1; i <= length(h); i++) {
                        c = index("0123456789abcdef", tolower(substr(h, i, 1))) - 1
                        if (c < 0) return -1
                        v = v * 16 + c
                    }
                    return v
                }
                /^[[:space:]]*LOAD[[:space:]]/ {
                    count++
                    if (hex2dec($NF) < 16384) bad = 1
                }
                END { exit (count == 0 || bad) ? 1 : 0 }
            '; then
                echo "ERROR: ${TARGET_DIR}/${OUT_NAME} is not 16 KB page-size aligned!" >&2
                exit 1
            fi
        fi
    fi

    echo "Finished build for ${ANDROID_ARCH} -> ${TARGET_DIR}/${OUT_NAME}"
done

echo -e "\nAll builds finished"
