#!/usr/bin/env bash
# Both processes must see shutdown promptly, including while an SSE is still open.
nginx -t -e stderr || exit 1
gateway_pid=
nginx_pid=
stop() {
    trap '' TERM INT
    if [[ -n $nginx_pid ]]; then kill -QUIT "$nginx_pid" 2>/dev/null || true; fi
    if [[ -n $gateway_pid ]]; then kill -TERM "$gateway_pid" 2>/dev/null || true; fi
    if [[ -n $gateway_pid ]]; then wait "$gateway_pid" || true; fi
    if [[ -n $nginx_pid ]]; then wait "$nginx_pid" || true; fi
}
trap 'stop; exit 0' TERM INT

split_jvm_opts() {
    local s=$1 i len=${#1} ch q="" tok="" has_tok=0
    parsed_opts=()
    for (( i=0; i<len; i++ )); do
        ch=${s:i:1}
        if [[ -n $q ]]; then
            if [[ $ch == "$q" ]]; then
                q=""
            elif [[ $q == '"' && $ch == '\' && $((i + 1)) -lt len ]]; then
                local next=${s:i+1:1}
                case $next in
                    '"'|'\'|'$'|'`') tok+=$next; i=$((i + 1)) ;;
                    *) tok+=$ch ;;
                esac
            else
                tok+=$ch
            fi
        else
            case $ch in
                ' '|$'\t'|$'\n'|$'\r')
                    if (( has_tok )); then parsed_opts+=("$tok"); tok=""; has_tok=0; fi ;;
                "'"|'"') q=$ch; has_tok=1 ;;
                '\')
                    has_tok=1
                    if (( i + 1 < len )); then tok+=${s:i+1:1}; i=$((i + 1)); else tok+=$ch; fi ;;
                *) tok+=$ch; has_tok=1 ;;
            esac
        fi
    done
    if [[ -n $q ]]; then
        printf 'Error: unterminated quote in JVM options\n' >&2
        exit 1
    fi
    if (( has_tok )); then parsed_opts+=("$tok"); fi
}

default_heap="${ZOOWAY_DEFAULT_HEAP:-}"
if [[ -z $default_heap && -r /opt/zooway/default-heap ]]; then
    IFS= read -r default_heap < /opt/zooway/default-heap || true
fi
default_heap="${default_heap:-1536m}"

extra_args=()
if [[ -n ${ZOOWAY_JVM_OPTS:-} ]]; then
    split_jvm_opts "$ZOOWAY_JVM_OPTS"
    if (( ${#parsed_opts[@]} )); then extra_args=("${parsed_opts[@]}"); fi
fi
tool_args=()
if [[ -n ${JAVA_TOOL_OPTIONS:-} ]]; then
    split_jvm_opts "$JAVA_TOOL_OPTIONS"
    if (( ${#parsed_opts[@]} )); then tool_args=("${parsed_opts[@]}"); fi
fi

has_heap=0 has_region=0 has_gc=0 has_compact=0 disable_aot=0
for tok in ${extra_args[@]+"${extra_args[@]}"} ${tool_args[@]+"${tool_args[@]}"}; do
    case $tok in
        -Xms*|-Xmx*|-XX:InitialHeapSize=*|-XX:MaxHeapSize=*|-XX:InitialRAMPercentage=*|-XX:MaxRAMPercentage=*|-XX:MinRAMPercentage=*)
            has_heap=1 ;;
        -XX:G1HeapRegionSize=*)
            has_region=1 ;;
        -XX:+UseZGC|-XX:+UseShenandoahGC|-XX:+UseParallelGC|-XX:+UseSerialGC|-XX:-UseG1GC)
            has_gc=1; disable_aot=1 ;;
        -XX:+UseCompactObjectHeaders)
            has_compact=1 ;;
        -XX:-UseCompactObjectHeaders)
            has_compact=1; disable_aot=1 ;;
        -Xshare:*|-XX:SharedArchiveFile=*|-XX:ArchiveClassesAtExit=*|-XX:DumpLoadedClassList=*|-XX:SharedClassListFile=*|\
        -XX:AOTMode=*|-XX:AOTCache=*|-XX:AOTCacheOutput=*|-XX:AOTConfiguration=*)
            disable_aot=1 ;;
    esac
done

jvm_args=()
if (( !has_gc )); then
    jvm_args+=(-XX:+UseG1GC)
    if (( !has_region )); then
        jvm_args+=(-XX:G1HeapRegionSize=4m)
    fi
fi
if (( !has_compact )); then
    jvm_args+=(-XX:+UseCompactObjectHeaders)
fi
if (( !has_heap )); then
    jvm_args+=("-Xms${default_heap}" "-Xmx${default_heap}")
fi
if (( !disable_aot )) && [[ -f /opt/zooway/app.aot ]]; then
    jvm_args+=(-XX:AOTCache=/opt/zooway/app.aot -XX:AOTMode=auto)
fi
if (( ${#extra_args[@]} )); then
    jvm_args+=("${extra_args[@]}")
fi

java "${jvm_args[@]}" -jar /opt/zooway/gateway/application.jar "$@" &
gateway_pid=$!
nginx -e stderr -g 'daemon off;' &
nginx_pid=$!
wait -n "$gateway_pid" "$nginx_pid"
status=$?
# An unexpected exit of either child must be visible to the supervisor.
stop
if (( status == 0 )); then exit 1; fi
exit "$status"
