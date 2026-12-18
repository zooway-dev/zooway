#!/usr/bin/env bash
set -euo pipefail

mode=${1:?Usage: train-aot.sh standalone|cluster}

pg_bin=$(echo /usr/lib/postgresql/*/bin)
[[ -d $pg_bin ]] || { echo "PostgreSQL binaries not found under /usr/lib/postgresql" >&2; exit 1; }

db_pass="aot-train-ephemeral-db-pass"
admin_tok="0000000000000000000000000000000000000000000000000000000000000001"
svc_tok="0000000000000000000000000000000000000000000000000000000000000002"
cred_key="0000000000000000000000000000000000000000000000000000000000000003"

pg_started=false
pids=()

cleanup() {
    for p in "${pids[@]:-}"; do
        kill -TERM "$p" 2>/dev/null || true
    done
    if $pg_started; then
        su - postgres -c "'$pg_bin/pg_ctl' -D /tmp/aot-pgdata -m immediate stop >/dev/null 2>&1" || true
    fi
    rm -rf /tmp/aot-pgdata /tmp/aot-pgpass /tmp/aot-pg.log /tmp/aot-logs /tmp/aot-*.aotconf
}
trap cleanup EXIT

rm -rf /tmp/aot-pgdata /tmp/aot-logs
mkdir -p /tmp/aot-pgdata /tmp/aot-logs
printf '%s\n' "$db_pass" > /tmp/aot-pgpass
chown -R postgres:postgres /tmp/aot-pgdata /tmp/aot-pgpass
chmod 600 /tmp/aot-pgpass

su - postgres -c "'$pg_bin/initdb' -D /tmp/aot-pgdata --username=zooway --pwfile=/tmp/aot-pgpass --encoding=UTF8 --locale=C --auth=scram-sha-256 >/dev/null"
su - postgres -c "'$pg_bin/pg_ctl' -D /tmp/aot-pgdata -l /tmp/aot-pg.log -o '-k /tmp -p 5432 -c listen_addresses=127.0.0.1 -c fsync=off -c synchronous_commit=off -c full_page_writes=off' start >/dev/null"
pg_started=true

for _ in $(seq 1 60); do
    if PGPASSWORD="$db_pass" "$pg_bin/pg_isready" -h 127.0.0.1 -p 5432 -U zooway >/dev/null 2>&1; then
        break
    fi
    sleep 0.25
done
PGPASSWORD="$db_pass" "$pg_bin/createdb" -h 127.0.0.1 -p 5432 -U zooway zooway

wait_ready() {
    local port=$1 pid=$2 log=$3
    for _ in $(seq 1 240); do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "Service exited early before /readyz on :$port" >&2
            tail -n 80 "$log" >&2 || true
            exit 1
        fi
        if curl -fsS --max-time 2 "http://127.0.0.1:${port}/readyz" >/dev/null 2>&1; then
            return 0
        fi
        sleep 0.5
    done
    echo "Timed out waiting for /readyz on :$port" >&2
    tail -n 80 "$log" >&2 || true
    exit 1
}

stop_clean() {
    local pid=$1 log=$2
    kill -TERM "$pid" 2>/dev/null || true
    local rc=0
    wait "$pid" || rc=$?
    if (( rc != 0 && rc != 143 )); then
        echo "Training JVM exited with unexpected status $rc" >&2
        tail -n 80 "$log" >&2 || true
        exit 1
    fi
}

check_api_ok() {
    local url=$1 body
    body=$(curl -fsS --max-time 5 "$url")
    # Strip any leading whitespace before checking the top-level JSON envelope code.
    body=${body#"${body%%[![:space:]]*}"}
    case $body in
        '{"code":200,'*|'{"code": 200,'*|'{"code":200}'|'{"code": 200}') ;;
        *)
            printf 'Training request %s did not return top-level code=200: %s\n' "$url" "$body" >&2
            exit 1 ;;
    esac
}

assemble_and_verify_aot() {
    local conf=$1 cache=$2 jar=$3 verify_log=/tmp/aot-verify.log
    [[ -s $conf ]] || { echo "Missing or empty AOT configuration: $conf" >&2; exit 1; }
    java "${aot_jvm_flags[@]}" \
         -XX:AOTMode=create -XX:AOTConfiguration="$conf" -XX:AOTCache="$cache" \
         -jar "$jar"
    rm -f "$conf"
    [[ -s $cache ]] || { echo "Missing or empty AOT cache: $cache" >&2; exit 1; }
    chmod 644 "$cache"
    java "${aot_jvm_flags[@]}" \
         -XX:AOTMode=on -XX:AOTCache="$cache" \
         -Xlog:aot=info -XX:+PrintSharedArchiveAndExit -jar "$jar" >"$verify_log" 2>&1
    if ! grep -Fq "Opened AOT cache" "$verify_log"; then
        cat "$verify_log" >&2
        echo "AOT cache verification did not report Opened AOT cache: $cache" >&2
        exit 1
    fi
    rm -f "$verify_log"
    local size
    size=$(du -h "$cache" | cut -f1)
    printf 'Verified JDK 25 AOT cache: %s (%s)\n' "$cache" "$size"
}

export CONTROL_ACCOUNTS_JDBC_URL="jdbc:postgresql://127.0.0.1:5432/zooway"
export CONTROL_ACCOUNTS_DB_USER="zooway"
export CONTROL_ACCOUNTS_DB_PASSWORD="$db_pass"
export CONTROL_ACCOUNTS_ADMIN_TOKEN="$admin_tok"
export CONTROL_ACCOUNTS_SERVICE_TOKEN="$svc_tok"
export ZOOWAY_CREDENTIAL_KEY="$cred_key"

if [[ $mode == cluster ]]; then
    aot_max_heap=2560m
else
    aot_max_heap=1536m
fi
# Lock G1HeapRegionSize=4m and CompressedOops layout to match runtime fixed heaps
# while keeping build-time initial commitment small (-Xms256m) for 8-16 GiB CI/dev builders.
aot_jvm_flags=(-Xms256m "-Xmx${aot_max_heap}" -XX:+UseG1GC -XX:+UseCompactObjectHeaders -XX:G1HeapRegionSize=4m)

case "$mode" in
    standalone)
        mkdir -p /opt/zooway/aot /tmp/aot-logs/standalone
        ZOOWAY_LOG_DIR=/tmp/aot-logs/standalone \
        ZOOWAY_INSTANCE_ID=aot-standalone \
        GATEWAY_CONTROL_MODE=embedded \
        GATEWAY_PROTOCOL_MODE=embedded \
        java "${aot_jvm_flags[@]}" \
             -XX:AOTMode=record -XX:AOTConfiguration=/tmp/aot-standalone.aotconf \
             -jar /opt/zooway/gateway/application.jar \
             >/tmp/aot-logs/standalone.log 2>&1 &
        gw_pid=$!
        pids+=("$gw_pid")

        wait_ready 8080 "$gw_pid" /tmp/aot-logs/standalone.log
        curl -fsS http://127.0.0.1:8080/readyz >/dev/null
        check_api_ok http://127.0.0.1:8080/portal/v1/api/settings/site
        check_api_ok http://127.0.0.1:8080/portal/v1/api/catalog/models
        curl -sS -o /dev/null http://127.0.0.1:8080/gateway/v1/models || true

        stop_clean "$gw_pid" /tmp/aot-logs/standalone.log
        pids=()
        assemble_and_verify_aot /tmp/aot-standalone.aotconf /opt/zooway/aot/app.aot /opt/zooway/gateway/application.jar
        ;;

    cluster)
        mkdir -p /opt/zooway/aot/control /opt/zooway/aot/protocol /opt/zooway/aot/gateway \
                 /tmp/aot-logs/control /tmp/aot-logs/protocol /tmp/aot-logs/gateway

        SERVER_ADDRESS=127.0.0.1 SERVER_PORT=8081 \
        ZOOWAY_LOG_DIR=/tmp/aot-logs/control \
        ZOOWAY_INSTANCE_ID=aot-control \
        java "${aot_jvm_flags[@]}" \
             -XX:AOTMode=record -XX:AOTConfiguration=/tmp/aot-control.aotconf \
             -jar /opt/zooway/control/application.jar \
             >/tmp/aot-logs/control.log 2>&1 &
        ctrl_pid=$!
        pids+=("$ctrl_pid")
        wait_ready 8081 "$ctrl_pid" /tmp/aot-logs/control.log

        SERVER_ADDRESS=127.0.0.1 SERVER_PORT=8082 \
        CONTROL_BASE_URL=http://127.0.0.1:8081 \
        ZOOWAY_LOG_DIR=/tmp/aot-logs/protocol \
        ZOOWAY_INSTANCE_ID=aot-protocol \
        java "${aot_jvm_flags[@]}" \
             -XX:AOTMode=record -XX:AOTConfiguration=/tmp/aot-protocol.aotconf \
             -jar /opt/zooway/protocol/application.jar \
             >/tmp/aot-logs/protocol.log 2>&1 &
        proto_pid=$!
        pids+=("$proto_pid")
        wait_ready 8082 "$proto_pid" /tmp/aot-logs/protocol.log

        SERVER_ADDRESS=127.0.0.1 SERVER_PORT=8080 \
        GATEWAY_CONTROL_MODE=remote \
        GATEWAY_PROTOCOL_MODE=remote \
        CONTROL_BASE_URL=http://127.0.0.1:8081 \
        GATEWAY_CONTROL_BASE_URL=http://127.0.0.1:8081 \
        GATEWAY_PROTOCOL_BASE_URL=http://127.0.0.1:8082 \
        ZOOWAY_LOG_DIR=/tmp/aot-logs/gateway \
        ZOOWAY_INSTANCE_ID=aot-gateway \
        java "${aot_jvm_flags[@]}" \
             -XX:AOTMode=record -XX:AOTConfiguration=/tmp/aot-gateway.aotconf \
             -jar /opt/zooway/gateway/application.jar \
             >/tmp/aot-logs/gateway.log 2>&1 &
        gw_pid=$!
        pids+=("$gw_pid")
        wait_ready 8080 "$gw_pid" /tmp/aot-logs/gateway.log

        curl -fsS http://127.0.0.1:8080/readyz >/dev/null
        check_api_ok http://127.0.0.1:8080/portal/v1/api/settings/site
        check_api_ok http://127.0.0.1:8080/portal/v1/api/catalog/models
        curl -sS -o /dev/null http://127.0.0.1:8080/gateway/v1/models || true
        curl -fsS http://127.0.0.1:8082/readyz >/dev/null
        curl -fsS http://127.0.0.1:8081/readyz >/dev/null

        stop_clean "$gw_pid" /tmp/aot-logs/gateway.log
        stop_clean "$proto_pid" /tmp/aot-logs/protocol.log
        stop_clean "$ctrl_pid" /tmp/aot-logs/control.log
        pids=()

        assemble_and_verify_aot /tmp/aot-gateway.aotconf /opt/zooway/aot/gateway/app.aot /opt/zooway/gateway/application.jar
        assemble_and_verify_aot /tmp/aot-protocol.aotconf /opt/zooway/aot/protocol/app.aot /opt/zooway/protocol/application.jar
        assemble_and_verify_aot /tmp/aot-control.aotconf /opt/zooway/aot/control/app.aot /opt/zooway/control/application.jar
        ;;

    *)
        echo "Unknown AOT training mode: $mode" >&2
        exit 1
        ;;
esac
