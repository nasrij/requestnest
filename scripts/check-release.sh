#!/usr/bin/env bash
# Checks that a tag can be released, and writes its change notes to a file.
#   scripts/check-release.sh v1.2.3 notes.md
set -euo pipefail
cd "$(dirname "$0")/.."

die() { echo "::error::$*"; exit 1; }

tag="$1"
branch="${RELEASE_BRANCH:-main}"
[[ "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|eap)\.[0-9]+)?$ ]] || die "Tag $tag must look like v1.2.3 or v1.3.0-beta.1."
version="${tag#v}"

current="$(sed -n 's/^pluginVersion=//p' gradle.properties | tr -d '\r')"
[ "$current" = "$version" ] || die "Tag $tag does not match pluginVersion=$current in gradle.properties. Use scripts/release.sh to make releases."
git merge-base --is-ancestor HEAD "origin/$branch" || die "Tag $tag is not on the $branch branch."

awk -v title="## [$version]" 'index($0, title) == 1 { on = 1; next } /^## / { on = 0 } on' CHANGELOG.md > "$2"
grep -q '[^[:space:]]' "$2" || die "CHANGELOG.md has no notes for $version."
echo "Ready to release $version."
