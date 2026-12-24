#!/usr/bin/env bash
#
# Copies the oni database from SQL Server into a local SQL Server container, for testing
# (for example, a new Flyway migration on real data).
#
#   scripts/db-copy-local.sh [--port PORT] [DIR]
#
#   --port PORT      Local port for the copy (default 11436).
#   DIR              Where to put the copy (default: a new directory from mktemp).
#
# The source is DB_COPY_SERVER (host or host:port), read as DB_COPY_USER / DB_COPY_PASSWORD, all from
# the environment or .env. The source is only read:
#
#   1. sqlpackage extracts the source schema (no data) to DIR/VARS_KB.dacpac.
#   2. A local SQL Server container starts, with its database files in DIR/mssql.
#   3. The schema is published into it, without the source's users, logins, roles and permissions:
#      they reference Windows accounts and logins a local server can't recreate.
#   4. The local server copies the rows over a temporary linked server to the source, then drops
#      the linked server so the source credentials don't stay in the copy.
#   5. A oni_dev login is created.
#
# DIR ends up holding mssql/, the .dacpac file, connection.env (settings and credentials for the
# copy, mode 600) and container-name. Remove the copy with scripts/db-drop-local.sh DIR.
#
# Requires: docker, sqlpackage (dotnet tool install -g microsoft.sqlpackage), sqlcmd, openssl.
# See "Working on a copy of the database" in README.md for setup.

set -euo pipefail

SCRIPT_DIR="$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"
PROJECT_DIR="$( cd -- "$SCRIPT_DIR/.." &> /dev/null && pwd )"

DATABASES=(VARS_KB)

IMAGE="${DB_COPY_IMAGE:-mcr.microsoft.com/mssql/server:2025-latest}"
PORT=11436
DIR=""

usage() { sed -n '6,9p' "$0" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --port) PORT="${2:?--port needs a value}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    *) DIR="$1"; shift ;;
  esac
done

# sqlpackage is a .NET tool built for one .NET major version; let it run on a newer installed one
export DOTNET_ROLL_FORWARD="${DOTNET_ROLL_FORWARD:-Major}"

for tool in docker sqlpackage sqlcmd openssl; do
  command -v "$tool" > /dev/null || { echo "$tool is required but not installed" >&2; exit 1; }
done

# Settings from .env, but values already in the environment win
ENV_SERVER="${DB_COPY_SERVER:-}" ENV_USER="${DB_COPY_USER:-}" ENV_PASSWORD="${DB_COPY_PASSWORD:-}"
if [ -f "$PROJECT_DIR/.env" ]; then
  # shellcheck disable=SC1091
  source "$PROJECT_DIR/.env"
fi
DB_COPY_SERVER="${ENV_SERVER:-${DB_COPY_SERVER:-}}"
DB_COPY_USER="${ENV_USER:-${DB_COPY_USER:-}}"
DB_COPY_PASSWORD="${ENV_PASSWORD:-${DB_COPY_PASSWORD:-}}"
: "${DB_COPY_SERVER:?is not set. Copy .env.example to .env and fill it in}"
: "${DB_COPY_USER:?is not set. Copy .env.example to .env and fill it in}"
: "${DB_COPY_PASSWORD:?is not set. Copy .env.example to .env and fill it in}"

SOURCE_HOST="${DB_COPY_SERVER%%:*}"
SOURCE_PORT=1433
[[ "$DB_COPY_SERVER" == *:* ]] && SOURCE_PORT="${DB_COPY_SERVER##*:}"
SOURCE_SERVER="$SOURCE_HOST,$SOURCE_PORT"
# The address the container uses to reach the source: a source on this machine is the Docker host
LINK_HOST="$SOURCE_HOST"
case "$SOURCE_HOST" in localhost|127.0.0.1) LINK_HOST=host.docker.internal ;; esac
LINK_SERVER="$LINK_HOST,$SOURCE_PORT"

if [ -z "$DIR" ]; then
  DIR="$(mktemp -d "${TMPDIR:-/tmp}/oni-db.XXXXXX")"
else
  mkdir -p "$DIR"
  if [ -n "$(ls -A "$DIR")" ]; then
    echo "$DIR is not empty; give an empty or new directory" >&2
    exit 1
  fi
