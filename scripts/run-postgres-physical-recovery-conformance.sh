#!/usr/bin/env sh

set -eu
umask 077

project_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
cd "$project_root"

if [ "${LONGO_POSTGRES_PHYSICAL_RECOVERY:-}" != "1" ]; then
    echo "Physical recovery conformance requires explicit opt-in" >&2
    exit 1
fi

for command_name in \
    awk cp createdb initdb install mktemp perl pg_basebackup pg_ctl \
    pg_isready pg_verifybackup psql rm sleep tail touch
do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Physical recovery conformance requires: $command_name" >&2
        exit 1
    fi
done

for postgres_command in \
    createdb initdb pg_basebackup pg_ctl pg_isready pg_verifybackup psql
do
    tool_version=$($postgres_command --version)
    case "$tool_version" in
        *' 17.11'*) ;;
        *)
            echo "Physical recovery requires PostgreSQL 17.11 tools: $tool_version" >&2
            exit 1
            ;;
    esac
done

ha_primary_port=${POSTGRES_HA_PRIMARY_PORT:-55440}
ha_standby_port=${POSTGRES_HA_STANDBY_PORT:-55441}
pitr_primary_port=${POSTGRES_PITR_PRIMARY_PORT:-55442}
pitr_restore_port=${POSTGRES_PITR_RESTORE_PORT:-55443}
for postgres_port in \
    "$ha_primary_port" "$ha_standby_port" \
    "$pitr_primary_port" "$pitr_restore_port"
do
    case "$postgres_port" in
        *[!0-9]*|'')
            echo "PostgreSQL recovery ports must be numeric" >&2
            exit 1
            ;;
    esac
    if [ "${#postgres_port}" -gt 5 ] \
        || [ "$postgres_port" -lt 1 ] \
        || [ "$postgres_port" -gt 65535 ]; then
        echo "PostgreSQL recovery ports must be in [1, 65535]" >&2
        exit 1
    fi
    if pg_isready -h 127.0.0.1 -p "$postgres_port" >/dev/null 2>&1; then
        echo "PostgreSQL recovery port is already in use: $postgres_port" >&2
        exit 1
    fi
done
if [ "$ha_primary_port" = "$ha_standby_port" ] \
    || [ "$ha_primary_port" = "$pitr_primary_port" ] \
    || [ "$ha_primary_port" = "$pitr_restore_port" ] \
    || [ "$ha_standby_port" = "$pitr_primary_port" ] \
    || [ "$ha_standby_port" = "$pitr_restore_port" ] \
    || [ "$pitr_primary_port" = "$pitr_restore_port" ]; then
    echo "PostgreSQL recovery ports must be distinct" >&2
    exit 1
fi

ha_database=${POSTGRES_HA_DATABASE:-compileflow_agent_ha_it}
pitr_database=${POSTGRES_PITR_DATABASE:-compileflow_agent_pitr_it}
for database_name in "$ha_database" "$pitr_database"; do
    case "$database_name" in
        postgres|template*|*[!a-z0-9_]*|'')
            echo "Physical recovery requires dedicated lowercase databases" >&2
            exit 1
            ;;
    esac
    case "$database_name" in
        [a-z]*) ;;
        *)
            echo "Physical recovery database names must begin with a letter" >&2
            exit 1
            ;;
    esac
    if [ "${#database_name}" -gt 63 ]; then
        echo "Physical recovery database names must not exceed 63 characters" >&2
        exit 1
    fi
done
if [ "$ha_database" = "$pitr_database" ]; then
    echo "HA and PITR databases must have different names" >&2
    exit 1
fi

restore_point=${POSTGRES_PITR_RESTORE_POINT:-compileflow_agent_before_loss}
case "$restore_point" in
    [a-z]*) ;;
    *)
        echo "PITR restore point must begin with a lowercase letter" >&2
        exit 1
        ;;
