#!/usr/bin/env bash
#
# Removes a database copy made by scripts/db-copy-local.sh: stops and deletes its container, then
# deletes its directory.
#
#   scripts/db-drop-local.sh DIR

set -euo pipefail

DIR="${1:?Usage: $0 DIR (the directory db-copy-local printed)}"
CONTAINER="$(cat "$DIR/container-name" 2> /dev/null || true)"
if [[ "$CONTAINER" != oni-db-copy-* ]]; then
  echo "$DIR is not a copy made by db-copy-local; nothing removed" >&2
  exit 1
fi

# Keep the directory if Docker can't be asked: container-name is the only record of the container
docker info > /dev/null 2>&1 || { echo "Docker is not running; nothing removed" >&2; exit 1; }

echo "--- Removing container $CONTAINER"
if docker container inspect "$CONTAINER" > /dev/null 2>&1; then
  docker rm -f -v "$CONTAINER" > /dev/null
else
  echo "    (container was already gone)"
fi
echo "--- Deleting $DIR"
rm -rf -- "$DIR"
