#!/bin/sh

set -eu
umask 077

if [ "${LONGO_AUDIT_FILESYSTEM:-}" != "1" ]; then
    echo "Set LONGO_AUDIT_FILESYSTEM=1 to run destructive isolated-volume probes" >&2
    exit 2
fi

repo_root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
java_bin=${JAVA_HOME:+$JAVA_HOME/bin/}java
if ! command -v "$java_bin" >/dev/null 2>&1; then
    echo "Java was not found; set JAVA_HOME to a JDK 17+ installation" >&2
    exit 2
fi
if [ ! -x "$repo_root/mvnw" ]; then
    echo "The repository Maven wrapper was not found" >&2
    exit 2
fi

crash_records=${LONGO_AUDIT_CRASH_RECORDS:-32}
soak_records=${LONGO_AUDIT_SOAK_RECORDS:-10000}
case "$crash_records" in
    ''|*[!0-9]*|0) echo "Crash record count must be positive" >&2; exit 2 ;;
esac
case "$soak_records" in
    ''|*[!0-9]*|0) echo "Soak record count must be positive" >&2; exit 2 ;;
esac
if [ "$crash_records" -gt 1000 ]; then
    echo "Crash record count must not exceed 1000" >&2
    exit 2
fi
if [ "$soak_records" -gt 200000 ]; then
    echo "Soak record count must not exceed 200000" >&2
    exit 2
fi

owned_root=
attached_device=
cleanup() {
    if [ -n "$attached_device" ]; then
        hdiutil detach "$attached_device" >/dev/null 2>&1 || true
    fi
    if [ -n "$owned_root" ]; then
        case "$owned_root" in
            */longo-audit.*)
                rm -rf -- "$owned_root"
                ;;
            *)
                echo "Refusing to remove unexpected probe directory: $owned_root" >&2
                ;;
        esac
    fi
}
trap cleanup EXIT HUP INT TERM

if [ -n "${LONGO_AUDIT_VOLUME:-}" ]; then
    audit_volume=$LONGO_AUDIT_VOLUME
    if [ ! -d "$audit_volume" ]; then
        echo "LONGO_AUDIT_VOLUME must be an existing directory" >&2
        exit 2
    fi
else
    if [ "$(uname -s)" != "Darwin" ]; then
        echo "Provide an isolated <=128 MiB LONGO_AUDIT_VOLUME on non-macOS hosts" >&2
        exit 2
    fi
    owned_root=$(mktemp -d "${TMPDIR:-/tmp}/longo-audit.XXXXXX")
    audit_volume=$owned_root/volume
    audit_image=$owned_root/audit.dmg
    mkdir -m 700 "$audit_volume"
    volume_name="CFAUDIT_$$"
    hdiutil create -quiet -size 16m -fs HFS+ \
        -volname "$volume_name" "$audit_image"
    attach_output=$(hdiutil attach -nobrowse -owners on \
        -mountpoint "$audit_volume" "$audit_image")
    attached_device=$(printf '%s\n' "$attach_output" \
        | awk '$1 ~ /^\/dev\// {print $1; exit}')
    if [ -z "$attached_device" ]; then
        echo "Could not identify the attached audit probe device" >&2
        exit 1
    fi
fi

evidence_dir=$repo_root/longo-governance/target/persistent-audit-conformance
mkdir -p "$evidence_dir"
archive_file=$evidence_dir/archive.cfaudit
soak_file=$evidence_dir/soak.cfaudit
disk_report=$evidence_dir/disk-full.json
soak_report=$evidence_dir/soak.json
rm -f -- "$archive_file" "$soak_file" "$disk_report" "$soak_report"

cd "$repo_root"
"$repo_root/mvnw" -q -pl :longo-governance -am -DskipTests test-compile

probe_classpath="longo-governance/target/test-classes:longo-governance/target/classes:longo-api/target/classes:longo-harness/target/classes:longo-core/target/classes:testing/longo-testkit/target/classes"
probe_class=io.github.ohyusu.longo.governance.attestation.PersistentAuditFilesystemProbe
crash_file=$audit_volume/process-crash.cfaudit

"$java_bin" -cp "$probe_classpath" "$probe_class" \
    crash-write "$crash_file" "$crash_records"
"$java_bin" -cp "$probe_classpath" "$probe_class" \
    inspect "$crash_file" "$crash_records"
"$java_bin" -cp "$probe_classpath" "$probe_class" \
    archive-copy "$crash_file" "$archive_file" "$crash_records"
"$java_bin" -cp "$probe_classpath" "$probe_class" \
    disk-full "$audit_volume" "$disk_report"
"$java_bin" -cp "$probe_classpath" "$probe_class" \
    soak "$soak_file" "$soak_records" "$soak_report"

echo "Persistent audit filesystem conformance passed"
echo "Evidence: $disk_report"
echo "Evidence: $soak_report"