esac
case "$restore_point" in
    *[!a-z0-9_]*|'')
        echo "PITR restore point must be lowercase alphanumeric/underscore" >&2
        exit 1
        ;;
esac
if [ "${#restore_point}" -gt 63 ]; then
    echo "PITR restore point must not exceed 63 characters" >&2
    exit 1
fi

recovery_root=$(mktemp -d /tmp/longo-postgres-recovery.XXXXXX)
ha_primary_data=$recovery_root/ha-primary
ha_standby_data=$recovery_root/ha-standby
pitr_primary_data=$recovery_root/pitr-primary
pitr_base_data=$recovery_root/pitr-base
pitr_restore_data=$recovery_root/pitr-restore
pitr_archive_dir=$recovery_root/pitr-archive

stop_owned_cluster() {
    data_dir=$1
    if [ ! -e "$data_dir/PG_VERSION" ] && [ ! -e "$data_dir/postmaster.pid" ]; then
        return 0
    fi
    if pg_ctl -D "$data_dir" status >/dev/null 2>&1; then
        pg_ctl -D "$data_dir" stop -m immediate -w -t 60 >/dev/null 2>&1 || return 1
    else
        [ "$?" -eq 3 ] || return 1
    fi
    if pg_ctl -D "$data_dir" status >/dev/null 2>&1; then
        return 1
    else
        [ "$?" -eq 3 ] && [ ! -e "$data_dir/postmaster.pid" ]
    fi
}

cleanup() {
    exit_code=$?
    trap - 0 INT TERM HUP
    cleanup_failed=false
    for cluster in "$ha_standby_data" "$ha_primary_data" "$pitr_restore_data" "$pitr_primary_data"
    do
        if ! stop_owned_cluster "$cluster"; then
            echo "Could not confirm PostgreSQL shutdown in $cluster. Retaining $recovery_root" >&2
            cleanup_failed=true
            if [ "$exit_code" -eq 0 ]; then exit_code=1; fi
        fi
    done
    if [ "$exit_code" -ne 0 ]; then
        for log_file in \
            "$recovery_root/ha-primary.log" \
            "$recovery_root/ha-standby.log" \
            "$recovery_root/pitr-primary.log" \
            "$recovery_root/pitr-restore.log"
        do
            if [ -f "$log_file" ]; then
                echo "PostgreSQL recovery failure log: $log_file" >&2
                tail -n 100 "$log_file" >&2 || true
            fi
        done
    fi
    if [ "$cleanup_failed" = true ]; then exit "$exit_code"; fi
    case "$recovery_root" in
        /tmp/longo-postgres-recovery.*)
            rm -rf "$recovery_root"
            ;;
        *)
            echo "Refusing to remove unexpected recovery path: $recovery_root" >&2
            ;;
    esac
    exit "$exit_code"
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

now_seconds() {
    perl -MTime::HiRes=time -e 'printf "%.6f", time'
}

elapsed_millis() {
    awk -v started="$1" -v finished="$2" \
        'BEGIN { printf "%.0f", (finished-started)*1000 }'
}

run_recovery_probe() {
    probe_port=$1
    probe_database=$2
    probe_phase=$3
    probe_scenario=$4
    "$project_root/mvnw" -B -ntp -q -Psession-postgres \
        -pl :longo-session-postgres -am \
        -Dit.test=PostgresRecoveryProbe \
        -Dsurefire.reportNameSuffix="$probe_scenario-$probe_phase" \
        -Dlongo.test.postgres.url="jdbc:postgresql://127.0.0.1:$probe_port/$probe_database" \
        -Dlongo.test.postgres.user=postgres \
        -Dlongo.test.postgres.database="$probe_database" \
        -Dlongo.test.postgres.allowRecovery=true \
        -Dlongo.test.postgres.recoveryPhase="$probe_phase" \
        -Dlongo.test.postgres.recoveryScenario="$probe_scenario" \
        verify
}

