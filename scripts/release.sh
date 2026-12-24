#!/usr/bin/env bash
#
# Cut a release: tag HEAD with the next version number.
#
#   scripts/release.sh [patch|minor|major]     (default: patch, e.g. 1.7.3 -> 1.7.4)
#
# sbt-git takes the version from the git tag, so there is no version file to change.
#
# Refuses to do anything unless this is an up-to-date main with a clean git tree: no staged,
# unstaged or untracked files, and no commits missing from, or not yet pushed to, origin.
#
# Nothing is pushed. Pushing the tag makes GitHub Actions publish the image to Docker Hub
# (.github/workflows/release.yml), so do that when you're happy with it.

set -euo pipefail

BUMP="${1:-patch}"
case "$BUMP" in
  patch|minor|major) ;;
  *) echo "Usage: $0 [patch|minor|major]" >&2; exit 2 ;;
esac

SCRIPT_DIR="$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"
cd "$SCRIPT_DIR/.."

branch="$(git rev-parse --abbrev-ref HEAD)"
if [ "$branch" != "main" ]; then
  echo "ERROR: releases are cut from main, but this is $branch" >&2
  exit 1
fi

if [ -n "$(git status --porcelain)" ]; then
  echo "ERROR: git is not clean. Commit, stash or ignore the following first:" >&2
  git status --short >&2
  exit 1
fi

# Fetch, so another machine's commits and tags count too
git fetch --quiet --tags origin main
if [ "$(git rev-parse HEAD)" != "$(git rev-parse FETCH_HEAD)" ]; then
  echo "ERROR: main is not the same as origin/main. Pull or push first." >&2
  exit 1
fi

existing="$(git tag --points-at HEAD | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' || true)"
if [ -n "$existing" ]; then
  echo "ERROR: HEAD is already released as $existing" >&2
  exit 1
fi

current="$(git tag --list | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -1 || true)"
if [ -z "$current" ]; then
  echo "ERROR: no MAJOR.MINOR.PATCH tag to bump" >&2
  exit 1
fi

IFS=. read -r major minor patch <<< "$current"
case "$BUMP" in
  patch) patch=$((patch + 1)) ;;
  minor) minor=$((minor + 1)); patch=0 ;;
  major) major=$((major + 1)); minor=0; patch=0 ;;
esac
new="$major.$minor.$patch"

git tag -a "$new" -m "Release $new"

echo "--- Tagged $(git rev-parse --short HEAD) as $new (was $current)"
echo "To publish it:  git push origin $new"
echo "To undo it:     git tag -d $new"
