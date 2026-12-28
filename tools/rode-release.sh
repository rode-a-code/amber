#!/usr/bin/env bash
# Releases the Rode fork: builds the signed release APK of the Windows checkout's rode branch
# through tools/rode-build.sh, tags it v<versionName>, pushes rode and the tag to the fork's GitHub
# repository and publishes the release there as latest, with the APK attached.
#
#   tools/rode-release.sh --notes <file> [--dry-run]
#
# Before building it refuses unless the GitHub CLI gh is installed and logged in (it installs
# and logs in nowhere), the Windows checkout is on rode with nothing uncommitted, the version in
# app/build.gradle.kts is higher than every v* tag there (number by number, as the app compares
# them) and the notes file exists and has text. --dry-run goes through all of that and the
# build, then stops: nothing is tagged, pushed or published.
#
# The repository is read from GithubReleases.kt of the commit being released - the app's one
# constant - so a release always goes where the app looks. rode and the tag are pushed over https
# with gh's login, from the Windows checkout, where rode lives; the tag stays there.
#
# Settings as for tools/rode-build.sh: the environment or the gitignored tools/rode-build.local, an
# exported variable winning. RODE_WINDOWS_REPO (the Windows checkout as a WSL path) is needed
# here too; the build reads the rest. Run it from the WSL clone that holds the commit to
# release (~/amber), like rode-build.sh.
set -euo pipefail

STAGE="${RODE_RELEASE_STAGE:-}"
if [ "$STAGE" != 1 ]; then
  # The build's checkout replaces this script file. Run a private copy so bash never reads a
  # half-changed file; drop the copy when the child finishes.
  self="$(mktemp "${TMPDIR:-/tmp}/rode-release.XXXXXX.sh")"
  cp -- "$0" "$self"
  set +e
  RODE_RELEASE_STAGE=1 RODE_RELEASE_ROOT="$(cd "$(dirname "$0")/.." && pwd)" bash "$self" "$@"
  status=$?
  set -e
  rm -f -- "$self"
  exit "$status"
fi

ROOT="${RODE_RELEASE_ROOT:?}"

die() { echo "rode-release: $*" >&2; exit 1; }

usage() {
  echo "usage: tools/rode-release.sh --notes <file> [--dry-run]" >&2
  exit "${1:-1}"
}

DRY_RUN=0
NOTES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY_RUN=1 ;;
    --notes) [ $# -ge 2 ] || usage; NOTES="$2"; shift ;;
    --notes=*) NOTES="${1#--notes=}" ;;
    -h|--help) usage 0 ;;
    *) echo "rode-release: unknown argument '$1'" >&2; usage ;;
  esac
  shift
done
[ -n "$NOTES" ] || { echo "rode-release: no release notes given" >&2; usage; }

echo "== gh ==" >&2
command -v gh >/dev/null 2>&1 \
  || die "the GitHub CLI (gh) is not installed; install it and run 'gh auth login' first - this script does neither"
gh auth status >/dev/null 2>&1 \
  || die "gh is not logged in to GitHub; run 'gh auth login' first - this script logs in nowhere"

# Machine settings as in tools/rode-build.sh: the environment or the gitignored local file.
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
[ -n "${RODE_WINDOWS_REPO:-}" ] || die "RODE_WINDOWS_REPO not set - export it or put it in $LOCAL (see the top of tools/rode-build.sh)"
WIN_REPO="$RODE_WINDOWS_REPO"
[ -d "$WIN_REPO/.git" ] || die "Windows checkout not found at $WIN_REPO"

# Read-only git in the Windows checkout until the tag: status writes the index unless told not
# to, and a CRLF working copy of an LF file is no change of the file.
win() { GIT_OPTIONAL_LOCKS=0 git -C "$WIN_REPO" -c core.autocrlf=input "$@"; }

echo "== Windows checkout: $WIN_REPO ==" >&2
BRANCH="$(win symbolic-ref --short -q HEAD || true)"
[ "$BRANCH" = "rode" ] || die "the Windows checkout is on '${BRANCH:-no branch}', not on rode"
DIRTY="$(win status --porcelain)"
if [ -n "$DIRTY" ]; then
  printf '%s\n' "$DIRTY" | head -20 >&2
  die "the Windows checkout has uncommitted changes - commit or remove them on rode first"
fi

