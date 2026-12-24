#!/usr/bin/env bash
#
# Builds oni and runs it against a database copy made by scripts/db-copy-local.sh. Flyway
# applies any pending migrations to the copy, which makes this the way to try one on real data.
#
#   scripts/db-run-local.sh DIR
#
# Set HTTP_PORT to use a port other than 8080.

set -euo pipefail

SCRIPT_DIR="$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"
PROJECT_DIR="$( cd -- "$SCRIPT_DIR/.." &> /dev/null && pwd )"

DIR="${1:?Usage: $0 DIR (the directory db-copy-local printed)}"
if [ ! -f "$DIR/connection.env" ]; then
  echo "$DIR/connection.env not found; is $DIR a finished copy made by db-copy-local?" >&2
  exit 1
fi

# Overrides any DATABASE_* already in the environment, so this can only reach the copy
set -a
# shellcheck disable=SC1091
source "$DIR/connection.env"
set +a
export BASICJWT_CLIENT_SECRET="${BASICJWT_CLIENT_SECRET:-local-dev}"
export BASICJWT_SIGNING_SECRET="${BASICJWT_SIGNING_SECRET:-local-dev}"
# Never announce local changes to other systems
export MESSAGING_NATS_ENABLE=false

cd "$PROJECT_DIR"
sbt stage

CONTAINER="$(cat "$DIR/container-name")"
echo "--- Starting container $CONTAINER"
docker start "$CONTAINER" > /dev/null
for i in $(seq 1 60); do
  if SQLCMDPASSWORD="$DATABASE_PASSWORD" sqlcmd -S "localhost,$DB_COPY_PORT" -U "$DATABASE_USER" \
    -d VARS_KB -C -b -l 2 -Q "select 1" > /dev/null 2>&1; then
    break
  fi
  if [ "$i" -eq 60 ]; then
    echo "The copy did not come up; see: docker logs $CONTAINER" >&2
    exit 1
  fi
  sleep 1
done

echo "--- Running oni on port ${HTTP_PORT:-8080} against $DATABASE_URL"
exec "$PROJECT_DIR/oni/target/universal/stage/bin/oni"
