#!/usr/bin/env sh

set -eu
umask 077

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

if [ "${LONGO_POSTGRES_BACKUP_RESTORE:-}" != "1" ]; then
    echo "Backup/restore conformance requires explicit opt-in" >&2
    exit 1
fi

require_value() {
    value_name=$1
    value=$2
    if [ -z "$value" ]; then
        echo "Missing required environment variable: $value_name" >&2
        exit 1
    fi
}
require_value POSTGRES_SOURCE_DATABASE "${POSTGRES_SOURCE_DATABASE:-}"
require_value POSTGRES_RESTORE_DATABASE "${POSTGRES_RESTORE_DATABASE:-}"

source_database=$POSTGRES_SOURCE_DATABASE
restore_database=$POSTGRES_RESTORE_DATABASE
for database_name in "$source_database" "$restore_database"; do
    case "$database_name" in
        postgres|template*|*[!a-z0-9_]*|'')
            echo "Backup/restore requires dedicated lowercase database names" >&2
            exit 1
            ;;
    esac
    case "$database_name" in
        [a-z]*) ;;
        *)
            echo "Backup/restore database names must begin with a letter" >&2
            exit 1
            ;;
    esac
    if [ "${#database_name}" -gt 63 ]; then
        echo "Backup/restore database names must not exceed 63 characters" >&2
        exit 1
    fi
done
if [ "$source_database" = "$restore_database" ]; then
    echo "Source and restored databases must be different" >&2
    exit 1
fi

for command_name in awk mktemp tr wc; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Backup/restore conformance requires: $command_name" >&2
        exit 1
    fi
done

container_id=${POSTGRES_CONTAINER_ID:-}
if [ -n "$container_id" ]; then
    case "$container_id" in
        *[!a-f0-9]*|'')
            echo "POSTGRES_CONTAINER_ID must be lowercase hexadecimal" >&2
            exit 1
            ;;
    esac
    id_length=${#container_id}
    if [ "$id_length" -lt 12 ] || [ "$id_length" -gt 64 ]; then
        echo "POSTGRES_CONTAINER_ID must contain 12-64 characters" >&2
        exit 1
    fi
    if ! command -v docker >/dev/null 2>&1; then
        echo "Container backup/restore conformance requires docker" >&2
        exit 1
    fi
    run_database_command() {
        if [ "$1" = pg_restore ]; then
            docker exec -i "$container_id" "$@"
        else
            docker exec "$container_id" "$@"
        fi
    }
else
    for command_name in pg_dump pg_restore createdb; do
        if ! command -v "$command_name" >/dev/null 2>&1; then
            echo "Backup/restore conformance requires: $command_name" >&2
            exit 1
        fi
    done
    run_database_command() {
        "$@"
    }
fi

if command -v sha256sum >/dev/null 2>&1; then
    sha256_command=sha256sum
elif command -v shasum >/dev/null 2>&1; then
    sha256_command='shasum -a 256'
else
    echo "Backup/restore conformance requires sha256sum or shasum" >&2
    exit 1
fi

tool_version=$(run_database_command pg_dump --version)
case "$tool_version" in
    *' 17.11'*) ;;
    *)
        echo "Backup/restore conformance requires PostgreSQL 17.11 tools: $tool_version" >&2
        exit 1
        ;;
esac

postgres_host=${POSTGRES_HOST:-localhost}
postgres_port=${POSTGRES_PORT:-5432}
case "$postgres_host" in
    *[!A-Za-z0-9._-]*|'')
        echo "POSTGRES_HOST contains unsupported characters" >&2
        exit 1
        ;;
esac
case "$postgres_port" in
    *[!0-9]*|'')
        echo "POSTGRES_PORT must be numeric" >&2
        exit 1
        ;;
esac
if [ "${#postgres_port}" -gt 5 ] \
    || [ "$postgres_port" -lt 1 ] \
    || [ "$postgres_port" -gt 65535 ]; then
    echo "POSTGRES_PORT must be in [1, 65535]" >&2
    exit 1
fi
postgres_user=${POSTGRES_USER:-postgres}
postgres_password=${POSTGRES_PASSWORD:-}
export PGPASSWORD=$postgres_password
source_url="jdbc:postgresql://$postgres_host:$postgres_port/$source_database"
restore_url="jdbc:postgresql://$postgres_host:$postgres_port/$restore_database"

evidence_dir=$(mktemp -d /tmp/longo-postgres-backup.XXXXXX)
cleanup() {
    case "$evidence_dir" in
        /tmp/longo-postgres-backup.*) rm -rf "$evidence_dir" ;;
        *) echo "Refusing to remove unexpected temporary path: $evidence_dir" >&2 ;;
    esac
}
trap cleanup 0
trap 'exit 130' INT TERM HUP
dump_file="$evidence_dir/session.dump"

run_probe() {
    phase=$1
    database_url=$2
    database_name=$3
    "$project_root/mvnw" -B -ntp -Psession-postgres \
        -pl :longo-session-postgres -am \
        -Dit.test=PostgresRecoveryProbe \
        -Dsurefire.reportNameSuffix="logical-backup-$phase" \
        -Dlongo.test.postgres.url="$database_url" \
        -Dlongo.test.postgres.user="$postgres_user" \
        -Dlongo.test.postgres.password="$postgres_password" \
        -Dlongo.test.postgres.database="$database_name" \
        -Dlongo.test.postgres.allowRecovery=true \
        -Dlongo.test.postgres.recoveryPhase="$phase" \
        -Dlongo.test.postgres.recoveryScenario=logical-backup \
        verify
}

run_probe seed "$source_url" "$source_database"

if [ -n "$container_id" ]; then
    run_database_command pg_dump \
        --username="$postgres_user" \
        --format=custom \
        --no-owner \
        --no-privileges \
        "$source_database" > "$dump_file"
else
    run_database_command pg_dump \
        --host="$postgres_host" \
        --port="$postgres_port" \
        --username="$postgres_user" \
        --format=custom \
        --no-owner \
        --no-privileges \
        "$source_database" > "$dump_file"
fi
if [ ! -s "$dump_file" ]; then
    echo "PostgreSQL backup is empty" >&2
    exit 1
fi

if [ -n "$container_id" ]; then
    run_database_command createdb \
        --username="$postgres_user" \
        "$restore_database"
    run_database_command pg_restore \
        --username="$postgres_user" \
        --dbname="$restore_database" \
        --exit-on-error \
        --single-transaction < "$dump_file"
else
    run_database_command createdb \
        --host="$postgres_host" \
        --port="$postgres_port" \
        --username="$postgres_user" \
        "$restore_database"
    run_database_command pg_restore \
        --host="$postgres_host" \
        --port="$postgres_port" \
        --username="$postgres_user" \
        --dbname="$restore_database" \
        --exit-on-error \
        --single-transaction < "$dump_file"
fi

run_probe verify "$restore_url" "$restore_database"

# shellcheck disable=SC2086
dump_sha256=$($sha256_command "$dump_file" | awk '{ print $1 }')
dump_bytes=$(wc -c < "$dump_file" | tr -d ' ')
printf 'PostgreSQL backup restore conformance verified: tool=17.11 bytes=%s sha256=%s restored-database-retained=1\n' \
    "$dump_bytes" "$dump_sha256"