fi
DIR="$( cd -- "$DIR" && pwd )"
case "$DIR/" in
  "$( cd -- "$PROJECT_DIR" && pwd )"/*)
    echo "$DIR is inside the repository; real data must not end up in git" >&2; exit 1 ;;
esac
mkdir -p "$DIR/mssql"
# A random suffix, so copies in directories with the same name don't collide
CONTAINER="oni-db-copy-$(openssl rand -hex 4)"
# Written first, so db-drop-local can clean up after a failed run too
echo "$CONTAINER" > "$DIR/container-name"

on_exit() {
  local status=$?
  if [ "$status" -ne 0 ]; then
    echo "--- Copy failed. To clean up and retry: just db-drop-local $(printf %q "$DIR")" >&2
  fi
}
trap on_exit EXIT

# T-SQL string literal contents: double any single quotes
sql_escape() { printf '%s' "$1" | sed "s/'/''/g"; }

source_sql() {
  SQLCMDPASSWORD="$DB_COPY_PASSWORD" sqlcmd -S "$SOURCE_SERVER" -U "$DB_COPY_USER" -C -b "$@"
}

echo "--- Copying ${DATABASES[*]} from $SOURCE_SERVER into $DIR"

# 1. Extract the schema only. Without data, sqlpackage skips the data-package checks that reject
#    the source's Windows users.
for db in "${DATABASES[@]}"; do
  echo "--- Extracting the schema of $db"
  sqlpackage /Action:Extract \
    /SourceServerName:"$SOURCE_SERVER" \
    /SourceDatabaseName:"$db" \
    /SourceUser:"$DB_COPY_USER" \
    /SourcePassword:"$DB_COPY_PASSWORD" \
    /SourceTrustServerCertificate:True \
    /TargetFile:"$DIR/$db.dacpac" \
    /p:ExtractAllTableData=False \
    /p:ExtractReferencedServerScopedElements=False \
    /p:VerifyExtraction=False
done

# 2. Start a local SQL Server whose database files are in DIR/mssql
# Random passwords with the upper, lower, digit and symbol SQL Server requires
SA_PASSWORD="Oni-$(openssl rand -hex 16)!"
APP_PASSWORD="Oni-$(openssl rand -hex 16)!"
echo "--- Starting $IMAGE as container $CONTAINER on port $PORT"
docker run -d --name "$CONTAINER" \
  --platform linux/amd64 \
  -e ACCEPT_EULA=Y \
  -e MSSQL_SA_PASSWORD="$SA_PASSWORD" \
  -e MSSQL_MEMORY_LIMIT_MB=4096 \
  -p "127.0.0.1:$PORT:1433" \
  -v "$DIR/mssql:/var/opt/mssql/data" \
  "$IMAGE" > /dev/null

local_sql() {
  SQLCMDPASSWORD="$SA_PASSWORD" sqlcmd -S "localhost,$PORT" -U sa -C -b "$@"
}

echo "--- Waiting for SQL Server to accept connections"
for i in $(seq 1 120); do
  if local_sql -l 2 -Q "select 1" > /dev/null 2>&1; then
    break
  fi
  if [ "$i" -eq 120 ]; then
    echo "SQL Server did not start; see: docker logs $CONTAINER" >&2
    exit 1
  fi
  sleep 1
done

# 3. Publish the schema, without the source's database options: some (e.g. Query Store's CUSTOM
#    capture mode) are refused by the container. Two options are carried over by hand because they
#    change how queries behave: the collation and the compatibility level.
for db in "${DATABASES[@]}"; do
  OPTIONS="$(source_sql -d "$db" -h -1 -W -Q "set nocount on; select concat(collation_name, ' ', compatibility_level) from sys.databases where name = db_name()")"
  [[ "$OPTIONS" =~ ^([A-Za-z0-9_]+)\ ([0-9]+)[[:space:]]*$ ]] || { echo "Unexpected options for $db: $OPTIONS" >&2; exit 1; }
  COLLATION="${BASH_REMATCH[1]}" LEVEL="${BASH_REMATCH[2]}"
  echo "--- Creating $db (collation $COLLATION, compatibility level $LEVEL)"
  local_sql -Q "create database [$db] collate $COLLATION"
  local_sql -Q "alter database [$db] set compatibility_level = $LEVEL; alter database [$db] set recovery simple"

  sqlpackage /Action:Publish \
    /TargetServerName:"localhost,$PORT" \
    /TargetDatabaseName:"$db" \
    /TargetUser:sa \
    /TargetPassword:"$SA_PASSWORD" \
    /TargetTrustServerCertificate:True \
    /SourceFile:"$DIR/$db.dacpac" \
    /p:ScriptDatabaseOptions=False \
    /p:ExcludeObjectTypes="Users;Logins;RoleMembership;Permissions;DatabaseRoles;ApplicationRoles;ServerRoles;ServerRoleMembership" \
    /p:IgnorePermissions=True \
    /p:IgnoreRoleMembership=True
done

# 4. Copy the rows through a linked server to the source.
# Read from stdin so the source password never appears in a file or on a command line
echo "--- Copying rows from $LINK_SERVER"
local_sql <<EOF
exec sp_addlinkedserver @server = N'DB_COPY_SOURCE', @srvproduct = N'', @provider = N'MSOLEDBSQL',
    @datasrc = N'$(sql_escape "$LINK_SERVER")', @provstr = N'TrustServerCertificate=Yes';
exec sp_addlinkedsrvlogin @rmtsrvname = N'DB_COPY_SOURCE', @useself = N'False', @locallogin = null,
    @rmtuser = N'$(sql_escape "$DB_COPY_USER")', @rmtpassword = N'$(sql_escape "$DB_COPY_PASSWORD")';
go
EOF

copy_rows() {
  local_sql -d "$1" <<EOF
set nocount on;
declare @sql nvarchar(max) = N'';
-- Load in any order: foreign keys and check constraints are off until every table is loaded
select @sql += N'alter table ' + quotename(s.name) + N'.' + quotename(t.name) + N' nocheck constraint all;'
from sys.tables t join sys.schemas s on s.schema_id = t.schema_id where t.is_ms_shipped = 0;
exec (@sql);

declare @id int, @name nvarchar(300), @cols nvarchar(max), @src nvarchar(max), @rows bigint, @msg nvarchar(2048);
declare tables_cursor cursor local static for
    select t.object_id, quotename(s.name) + N'.' + quotename(t.name)
    from sys.tables t join sys.schemas s on s.schema_id = t.schema_id where t.is_ms_shipped = 0 order by t.name;
open tables_cursor;
fetch next from tables_cursor into @id, @name;
while @@fetch_status = 0
begin
    -- Computed and rowversion columns are recalculated, not copied
    select @cols = stuff((
        select N', ' + quotename(c.name) from sys.columns c
        where c.object_id = @id and c.is_computed = 0 and type_name(c.system_type_id) <> N'timestamp'
        order by c.column_id for xml path(''), type).value('.', 'nvarchar(max)'), 1, 2, N'');

    -- openquery runs the select on the source
    set @src = N'select ' + @cols + N' from [$1].' + @name;
    set @sql = N'insert into ' + @name + N' with (tablock) (' + @cols + N') select ' + @cols
        + N' from openquery([DB_COPY_SOURCE], N''' + replace(@src, N'''', N'''''') + N'''); set @rows = @@rowcount;';
    if objectproperty(@id, 'TableHasIdentity') = 1
        set @sql = N'set identity_insert ' + @name + N' on; ' + @sql + N' set identity_insert ' + @name + N' off;';
    exec sp_executesql @sql, N'@rows bigint output', @rows = @rows output;

    set @msg = N'    $1.' + @name + N': ' + convert(nvarchar(20), @rows) + N' rows';
    raiserror (N'%s', 0, 1, @msg) with nowait;
    fetch next from tables_cursor into @id, @name;
end
close tables_cursor;

-- Turn the constraints back on and check the copied rows against them
declare constraint_cursor cursor local static for
    select quotename(s.name) + N'.' + quotename(t.name)
    from sys.tables t join sys.schemas s on s.schema_id = t.schema_id where t.is_ms_shipped = 0;
open constraint_cursor;
fetch next from constraint_cursor into @name;
while @@fetch_status = 0
begin
    begin try
        exec (N'alter table ' + @name + N' with check check constraint all;');
    end try
    begin catch
        -- Keep the copy usable: enable without checking, and say which table has rows that fail.
        -- Rows written to the source during the copy can cause this.
        exec (N'alter table ' + @name + N' check constraint all;');
        set @msg = N'    WARNING: ' + @name + N' has rows that fail its constraints: ' + error_message();
        raiserror (N'%s', 0, 1, @msg) with nowait;
    end catch
    fetch next from constraint_cursor into @name;
end
close constraint_cursor;
go
EOF
}

ROWS_OK=true
for db in "${DATABASES[@]}"; do
  copy_rows "$db" || { ROWS_OK=false; break; }
done
# Drop the linked server even if the rows failed, so the source credentials don't stay in the copy
local_sql -Q "exec sp_dropserver N'DB_COPY_SOURCE', N'droplogins'"
$ROWS_OK || { echo "Copying rows failed" >&2; exit 1; }

# 5. The login oni uses
local_sql <<EOF
create login [oni_dev] with password = '$APP_PASSWORD', default_database = [VARS_KB];
go
use [VARS_KB];
create user [oni_dev] for login [oni_dev];
alter role db_owner add member [oni_dev];
go
EOF

umask 077
cat > "$DIR/connection.env" <<EOF
# Local copy of ${DATABASES[*]} from $SOURCE_SERVER, made $(date -u +%Y-%m-%dT%H:%M:%SZ)
DB_COPY_PORT=$PORT
DATABASE_DRIVER="com.microsoft.sqlserver.jdbc.SQLServerDriver"
DATABASE_URL="jdbc:sqlserver://localhost:$PORT;databaseName=VARS_KB;encrypt=false;trustServerCertificate=true"
DATABASE_USER=oni_dev
DATABASE_PASSWORD='$APP_PASSWORD'
# Administrator of the local container
SA_PASSWORD='$SA_PASSWORD'
EOF

cat <<EOF
--- Done. ${DATABASES[*]} is copied to container $CONTAINER, with its files in $DIR

    Server:       localhost,$PORT
    Credentials:  $DIR/connection.env

Run oni against the copy (this applies any pending Flyway migrations to the copy):
    just db-run-local $(printf %q "$DIR")
Remove the copy:
    just db-drop-local $(printf %q "$DIR")
EOF
