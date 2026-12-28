#!/usr/bin/env bash
# Builds the Rode fork's signed release APK from the Windows checkout's rode branch in one command.
#
# Fetches the branch (default: rode) from the Windows checkout (read-only: nothing there is
# checked out or changed), checks the fetched commit out detached in this WSL clone, updates
# the submodules to its pins, builds the signed release APK at low priority (nice 19, at most
# 4 Gradle workers, no lingering Gradle daemon) and copies it to the builds directory.
# The APK must be signed with the fork's release key and name com.embersay.rode; anything else
# (a branch without the Rode identity commit, a missing or wrong keystore) fails before copying.
#
# Environment:
#   RODE_BUILD_BRANCH  branch in the Windows checkout (default: rode)
#
# Settings come from the environment or from tools/rode-build.local (gitignored; KEY=value lines,
# # for comments; an exported variable wins over the file), as with tools/sign-release.sh:
#   RODE_WINDOWS_REPO        the Windows checkout as a WSL path (required)
#   RODE_BUILDS_DIR          where the APK is copied (required)
#   RODE_KEYSTORE_PROPERTIES keystore.properties with storeFile, storePassword, keyAlias and
#                          keyPassword (required); the build signs with that same file
# Paths are absolute or relative to the clone's root; ~/ is allowed.
#
# The toolchain lives under $HOME: JDK 21 in ~/tools/jdk-21, Go in ~/tools/go, the Android SDK
# (platform android-36, build-tools 35.0.0, NDK 27.1.12297006, CMake 3.22.1) in ~/Android/sdk.
set -euo pipefail

STAGE="${RODE_BUILD_STAGE:-}"
if [ "$STAGE" != 1 ]; then
  # The checkout below replaces this script file. Run a private copy so bash never reads a
  # half-changed file; drop the copy when the child finishes.
  self="$(mktemp "${TMPDIR:-/tmp}/rode-build.XXXXXX.sh")"
  cp -- "$0" "$self"
  set +e
  RODE_BUILD_STAGE=1 RODE_BUILD_ROOT="$(cd "$(dirname "$0")/.." && pwd)" bash "$self" "$@"
  status=$?
  set -e
  rm -f -- "$self"
  exit "$status"
fi

ROOT="${RODE_BUILD_ROOT:?}"
BRANCH="${RODE_BUILD_BRANCH:-rode}"

die() { echo "rode-build: $*" >&2; exit 1; }

# Machine settings: the environment or tools/rode-build.local (gitignored), never this file.
LOCAL="$ROOT/tools/rode-build.local"
SETTINGS="RODE_WINDOWS_REPO RODE_BUILDS_DIR RODE_KEYSTORE_PROPERTIES"
# Read line by line, never sourced: a "$(" or a backtick in a value stays a character.
if [ -f "$LOCAL" ]; then
  while IFS= read -r line || [ -n "$line" ]; do
    line=${line%$'\r'}
    case "$line" in ''|'#'*) continue ;; esac
    k=${line%%=*}
    v=${line#*=}
    [ "$k" != "$line" ] || k=""  # no "=" at all: not a setting
    case "$v" in \"*\"|\'*\') v=${v:1:${#v}-2} ;; esac
    case " $SETTINGS " in
      *" $k "*) [ -n "${!k:-}" ] || printf -v "$k" '%s' "$v" ;;
      *) die "$LOCAL: unknown line '$line' (known: $SETTINGS)" ;;
    esac
  done < "$LOCAL"
