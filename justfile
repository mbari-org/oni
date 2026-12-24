# justfile for oni
# Run `just` (or `just --list`) to see available recipes.

set positional-arguments

# Show available recipes
default:
    @just --list

# Run every test: unit, PostgreSQL and SQL Server (needs Docker)
test:
    sbt testFull

# Build the app locally, into oni/target/universal/stage
stage:
    sbt stage

# Build the Docker image and PUSH it to Docker Hub (run `docker login` first). HEAD must be the newest release tag
build:
    ./scripts/build.sh

# Tag HEAD as the next version: patch (default), minor or major. Needs a clean, pushed main; pushes nothing
release bump="patch":
    ./scripts/release.sh "$@"

# Copy the knowledgebase database into a local SQL Server container ([--port PORT] [DIR])
db-copy-local *args:
    ./scripts/db-copy-local.sh "$@"

# Build and run oni against a copy made by db-copy-local (applies pending migrations to it)
db-run-local dir:
    ./scripts/db-run-local.sh "$@"

# Remove a copy made by db-copy-local: its container and its directory
db-drop-local dir:
    ./scripts/db-drop-local.sh "$@"