# The version as the app reads it: three numbers and nothing else (AppVersion), and a
# versionCode that follows them (app/build.gradle.kts).
KTS="$WIN_REPO/app/build.gradle.kts"
VERSION="$(sed -n 's/^[[:space:]]*versionName = "\([^"]*\)".*/\1/p' "$KTS" | head -1)"
[[ "$VERSION" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]] \
  || die "versionName '${VERSION:-none}' in app/build.gradle.kts is not major.minor.patch, which is all the app compares"
MAJOR=$((10#${BASH_REMATCH[1]}))
MINOR=$((10#${BASH_REMATCH[2]}))
PATCH=$((10#${BASH_REMATCH[3]}))
[ "$MINOR" -lt 100 ] && [ "$PATCH" -lt 100 ] || die "minor and patch stay below 100: versionCode is major*10000 + minor*100 + patch"
CODE=$((MAJOR * 10000 + MINOR * 100 + PATCH))
CODE_EXPR="$(sed -n 's/^[[:space:]]*versionCode = \(.*\)$/\1/p' "$KTS" | head -1)"
[[ "$CODE_EXPR" =~ ^[0-9[:space:]+*]+$ ]] || die "cannot read versionCode from app/build.gradle.kts ('${CODE_EXPR}')"
[ "$((CODE_EXPR))" -eq "$CODE" ] \
  || die "versionCode is $((CODE_EXPR)) in app/build.gradle.kts, but major*10000 + minor*100 + patch of $VERSION is $CODE"

# Higher than every v* tag of the Windows checkout. A suffix is ignored, as the app ignores it.
NEWEST=""
NEWEST_CODE=0
for tag in $(win tag --list 'v*'); do
  [[ "$tag" =~ ^[vV]?([0-9]+)\.([0-9]+)\.([0-9]+) ]] || continue
  tag_code=$((10#${BASH_REMATCH[1]} * 10000 + 10#${BASH_REMATCH[2]} * 100 + 10#${BASH_REMATCH[3]}))
  if [ "$tag_code" -ge "$NEWEST_CODE" ]; then NEWEST_CODE="$tag_code"; NEWEST="$tag"; fi
done
[ "$CODE" -gt "$NEWEST_CODE" ] \
  || die "version $VERSION is not higher than the newest tag '${NEWEST:-none}'"

REPOSITORY="$(sed -n 's/^ *const val REPOSITORY = "\([^"]*\)".*/\1/p' \
  "$WIN_REPO/core/src/main/kotlin/app/amethyst/core/update/GithubReleases.kt" | head -1)"
[[ "$REPOSITORY" =~ ^[A-Za-z0-9][A-Za-z0-9.-]*/[A-Za-z0-9._-]+$ ]] \
  || die "cannot read the repository (owner/name) from GithubReleases.kt"
FORK_URL="https://github.com/$REPOSITORY.git"

[ -s "$NOTES" ] || die "release notes: '$NOTES' is missing or empty"
[ -n "$(tr -d '[:space:]' < "$NOTES")" ] || die "release notes: '$NOTES' holds nothing but whitespace"

echo "== Building rode through tools/rode-build.sh ==" >&2
BUILD_OUT="$(RODE_BUILD_BRANCH=rode "$ROOT/tools/rode-build.sh")" \
  || die "rode-build.sh failed - nothing is tagged, pushed or published"
printf '%s\n' "$BUILD_OUT" >&2

field() { printf '%s\n' "$BUILD_OUT" | sed -n "s/^$1: *//p" | head -1; }
COMMIT="$(field commit)"
COMMIT="${COMMIT%% *}"
APK="$(field apk)"
[ -f "$APK" ] || die "rode-build.sh named no APK ($APK) - nothing is tagged, pushed or published"
[[ "$COMMIT" =~ ^[0-9a-f]{40}$ ]] || die "rode-build.sh named no commit ('$COMMIT')"
[ "$(field version)" = "$VERSION" ] \
  || die "the APK is version $(field version), rode says $VERSION - nothing is tagged, pushed or published"

# What was built is what gets the tag: rode in the Windows checkout, still, and still committed.
[ "$(win rev-parse rode)" = "$COMMIT" ] || die "rode moved during the build - nothing is tagged, pushed or published"
DIRTY="$(win status --porcelain)"
[ -z "$DIRTY" ] || die "the Windows checkout changed during the build - nothing is tagged, pushed or published"

if [ "$DRY_RUN" = 1 ]; then
  echo "== Dry run: nothing tagged, pushed or published =="
  echo "tag:      v$VERSION on $COMMIT, in $WIN_REPO"
  echo "push:     rode and v$VERSION to $FORK_URL"
  echo "release:  v$VERSION on github.com/$REPOSITORY as latest, notes from $NOTES, with $APK"
  exit 0
fi

TAG="v$VERSION"
if git -C "$WIN_REPO" rev-parse -q --verify "refs/tags/$TAG" >/dev/null; then
  [ "$(git -C "$WIN_REPO" rev-parse "$TAG^{commit}")" = "$COMMIT" ] \
    || die "tag $TAG exists already on $(git -C "$WIN_REPO" rev-parse --short "$TAG^{commit}"), not on $COMMIT"
  echo "== Tag $TAG exists on this commit already ==" >&2
else
  echo "== Tagging $COMMIT as $TAG ==" >&2
  git -C "$WIN_REPO" tag -a "$TAG" -m "sayEmber Rode $VERSION" "$COMMIT" || die "cannot tag $TAG"
fi

echo "== Pushing rode and $TAG to $FORK_URL ==" >&2
git -C "$WIN_REPO" \
  -c credential.https://github.com.helper= \
  -c 'credential.https://github.com.helper=!"gh" auth git-credential' \
  push "$FORK_URL" rode "refs/tags/$TAG" \
  || die "cannot push rode and $TAG - the tag is in the Windows checkout; push it by hand, or drop it again with: git tag -d $TAG"

if gh release view "$TAG" --repo "$REPOSITORY" >/dev/null 2>&1; then
  die "release $TAG exists on github.com/$REPOSITORY already; attach the APK by hand: gh release upload $TAG '$APK' --repo $REPOSITORY"
fi
echo "== Publishing release $TAG on github.com/$REPOSITORY ==" >&2
# --verify-tag: should the tag not have arrived, gh would otherwise make it from the default branch.
gh release create "$TAG" "$APK" --repo "$REPOSITORY" --verify-tag --title "sayEmber Rode $VERSION" \
  --notes-file "$NOTES" --latest \
  || die "cannot publish the release - rode and $TAG are pushed; continue by hand with gh release create"

echo "== Done =="
echo "release:  https://github.com/$REPOSITORY/releases/tag/$TAG"
echo "commit:   $COMMIT"
echo "version:  $VERSION"
echo "apk:      $APK"