fi
missing=""
for name in $SETTINGS; do [ -n "${!name:-}" ] || missing="$missing $name"; done
[ -z "$missing" ] || die "not set:$missing - export it or put it in $LOCAL (see the top of tools/rode-build.sh)"
WIN_REPO="$RODE_WINDOWS_REPO"
BUILDS_DIR="$RODE_BUILDS_DIR"
# Relative to the clone's root; exported for the build, which signs with the same file.
case "$RODE_KEYSTORE_PROPERTIES" in
  "~"/*) RODE_KEYSTORE_PROPERTIES="$HOME/${RODE_KEYSTORE_PROPERTIES#\~/}" ;;
  /*) ;;
  *) RODE_KEYSTORE_PROPERTIES="$ROOT/$RODE_KEYSTORE_PROPERTIES" ;;
esac
export RODE_KEYSTORE_PROPERTIES

EXPECTED_PACKAGE="com.embersay.rode"
# SHA-256 of the fork's release certificate (the amber-rode key), as apksigner prints it - the
# same as ReleaseChannel.GITHUB_SIGNER_SHA256, which the app tells its own builds by.
EXPECTED_CERT_SHA256="ffaa2fdf706764cf0cf6469dd3653bfe9ac976ea0aa718f1456fd34a1279cab2"

export JAVA_HOME="${RODE_JAVA_HOME:-$HOME/tools/jdk-21}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.1.12297006}"
export PATH="$HOME/tools/go/bin:$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

[ -x "$JAVA_HOME/bin/java" ] || die "JDK 21 not found at $JAVA_HOME"
[ -d "$ANDROID_HOME/platforms/android-36" ] || die "Android platform 36 not installed in $ANDROID_HOME"
[ -x "$ANDROID_HOME/build-tools/35.0.0/apksigner" ] || die "build-tools 35.0.0 not installed in $ANDROID_HOME"
[ -x "$ANDROID_HOME/build-tools/35.0.0/aapt2" ] || die "build-tools 35.0.0 not installed in $ANDROID_HOME"
[ -d "$ANDROID_NDK_HOME" ] || die "NDK 27.1.12297006 not found at $ANDROID_NDK_HOME"
[ -d "$WIN_REPO/.git" ] || die "Windows checkout not found at $WIN_REPO"
git -C "$ROOT" rev-parse --git-dir >/dev/null 2>&1 || die "$ROOT is not a git checkout"

KEYPROPS="$RODE_KEYSTORE_PROPERTIES"
[ -f "$KEYPROPS" ] || die "missing $KEYPROPS (storeFile, storePassword, keyAlias, keyPassword); cannot sign"
STORE_FILE="$(sed -n 's/^storeFile=//p' "$KEYPROPS" | head -1 | tr -d '\r')"
[ -n "$STORE_FILE" ] || die "$KEYPROPS names no storeFile"
case "$STORE_FILE" in
  /*) ;;
  *) STORE_FILE="$ROOT/$STORE_FILE" ;;
esac
[ -f "$STORE_FILE" ] || die "release keystore $STORE_FILE not found"

DIRTY="$(git -C "$ROOT" status --porcelain --ignore-submodules=none)"
if [ -n "$DIRTY" ]; then
  printf '%s\n' "$DIRTY" | head -20 >&2
  die "the WSL clone has local changes - commit or remove them before building"
fi

echo "== Fetching $BRANCH from $WIN_REPO ==" >&2
git -C "$ROOT" fetch --no-tags --quiet "$WIN_REPO" "$BRANCH" \
  || die "cannot fetch branch '$BRANCH' from $WIN_REPO"
COMMIT="$(git -C "$ROOT" rev-parse --verify "FETCH_HEAD^{commit}")"
SHORT="$(git -C "$ROOT" rev-parse --short "$COMMIT")"

echo "== Checking out $SHORT detached ==" >&2
git -C "$ROOT" checkout --detach --quiet "$COMMIT" \
  || die "cannot check out $COMMIT (is the clone's current branch dirty?)"

echo "== Updating submodules ==" >&2
git -C "$ROOT" submodule update --init --recursive --jobs 4 \
  || die "submodule update failed"
DIRTY="$(git -C "$ROOT" status --porcelain --ignore-submodules=none)"
[ -z "$DIRTY" ] || { printf '%s\n' "$DIRTY" | head -20 >&2; die "tree not clean after checkout/submodules"; }

AAR="$ROOT/app/libs/tinfoil-mobile.aar"
if [ ! -f "$AAR" ] || [ "$ROOT/tools/build-tinfoil-aar.sh" -nt "$AAR" ]; then
  echo "== Building Tinfoil AAR (nice 19) ==" >&2
  ( cd "$ROOT" && nice -n 19 tools/build-tinfoil-aar.sh ) >&2
fi

echo "== Building signed release APK for $SHORT (nice 19, 4 workers) ==" >&2
START=$(date +%s)
( cd "$ROOT" && nice -n 19 ./gradlew :app:assembleRelease --no-daemon --max-workers=4 --console=plain ) >&2
END=$(date +%s)
BUILD_SECONDS=$((END - START))

APK="$ROOT/app/build/outputs/apk/release/app-release.apk"
if [ ! -f "$APK" ]; then
  [ -f "$ROOT/app/build/outputs/apk/release/app-release-unsigned.apk" ] \
    && die "only an unsigned release APK was built (keystore.properties not picked up?)"
  die "no release APK at $APK"
fi

BT="$ANDROID_HOME/build-tools/35.0.0"
BADGING="$("$BT/aapt2" dump badging "$APK")" || die "aapt2 could not read $APK"
PKG="$(printf '%s\n' "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -1)"
[ "$PKG" = "$EXPECTED_PACKAGE" ] \
  || die "APK application id is '${PKG:-unknown}', expected $EXPECTED_PACKAGE - branch $BRANCH lacks the Rode identity commit"
VERSION="$(printf '%s\n' "$BADGING" | sed -n "s/^package: name='[^']*' versionCode='[^']*' versionName='\([^']*\)'.*/\1/p" | head -1)"
CERT_OUT="$("$BT/apksigner" verify --print-certs "$APK" 2>&1)" \
  || die "apksigner verify failed: $(printf '%s\n' "$CERT_OUT" | head -3)"
CERT="$(printf '%s\n' "$CERT_OUT" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1 | tr -d '\r')"
[ "$CERT" = "$EXPECTED_CERT_SHA256" ] \
  || die "APK signer is '${CERT:-none}', expected the amber-rode key $EXPECTED_CERT_SHA256"

OUT_NAME="sayember-rode-${VERSION:-unknown}-${SHORT}.apk"
mkdir -p "$BUILDS_DIR" || die "cannot create $BUILDS_DIR"
cp -f -- "$APK" "$BUILDS_DIR/$OUT_NAME" || die "cannot copy APK to $BUILDS_DIR"
SIZE="$(du -h -- "$BUILDS_DIR/$OUT_NAME" | cut -f1)"
SUM="$(sha256sum "$BUILDS_DIR/$OUT_NAME" | cut -d' ' -f1)"

echo "== Done =="
echo "commit:    $COMMIT ($SHORT)"
echo "branch:    $BRANCH"
echo "package:   $PKG"
echo "version:   $VERSION"
echo "apk:       $BUILDS_DIR/$OUT_NAME"
echo "size:      $SIZE"
echo "sha256:    $SUM"
echo "duration:  ${BUILD_SECONDS}s"