initdb -D "$ha_primary_data" -U postgres \
    --auth-local=trust --auth-host=trust --data-checksums >/dev/null
pg_ctl -D "$ha_primary_data" -l "$recovery_root/ha-primary.log" \
    -o "-p $ha_primary_port -h 127.0.0.1 -c wal_level=replica -c max_wal_senders=5 -c max_replication_slots=5 -c hot_standby=on" \
    -w start >/dev/null
createdb -h 127.0.0.1 -p "$ha_primary_port" \
    -U postgres "$ha_database"
run_recovery_probe \
    "$ha_primary_port" "$ha_database" seed streaming-failover

pg_basebackup -D "$ha_standby_data" \
    -h 127.0.0.1 -p "$ha_primary_port" -U postgres \
    -X stream -R -C -S compileflow_agent_gate_slot \
    --checkpoint=fast >/dev/null
pg_ctl -D "$ha_standby_data" -l "$recovery_root/ha-standby.log" \
    -o "-p $ha_standby_port -h 127.0.0.1 -c hot_standby=on" \
    -w start >/dev/null

psql -h 127.0.0.1 -p "$ha_primary_port" \
    -U postgres -d "$ha_database" -v ON_ERROR_STOP=1 \
    -c "CREATE TABLE compileflow_replication_marker (id integer PRIMARY KEY); INSERT INTO compileflow_replication_marker VALUES (1);" \
    >/dev/null
target_lsn=$(psql -h 127.0.0.1 -p "$ha_primary_port" \
    -U postgres -d "$ha_database" -Atqc \
    'select pg_current_wal_flush_lsn()')
replayed=0
attempt=0
while [ "$attempt" -lt 300 ]; do
    state=$(psql -h 127.0.0.1 -p "$ha_standby_port" \
        -U postgres -d "$ha_database" -Atqc \
        "select pg_is_in_recovery() and pg_last_wal_replay_lsn() >= '$target_lsn'::pg_lsn and to_regclass('compileflow_replication_marker') is not null and exists (select 1 from compileflow_replication_marker where id = 1)" \
        2>/dev/null || true)
    if [ "$state" = "t" ]; then
        replayed=1
        break
    fi
    attempt=$((attempt + 1))
    sleep 0.1
done
if [ "$replayed" -ne 1 ]; then
    echo "Standby did not replay the committed marker within 30 seconds" >&2
    exit 1
fi

set +e
standby_write=$(psql -h 127.0.0.1 -p "$ha_standby_port" \
    -U postgres -d "$ha_database" -v ON_ERROR_STOP=1 \
    -c 'insert into compileflow_replication_marker values (2)' 2>&1)
standby_write_code=$?
set -e
if [ "$standby_write_code" -eq 0 ]; then
    echo "Hot standby unexpectedly accepted a write" >&2
    exit 1
fi
case "$standby_write" in
    *'read-only transaction'*) ;;
    *)
        echo "Hot standby failed for an unexpected reason: $standby_write" >&2
        exit 1
        ;;
esac

pg_ctl -D "$ha_primary_data" stop -m immediate -w >/dev/null
promotion_started=$(now_seconds)
pg_ctl -D "$ha_standby_data" promote -w -t 60 >/dev/null
promotion_finished=$(now_seconds)
run_recovery_probe \
    "$ha_standby_port" "$ha_database" verify streaming-failover
ha_recovery_state=$(psql -h 127.0.0.1 -p "$ha_standby_port" \
    -U postgres -d "$ha_database" -Atqc 'select pg_is_in_recovery()')
ha_timeline=$(psql -h 127.0.0.1 -p "$ha_standby_port" \
    -U postgres -d "$ha_database" -Atqc \
    'select timeline_id from pg_control_checkpoint()')
if [ "$ha_recovery_state" != "f" ] || [ "$ha_timeline" -le 1 ]; then
    echo "Promoted standby did not enter a new writable timeline" >&2
    exit 1
