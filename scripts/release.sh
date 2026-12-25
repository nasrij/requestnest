#!/usr/bin/env bash
# Makes a release commit and tag. See RELEASING.md.
#   scripts/release.sh patch|minor|major|beta|stable|current [--push]
set -euo pipefail
cd "$(dirname "$0")/.."

die() { echo "Error: $*" >&2; exit 1; }

bump="${1:-}"
push="${2:-}"
[ -z "$push" ] || [ "$push" = "--push" ] || die "unknown option $push"
branch="${RELEASE_BRANCH:-main}"

[ "$(git rev-parse --abbrev-ref HEAD)" = "$branch" ] || die "switch to the $branch branch first"
[ -z "$(git status --porcelain)" ] || die "commit or stash your changes first"
if git remote get-url origin >/dev/null 2>&1; then
  git fetch --quiet --tags origin
  if git rev-parse --verify --quiet "origin/$branch" >/dev/null; then
    git merge-base --is-ancestor "origin/$branch" HEAD || die "pull first: origin/$branch has newer commits"
  fi
fi

current="$(sed -n 's/^pluginVersion=//p' gradle.properties | tr -d '\r')"
[[ "$current" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)(-([a-z]+)\.([0-9]+))?$ ]] || die "cannot read pluginVersion \"$current\""
major="${BASH_REMATCH[1]}" minor="${BASH_REMATCH[2]}" patch="${BASH_REMATCH[3]}"
pre="${BASH_REMATCH[5]:-}" pre_number="${BASH_REMATCH[6]:-0}"

case "$bump" in
  current) version="$current" ;;
  stable)
    [ -n "$pre" ] || die "$current is not a beta"
    version="$major.$minor.$patch" ;;
  beta)
    if [ -n "$pre" ]; then version="$major.$minor.$patch-beta.$((pre_number + 1))"
    else version="$major.$((minor + 1)).0-beta.1"; fi ;;
  patch|minor|major)
    [ -z "$pre" ] || die "$current is a beta: use \"beta\" for the next one or \"stable\" to finish it"
    case "$bump" in
      patch) version="$major.$minor.$((patch + 1))" ;;
      minor) version="$major.$((minor + 1)).0" ;;
      major) version="$((major + 1)).0.0" ;;
    esac ;;
  *) die "usage: scripts/release.sh patch|minor|major|beta|stable|current [--push]" ;;
esac

tag="v$version"
! git rev-parse --verify --quiet "refs/tags/$tag" >/dev/null || die "tag $tag exists already"

if [ "$bump" != current ]; then
  notes="$(awk '/^## \[Unreleased\]/ { on = 1; next } /^## / { on = 0 } on' CHANGELOG.md)"
  # A stable version may consist of nothing but its betas.
  if [ -z "${notes//[[:space:]]/}" ]; then
    [ "$bump" = stable ] || die "write what changed under \"Unreleased\" in CHANGELOG.md first"
    extra="- Everything from the $major.$minor.$patch betas."
  else
    extra=""
  fi
  awk -v title="## [$version] - $(date +%Y-%m-%d)" -v extra="$extra" '
    { print }
    /^## \[Unreleased\]/ && !done { print ""; print title; if (extra != "") { print ""; print extra } done = 1 }
  ' CHANGELOG.md > CHANGELOG.md.new && mv CHANGELOG.md.new CHANGELOG.md
  awk -v version="$version" '/^pluginVersion=/ { $0 = "pluginVersion=" version } { print }' \
    gradle.properties > gradle.properties.new && mv gradle.properties.new gradle.properties
  git add CHANGELOG.md gradle.properties
  git commit --quiet -m "Release $version"
fi
git tag -a "$tag" -m "RequestNest $version"

if [ "$push" = "--push" ]; then
  git push --atomic origin "$branch" "$tag"
  echo "Pushed $tag."
else
  echo "Created $tag. Publish it with:  git push --atomic origin $branch $tag"
  echo "Or undo it with:  git tag -d $tag$([ "$bump" = current ] || echo " && git reset --hard HEAD~1")"
fi
[ -z "${GITHUB_OUTPUT:-}" ] || echo "tag=$tag" >> "$GITHUB_OUTPUT"