fi
promotion_millis=$(elapsed_millis \
    "$promotion_started" "$promotion_finished")
printf 'PostgreSQL streaming failover verified: version=17.11 replay-lsn=%s promoted-timeline=%s promotion-ms=%s standby-write-rejected=1\n' \
    "$target_lsn" "$ha_timeline" "$promotion_millis"
pg_ctl -D "$ha_standby_data" stop -m fast -w >/dev/null

install -d -m 700 "$pitr_archive_dir"
initdb -D "$pitr_primary_data" -U postgres \
    --auth-local=trust --auth-host=trust --data-checksums >/dev/null
pg_ctl -D "$pitr_primary_data" -l "$recovery_root/pitr-primary.log" \
    -o "-p $pitr_primary_port -h 127.0.0.1 -c wal_level=replica -c archive_mode=on -c archive_timeout=1s -c max_wal_senders=5" \
    -w start >/dev/null

archive_command="test ! -f $pitr_archive_dir/%f && cp %p $pitr_archive_dir/%f"
restore_command="cp $pitr_archive_dir/%f %p"
psql -h 127.0.0.1 -p "$pitr_primary_port" -U postgres -d postgres \
    -v ON_ERROR_STOP=1 \
    -c "ALTER SYSTEM SET archive_command TO '$archive_command'" >/dev/null
psql -h 127.0.0.1 -p "$pitr_primary_port" -U postgres -d postgres \
    -v ON_ERROR_STOP=1 \
    -c "ALTER SYSTEM SET restore_command TO '$restore_command'" >/dev/null
psql -h 127.0.0.1 -p "$pitr_primary_port" -U postgres -d postgres \
    -v ON_ERROR_STOP=1 -c 'SELECT pg_reload_conf()' >/dev/null
psql -h 127.0.0.1 -p "$pitr_primary_port" -U postgres -d postgres \
    -v ON_ERROR_STOP=1 \
    -c "ALTER SYSTEM SET recovery_target_name TO '$restore_point'" >/dev/null
psql -h 127.0.0.1 -p "$pitr_primary_port" -U postgres -d postgres \
    -v ON_ERROR_STOP=1 \
    -c "ALTER SYSTEM SET recovery_target_action TO 'promote'" >/dev/null
psql -h 127.0.0.1 -p "$pitr_primary_port" -U postgres -d postgres \
    -v ON_ERROR_STOP=1 \
    -c "ALTER SYSTEM SET recovery_target_timeline TO 'current'" >/dev/null

createdb -h 127.0.0.1 -p "$pitr_primary_port" \
    -U postgres "$pitr_database"
pg_basebackup -D "$pitr_base_data" \
    -h 127.0.0.1 -p "$pitr_primary_port" -U postgres \
    -X stream --checkpoint=fast >/dev/null
pg_verifybackup "$pitr_base_data" >/dev/null
run_recovery_probe "$pitr_primary_port" "$pitr_database" seed pitr

target_wal=$(psql -h 127.0.0.1 -p "$pitr_primary_port" \
    -U postgres -d "$pitr_database" -Atqc \
    "select pg_walfile_name(pg_create_restore_point('$restore_point'))")
psql -h 127.0.0.1 -p "$pitr_primary_port" \
    -U postgres -d "$pitr_database" -Atqc 'select pg_switch_wal()' \
    >/dev/null
target_archived=0
attempt=0
while [ "$attempt" -lt 300 ]; do
    if [ -f "$pitr_archive_dir/$target_wal" ]; then
        target_archived=1
        break
    fi
    attempt=$((attempt + 1))
    sleep 0.1
done
if [ "$target_archived" -ne 1 ]; then
    echo "Restore-point WAL was not archived within 30 seconds" >&2
    exit 1
fi

psql -h 127.0.0.1 -p "$pitr_primary_port" \
    -U postgres -d "$pitr_database" -v ON_ERROR_STOP=1 \
    -c "DELETE FROM compileflow_agent_session WHERE namespace_key = decode('007200650063006f0076006500720079002d00700072006f00620065', 'hex'); CREATE TABLE compileflow_post_target_loss (id integer PRIMARY KEY); INSERT INTO compileflow_post_target_loss VALUES (1);" \
    >/dev/null
remaining=$(psql -h 127.0.0.1 -p "$pitr_primary_port" \
    -U postgres -d "$pitr_database" -Atqc \
    "select count(*) from compileflow_agent_session where namespace_key = decode('007200650063006f0076006500720079002d00700072006f00620065', 'hex')")
if [ "$remaining" -ne 0 ]; then
    echo "Post-target loss injection did not remove the source fixture" >&2
    exit 1
fi
loss_wal=$(psql -h 127.0.0.1 -p "$pitr_primary_port" \
    -U postgres -d "$pitr_database" -Atqc \
    'select pg_walfile_name(pg_current_wal_lsn())')
psql -h 127.0.0.1 -p "$pitr_primary_port" \
    -U postgres -d "$pitr_database" -Atqc 'select pg_switch_wal()' \
    >/dev/null
loss_archived=0
attempt=0
while [ "$attempt" -lt 300 ]; do
    if [ -f "$pitr_archive_dir/$loss_wal" ]; then
        loss_archived=1
        break
    fi
    attempt=$((attempt + 1))
    sleep 0.1
done
if [ "$loss_archived" -ne 1 ]; then
    echo "Post-target loss WAL was not archived within 30 seconds" >&2
    exit 1
fi

pg_ctl -D "$pitr_primary_data" stop -m fast -w >/dev/null
install -d -m 700 "$pitr_restore_data"
cp -R "$pitr_base_data/." "$pitr_restore_data"
touch "$pitr_restore_data/recovery.signal"
recovery_started=$(now_seconds)
pg_ctl -D "$pitr_restore_data" -l "$recovery_root/pitr-restore.log" \
    -o "-p $pitr_restore_port -h 127.0.0.1" \
    -w -t 60 start >/dev/null
recovered=0
attempt=0
while [ "$attempt" -lt 600 ]; do
    state=$(psql -h 127.0.0.1 -p "$pitr_restore_port" \
        -U postgres -d "$pitr_database" -Atqc \
        "select not pg_is_in_recovery() and to_regclass('compileflow_post_target_loss') is null" \
        2>/dev/null || true)
    if [ "$state" = "t" ]; then
        recovered=1
        break
    fi
    attempt=$((attempt + 1))
    sleep 0.1
done
if [ "$recovered" -ne 1 ]; then
    echo "PITR did not promote at the named restore point within 60 seconds" >&2
    exit 1
fi
recovery_finished=$(now_seconds)
if [ -e "$pitr_restore_data/recovery.signal" ]; then
    echo "PITR left recovery.signal after promotion" >&2
    exit 1
fi
run_recovery_probe "$pitr_restore_port" "$pitr_database" verify pitr
pitr_timeline=$(psql -h 127.0.0.1 -p "$pitr_restore_port" \
    -U postgres -d "$pitr_database" -Atqc \
    'select timeline_id from pg_control_checkpoint()')
if [ "$pitr_timeline" -le 1 ]; then
    echo "PITR did not promote onto a new timeline" >&2
    exit 1
fi
pitr_millis=$(elapsed_millis "$recovery_started" "$recovery_finished")
printf 'PostgreSQL PITR verified: version=17.11 restore-point=%s target-wal=%s post-target-loss-excluded=1 promoted-timeline=%s recovery-ms=%s base-manifest-verified=1\n' \
    "$restore_point" "$target_wal" "$pitr_timeline" "$pitr_millis"

printf 'PostgreSQL physical recovery conformance verified: streaming-failover=1 pitr=1 domain-recovery=1\n'
