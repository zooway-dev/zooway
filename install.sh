#!/usr/bin/env bash
set +x
set -euo pipefail

mode=standalone
db_host=""
db_port="5432"
db_name="zooway"
db_user=""
db_pass_arg=""

die() {
    printf 'Error: %s\n' "$*" >&2
    exit 1
}

require_arg() {
    [[ -n ${2:-} && $2 != --* ]] || die "${1} requires a value"
}

while (( $# )); do
    case $1 in
        --cluster) mode=cluster ;;
        --external-pg) mode=external-pg ;;
        --standalone) mode=standalone ;;
        --db-host) require_arg "$1" "${2:-}"; db_host=$2; shift ;;
        --db-port) require_arg "$1" "${2:-}"; db_port=$2; shift ;;
        --db-name) require_arg "$1" "${2:-}"; db_name=$2; shift ;;
        --db-user) require_arg "$1" "${2:-}"; db_user=$2; shift ;;
        --db-password) require_arg "$1" "${2:-}"; db_pass_arg=$2; shift ;;
        -h|--help)
            cat <<'HELP'
Usage: install.sh [--standalone | --external-pg [DB options] | --cluster]

  --standalone   Default (Scenario B). Runs 1 Zooway container (1536m heap) + local PostgreSQL 15 in ~/.zooway.
  --external-pg  Scenario A. Runs 1 Zooway container (2560m heap) connected to an external PostgreSQL 15+ / RDS in ~/.zooway-external-pg.
  --cluster      Scenario C reference. Downloads the 3-service Compose stack (2560m heap per service) into ~/.zooway-cluster.

External PostgreSQL options (for --external-pg):
  --db-host HOST          PostgreSQL host or IP (required unless CONTROL_ACCOUNTS_JDBC_URL is set)
  --db-port PORT          PostgreSQL port (default: 5432)
  --db-name NAME          Database name (default: zooway)
  --db-user USER          Database user (default: zooway)
  --db-password PASSWORD  Database password (or pass via CONTROL_ACCOUNTS_DB_PASSWORD env)

Environment overrides:
  ZOOWAY_DIR                   Target deployment directory
  ZOOWAY_PG_DATA               Optional host directory for local PostgreSQL 15 data (e.g. /data/zooway-pg);
                               defaults to a persistent Docker named volume (pg-data)
  CONTROL_ACCOUNTS_JDBC_URL    Optional full JDBC URL override (e.g. for ?sslmode=require)
  CONTROL_ACCOUNTS_DB_USER     Optional database user override
  CONTROL_ACCOUNTS_DB_PASSWORD Optional database password override
  ZOOWAY_REF                   Git branch or tag for Compose files (default: main)
  ZOOWAY_IMAGE_TAG             Tag for all prebuilt Zooway images (default: latest)
  ZOOWAY_REPO                  GitHub repository (default: zooway-dev/zooway)
HELP
            exit 0 ;;
        *)
            die "unknown option ${1} (use --help for usage)" ;;
    esac
    shift
done

ZOOWAY_REPO="${ZOOWAY_REPO:-zooway-dev/zooway}"
ZOOWAY_REF="${ZOOWAY_REF:-main}"
if [[ $mode == cluster ]]; then
    default_dir="$HOME/.zooway-cluster"
    default_hint='~/.zooway-cluster'
    compose_path="deploy/cluster/compose.yaml"
    project_name="zooway-cluster"
    stack_label="Gateway + Protocol + Control + PostgreSQL 15"
elif [[ $mode == external-pg ]]; then
    default_dir="$HOME/.zooway-external-pg"
    default_hint='~/.zooway-external-pg'
    compose_path="deploy/standalone/compose.external-pg.yaml"
    project_name="zooway-external-pg"
    stack_label="app (2560m heap) + external PostgreSQL"
else
    default_dir="$HOME/.zooway"
    default_hint='~/.zooway'
    compose_path="deploy/standalone/compose.yaml"
    project_name="zooway-studio"
    stack_label="app (1536m heap) + PostgreSQL 15"
fi
raw_zooway_dir="${ZOOWAY_DIR:-$default_dir}"
RAW_ROOT="https://raw.githubusercontent.com/${ZOOWAY_REPO}/${ZOOWAY_REF}"

normalize_path() {
    local p=$1 parent base
    if [[ $p == '~' ]]; then
        p=$HOME
    elif [[ $p == '~/'* ]]; then
        p="${HOME}/${p#\~/}"
    fi
    if [[ $p != /* ]]; then
        p="$(pwd -P)/${p}"
    fi
    if [[ -d $p ]]; then
        (cd -P -- "$p" && pwd -P)
        return
    fi
    while [[ $p != '/' && $p == */ ]]; do
        p=${p%/}
    done
    parent=${p%/*}
    base=${p##*/}
    [[ -n $parent ]] || parent=/
    if [[ -d $parent ]]; then
        parent=$(cd -P -- "$parent" && pwd -P)
        if [[ $parent == '/' ]]; then
            printf '/%s' "$base"
        else
            printf '%s/%s' "$parent" "$base"
        fi
    else
        printf '%s' "$p"
    fi
}

# Pure integer prefix extraction (no regex) for semver comparisons like v2.29.7-desktop.1.
digits_prefix() {
    local s=$1 out="" ch i
    for (( i=0; i<${#s}; i++ )); do
        ch=${s:i:1}
        case $ch in
            [0-9]) out+=$ch ;;
            *) break ;;
        esac
    done
    printf '%s' "${out:-0}"
}

version_ge() {
    local actual=${1#v} required=$2
    local a1 a2 a3 r1 r2 r3
    IFS=. read -r a1 a2 a3 _ <<< "$actual"
    IFS=. read -r r1 r2 r3 _ <<< "$required"
    a1=$(digits_prefix "${a1:-0}"); a2=$(digits_prefix "${a2:-0}"); a3=$(digits_prefix "${a3:-0}")
    r1=$(digits_prefix "${r1:-0}"); r2=$(digits_prefix "${r2:-0}"); r3=$(digits_prefix "${r3:-0}")
    (( 10#$a1 != 10#$r1 )) && { (( 10#$a1 > 10#$r1 )); return; }
    (( 10#$a2 != 10#$r2 )) && { (( 10#$a2 > 10#$r2 )); return; }
    (( 10#$a3 >= 10#$r3 ))
}

reject_newlines() {
    local label=$1 val=$2
    case $val in
        *$'\n'*|*$'\r'*) die "${label} cannot contain newline characters" ;;
    esac
}

file_mode() {
    stat -c %a -- "$1" 2>/dev/null || stat -f %Lp -- "$1" 2>/dev/null || true
}

private_file() {
    chmod -- 600 "$1"
    [[ $(file_mode "$1") == 600 ]] || die 'The filesystem cannot enforce 0600 on .env. Use a Linux/macOS filesystem or init-env.ps1 on Windows.'
}

# Percent-encode a single JDBC path segment (database name) byte-by-byte in C locale (no regex).
encode_uri_segment() {
    (
        export LC_ALL=C
        s=$1
        out=""
        len=${#s}
        for (( i=0; i<len; i++ )); do
            ch=${s:i:1}
            case $ch in
                [a-zA-Z0-9._~-]) out+=$ch ;;
                *)
                    # Bash 3.2 reads non-ASCII bytes as signed characters.
                    printf -v byte '%d' "'$ch"
                    printf -v hex '%%%02X' "$((byte & 255))"
                    out+=$hex ;;
            esac
        done
        printf '%s' "$out"
    )
}

# Encode a value for Docker Compose .env:
#   - Single quotes preserve $, #, spaces and double quotes literally when neither ' nor \ is present.
#   - Double quotes escape \, " and $ (as $$ for Compose interpolation) when the value contains ' or \
#     (Docker Compose's dotenv parser strips a trailing backslash inside single quotes).
encode_env_value() {
    local val=$1
    if [[ $val != *"'"* && $val != *'\'* ]]; then
        printf "'%s'" "$val"
        return
    fi
    local out='"' i ch
    for (( i=0; i<${#val}; i++ )); do
        ch=${val:i:1}
        case $ch in
            '\') out+='\\' ;;
            '"') out+='\"' ;;
            '$') out+='$$' ;;
            *) out+=$ch ;;
        esac
    done
    printf '%s"' "$out"
}

PARSED_KEY=""
PARSED_REST=""
split_env_assignment() {
    local line=$1 key rest
    line=${line%$'\r'}
    line=${line#$'\xef\xbb\xbf'}
    line=${line#"${line%%[![:space:]]*}"}
    [[ -n $line && $line != '#'* ]] || return 1
    if [[ $line == export[[:space:]]* ]]; then
        line=${line#export}
        line=${line#"${line%%[![:space:]]*}"}
    fi
    # Compose accepts both separators. Only the first one delimits the key.
    [[ $line == *[=:]* ]] || return 1
    key=${line%%[=:]*}
    rest=${line:${#key}+1}
    key=${key%"${key##*[![:space:]]}"}
    [[ -n $key ]] || return 1
    PARSED_KEY=$key
    PARSED_REST=$rest
    return 0
}

# Read Compose literals only. Never evaluate .env as shell code. The last assignment
# wins, including when an earlier value spanned several lines or used interpolation.
Q_OPEN=""
Q_OUT=""
Q_DYNAMIC=0
scan_env_fragment() {
    local frag=$1 key=$2 i ch next trail
    if [[ -z $Q_OPEN ]]; then
        frag=${frag%%' #'*}
        frag=${frag%"${frag##*[![:space:]]}"}
    fi
    for (( i=0; i<${#frag}; i++ )); do
        ch=${frag:i:1}
        next=${frag:i+1:1}
        if [[ $ch == "$Q_OPEN" ]]; then
            trail=${frag:i+1}
            trail=${trail#"${trail%%[![:space:]]*}"}
            [[ -z $trail || $trail == '#'* ]] || die "Invalid trailing characters after quoted value for ${key} in .env"
            Q_OPEN=""
            return 0
        fi
        if [[ $ch == '\' && -n $next && -n $Q_OPEN ]]; then
            if [[ $Q_OPEN == "'" ]]; then
                case $next in
                    "'") Q_OUT+="'"; i=$((i + 1)); continue ;;
                    '\') Q_OUT+='\\'; i=$((i + 1)); continue ;;
                esac
            else
                case $next in
                    '"'|'\'|'$') Q_OUT+=$next ;;
                    n) Q_OUT+=$'\n' ;;
                    r) Q_OUT+=$'\r' ;;
                    t) Q_OUT+=$'\t' ;;
                    a|b|f|v|0|x|u|U) Q_DYNAMIC=1 ;;
                    *) Q_OUT+="\\$next" ;;
                esac
                i=$((i + 1))
                continue
            fi
        fi
        if [[ $Q_OPEN != "'" && $ch == '$' ]]; then
            case $next in
                '$') i=$((i + 1)) ;;
                '{'|[a-zA-Z_]) Q_DYNAMIC=1 ;;
            esac
        fi
        Q_OUT+=$ch
    done
}

ENV_FOUND=0
ENV_VALUE=""
lookup_env_var() {
    local file=$1 target_key=$2 line cur_key="" trimmed dynamic=0
    ENV_FOUND=0
    ENV_VALUE=""
    [[ -f $file ]] || return 0
    Q_OPEN=""
    while IFS= read -r line || [[ -n $line ]]; do
        line=${line%$'\r'}
        if [[ -n $Q_OPEN ]]; then
            Q_OUT+=$'\n'
            scan_env_fragment "$line" "$cur_key"
        else
            split_env_assignment "$line" || continue
            cur_key=$PARSED_KEY
            trimmed=${PARSED_REST#"${PARSED_REST%%[![:space:]]*}"}
            Q_OUT=""
            Q_DYNAMIC=0
            if [[ $trimmed == "'"* || $trimmed == '"'* ]]; then
                Q_OPEN=${trimmed:0:1}
                trimmed=${trimmed:1}
            fi
            scan_env_fragment "$trimmed" "$cur_key"
        fi
        if [[ -z $Q_OPEN && $cur_key == "$target_key" ]]; then
            ENV_FOUND=1
            ENV_VALUE=$Q_OUT
            dynamic=$Q_DYNAMIC
        fi
    done < "$file"
    [[ -z $Q_OPEN ]] || die "Unterminated quoted value for ${cur_key} in ${file}. Correct it and retry."
    (( !dynamic )) || die "Use a literal value for ${target_key} in ${file}. Use single quotes for literal dollar signs."
}

detect_existing_mode() {
    local compose_file="$1/compose.yaml" line has_pg=0 proj=""
    [[ -f $compose_file ]] || return 0
    while IFS= read -r line || [[ -n $line ]]; do
        line=${line%$'\r'}
        case $line in
            'name: zooway-cluster') proj=cluster ;;
            'name: zooway-external-pg') proj=external-pg ;;
            'name: zooway-studio') proj=studio ;;
            '  postgres:'*) has_pg=1 ;;
        esac
    done < "$compose_file"
    case $proj in
        cluster) printf 'cluster' ;;
        external-pg) printf 'external-pg' ;;
        studio)
            if (( has_pg )); then printf 'standalone'; else printf 'external-pg'; fi ;;
    esac
}

ZOOWAY_DIR=$(normalize_path "$raw_zooway_dir")
env_file="$ZOOWAY_DIR/.env"
if [[ -n ${ZOOWAY_PG_DATA:-} ]]; then
    reject_newlines "ZOOWAY_PG_DATA" "$ZOOWAY_PG_DATA"
    case $ZOOWAY_PG_DATA in
        '~/'*|./*|../*) ZOOWAY_PG_DATA=$(normalize_path "$ZOOWAY_PG_DATA") ;;
    esac
fi

# Validate CLI / shell database arguments before touching the filesystem.
ext_jdbc_url=""
ext_jdbc_source=""
ext_db_user=""
ext_db_user_source=""
ext_db_pass=""
ext_db_pass_source=""
if [[ $mode == external-pg ]]; then
    if [[ -n $db_host ]]; then
        reject_newlines "--db-host" "$db_host"
        reject_newlines "--db-name" "$db_name"
        case $db_port in
            ''|*[!0-9]*) die "Invalid --db-port: ${db_port}" ;;
        esac
        (( 10#$db_port >= 1 && 10#$db_port <= 65535 )) || die "Invalid --db-port: ${db_port}"
        if [[ $db_host == jdbc:postgresql://* ]]; then
            ext_jdbc_url="$db_host"
        else
            case $db_host in
                *[[:space:]]*|*'/'*|*'?'*|*'#'*|*'@'*) die "Invalid --db-host" ;;
            esac
            case $db_host in
                *:*) [[ $db_host == '['*']' ]] && host_part=$db_host || host_part="[${db_host}]" ;;
                *) host_part=$db_host ;;
            esac
            encoded_db=$(encode_uri_segment "$db_name")
            ext_jdbc_url="jdbc:postgresql://${host_part}:${db_port}/${encoded_db}"
        fi
        ext_jdbc_source="--db-host"
        if [[ -n ${CONTROL_ACCOUNTS_JDBC_URL:-} && $CONTROL_ACCOUNTS_JDBC_URL != "$ext_jdbc_url" ]]; then
            die "Conflicting database URL sources: --db-host and CONTROL_ACCOUNTS_JDBC_URL. Pass only one source."
        fi
    elif [[ -n ${CONTROL_ACCOUNTS_JDBC_URL:-} ]]; then
        reject_newlines "CONTROL_ACCOUNTS_JDBC_URL" "$CONTROL_ACCOUNTS_JDBC_URL"
        ext_jdbc_url="$CONTROL_ACCOUNTS_JDBC_URL"
        ext_jdbc_source="shell environment"
    fi

    if [[ -n $db_user ]]; then
        reject_newlines "--db-user" "$db_user"
        if [[ -n ${CONTROL_ACCOUNTS_DB_USER:-} && $CONTROL_ACCOUNTS_DB_USER != "$db_user" ]]; then
            die "Conflicting database user: --db-user differs from shell CONTROL_ACCOUNTS_DB_USER. Pass only one source."
        fi
        ext_db_user=$db_user
        ext_db_user_source="--db-user"
    elif [[ -n ${CONTROL_ACCOUNTS_DB_USER:-} ]]; then
        reject_newlines "CONTROL_ACCOUNTS_DB_USER" "$CONTROL_ACCOUNTS_DB_USER"
        ext_db_user=$CONTROL_ACCOUNTS_DB_USER
        ext_db_user_source="shell environment"
    fi

    if [[ -n $db_pass_arg ]]; then
        reject_newlines "--db-password" "$db_pass_arg"
        if [[ -n ${CONTROL_ACCOUNTS_DB_PASSWORD:-} && $CONTROL_ACCOUNTS_DB_PASSWORD != "$db_pass_arg" ]]; then
            die "Conflicting database password: --db-password differs from shell CONTROL_ACCOUNTS_DB_PASSWORD. Pass only one source."
        fi
        ext_db_pass=$db_pass_arg
        ext_db_pass_source="--db-password"
    elif [[ -n ${CONTROL_ACCOUNTS_DB_PASSWORD:-} ]]; then
        reject_newlines "CONTROL_ACCOUNTS_DB_PASSWORD" "$CONTROL_ACCOUNTS_DB_PASSWORD"
        ext_db_pass=$CONTROL_ACCOUNTS_DB_PASSWORD
        ext_db_pass_source="shell environment"
    fi

    if [[ ! -f $env_file ]]; then
        if [[ -z $ext_jdbc_url || -z $ext_db_pass ]]; then
            cat >&2 <<'ERR'
Error: --external-pg requires external PostgreSQL host and password.
Example:
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg \
      --db-host your-rds-host \
      --db-port 5432 \
      --db-user zooway \
      --db-password 'your-db-password'
ERR
            exit 1
        fi
        case $ext_jdbc_url in
            jdbc:postgresql://*) ;;
            *) die "CONTROL_ACCOUNTS_JDBC_URL must start with jdbc:postgresql://" ;;
        esac
    fi
fi

# Reject non-regular .env early if target directory already exists.
[[ ! -L $env_file && ( ! -e $env_file || -f $env_file ) ]] || die "Refusing non-regular file at ${env_file}"

command -v curl >/dev/null 2>&1 || die 'curl is required.'
command -v docker >/dev/null 2>&1 || die 'Docker is not installed. Install Docker Engine 25.0+ (with Compose v2) first: https://docs.docker.com/get-docker/'

# Pin the project, file list and .env below, even in a shell used for other deployments.
unset COMPOSE_ENV_FILES COMPOSE_DISABLE_ENV_FILE COMPOSE_FILE COMPOSE_PROJECT_NAME
compose_ver=$(docker compose version --short 2>/dev/null || true)
[[ -n $compose_ver ]] || die 'Docker Compose v2 plugin is required (v2.20.2+). Install or upgrade Docker: https://docs.docker.com/compose/install/'
if ! version_ge "$compose_ver" "2.20.2"; then
    die "Docker Compose v2.20.2+ is required (detected ${compose_ver}). Upgrade Docker Compose and retry: https://docs.docker.com/compose/install/"
fi

docker_ver=$(docker version --format '{{.Server.Version}}' 2>/dev/null || true)
[[ -n $docker_ver ]] || die 'Cannot connect to the Docker daemon. Start Docker (or check docker group permissions) and retry.'
if ! version_ge "$docker_ver" "25.0.0"; then
    die "Docker Engine 25.0+ is required for healthcheck start_interval (detected ${docker_ver}). Upgrade Docker and retry: https://docs.docker.com/get-docker/"
fi

mkdir -p -- "$ZOOWAY_DIR"
ZOOWAY_DIR=$(cd -P -- "$ZOOWAY_DIR" && pwd -P)
env_file="$ZOOWAY_DIR/.env"
if [[ $ZOOWAY_DIR == "$(normalize_path "$default_dir")" ]]; then
    dir_hint="${default_hint}"
else
    printf -v dir_hint '%q' "$ZOOWAY_DIR"
fi

# Acquire one directory-scoped install lock across mode checks, downloads, .env writes, and compose up.
install_lock_file="$ZOOWAY_DIR/.env.init.lock"
install_lock_dir="$ZOOWAY_DIR/.env.init.lock.d"
install_lock_owned=0
install_tmp_file=""
cleanup_install() {
    if [[ -n $install_tmp_file ]]; then rm -f -- "$install_tmp_file"; fi
    if (( install_lock_owned )); then rmdir -- "$install_lock_dir" 2>/dev/null || true; fi
}
trap cleanup_install EXIT

[[ ! -L $install_lock_file && ! -L $install_lock_dir ]] || die "Refusing a symlink at ${install_lock_file}"
if command -v flock >/dev/null 2>&1; then
    exec 8>>"$install_lock_file"
    flock -x 8
else
    waited=0
    while ! mkdir -- "$install_lock_dir" 2>/dev/null; do
        waited=$((waited + 1))
        (( waited < 100 )) || die "Timed out waiting for ${install_lock_dir} (remove it if no other install.sh is running)."
        sleep 0.1
    done
    install_lock_owned=1
fi

# Enforce .env file type and 0600 capability BEFORE any credential read/write.
[[ ! -L $env_file && ( ! -e $env_file || -f $env_file ) ]] || die "Expected a regular file at ${env_file}"
if [[ -f $env_file ]]; then
    private_file "$env_file"
else
    install_tmp_file=$(mktemp "$ZOOWAY_DIR/.permcheck.XXXXXX")
    private_file "$install_tmp_file"
    rm -f -- "$install_tmp_file"
    install_tmp_file=""
fi

existing_mode=$(detect_existing_mode "$ZOOWAY_DIR")
if [[ -n $existing_mode && $existing_mode != "$mode" ]]; then
    die "${ZOOWAY_DIR} already holds a '${existing_mode}' deployment. Refusing to overwrite it with '${mode}' to protect database credentials and pending billing spool logs. Choose a separate ZOOWAY_DIR or migrate explicitly."
fi

# Validate existing .env syntax before reconciling secrets and database configuration.
lookup_env_var "$env_file" ZOOWAY_BIND
bind="${ZOOWAY_BIND:-${ENV_VALUE:-127.0.0.1}}"
lookup_env_var "$env_file" ZOOWAY_HTTP_PORT
port="${ZOOWAY_HTTP_PORT:-${ENV_VALUE:-8080}}"

pending_keys=()
pending_vals=()
reconcile_persisted_var() {
    local key=$1 desired=$2 source_label=$3
    [[ -n $desired ]] && reject_newlines "$source_label" "$desired"
    lookup_env_var "$env_file" "$key"
    if (( ENV_FOUND )); then
        if [[ -n $desired && $desired != "$ENV_VALUE" ]]; then
            die "${key} from ${source_label} conflicts with the persisted value in ${env_file}. Unset ${key} (or edit ${env_file} explicitly) and retry."
        fi
    elif [[ -n $desired ]]; then
        pending_keys+=("$key")
        pending_vals+=("$desired")
    fi
}

# Reconcile persistent secrets so .env and running Compose containers never diverge.
reconcile_persisted_var CONTROL_ACCOUNTS_ADMIN_TOKEN "${CONTROL_ACCOUNTS_ADMIN_TOKEN:-}" "shell environment"
reconcile_persisted_var ZOOWAY_CREDENTIAL_KEY "${ZOOWAY_CREDENTIAL_KEY:-}" "shell environment"
reconcile_persisted_var CONTROL_ACCOUNTS_SERVICE_TOKEN "${CONTROL_ACCOUNTS_SERVICE_TOKEN:-}" "shell environment"

if [[ $mode == external-pg ]]; then
    reconcile_persisted_var CONTROL_ACCOUNTS_JDBC_URL "$ext_jdbc_url" "${ext_jdbc_source:-shell environment}"
    reconcile_persisted_var CONTROL_ACCOUNTS_DB_USER "$ext_db_user" "${ext_db_user_source:-shell environment}"
    if (( ! ENV_FOUND )) && [[ -z $ext_db_user ]]; then
        pending_keys+=(CONTROL_ACCOUNTS_DB_USER)
        pending_vals+=(zooway)
    fi
    reconcile_persisted_var CONTROL_ACCOUNTS_DB_PASSWORD "$ext_db_pass" "${ext_db_pass_source:-shell environment}"

    lookup_env_var "$env_file" CONTROL_ACCOUNTS_JDBC_URL
    jdbc_check="${ext_jdbc_url:-$ENV_VALUE}"
    lookup_env_var "$env_file" CONTROL_ACCOUNTS_DB_PASSWORD
    pass_check="${ext_db_pass:-$ENV_VALUE}"
    if [[ -z $jdbc_check || -z $pass_check ]]; then
        cat >&2 <<'ERR'
Error: --external-pg requires external PostgreSQL host and password.
Example:
  curl -fsSL https://raw.githubusercontent.com/zooway-dev/zooway/main/install.sh | \
    bash -s -- --external-pg \
      --db-host your-rds-host \
      --db-port 5432 \
      --db-user zooway \
      --db-password 'your-db-password'
ERR
        exit 1
    fi
    case $jdbc_check in
        jdbc:postgresql://*) ;;
        *) die "CONTROL_ACCOUNTS_JDBC_URL must start with jdbc:postgresql://" ;;
    esac
else
    reconcile_persisted_var CONTROL_ACCOUNTS_DB_PASSWORD "${CONTROL_ACCOUNTS_DB_PASSWORD:-}" "shell environment"
    reconcile_persisted_var ZOOWAY_PG_DATA "${ZOOWAY_PG_DATA:-}" "shell environment"
    if [[ -n $existing_mode ]] && (( ! ENV_FOUND )) && [[ -n ${ZOOWAY_PG_DATA:-} ]]; then
        die "${ZOOWAY_DIR} already uses Docker volume ${project_name}_pg-data. Refusing to switch ZOOWAY_PG_DATA on re-run to protect existing database files."
    fi
    effective_pg_data="${ZOOWAY_PG_DATA:-$ENV_VALUE}"
fi

# Reconciliation only stages missing settings. Keep all existing lines verbatim.
write_env_vars() {
    local file=$1 idx encoded
    install_tmp_file=$(mktemp "$ZOOWAY_DIR/.env.XXXXXX")
    private_file "$install_tmp_file"
    if [[ -s $file ]]; then
        cat "$file" > "$install_tmp_file"
        printf '\n' >> "$install_tmp_file"
    fi
    for (( idx=0; idx<${#pending_keys[@]}; idx++ )); do
        encoded=$(encode_env_value "${pending_vals[idx]}")
        printf '%s=%s\n' "${pending_keys[idx]}" "$encoded" >> "$install_tmp_file"
    done
    mv -f -- "$install_tmp_file" "$file"
    install_tmp_file=""
}

fetch() {
    local remote_path=$1 local_name=$2
    local dest="$ZOOWAY_DIR/$local_name"
    install_tmp_file=$(mktemp "$ZOOWAY_DIR/.${local_name}.XXXXXX")
    if ! curl -fsSL "${RAW_ROOT}/${remote_path}" -o "$install_tmp_file"; then
        rm -f -- "$install_tmp_file"
        install_tmp_file=""
        die "Failed to download ${RAW_ROOT}/${remote_path}"
    fi
    mv -f -- "$install_tmp_file" "$dest"
    install_tmp_file=""
}

printf 'Downloading Zooway (%s) deployment files into %s ...\n' "$mode" "$ZOOWAY_DIR"
fetch "$compose_path" compose.yaml
fetch deploy/standalone/init-env.sh init-env.sh
chmod -- +x "$ZOOWAY_DIR/init-env.sh"

if [[ $mode != external-pg && -n ${ZOOWAY_PG_DATA:-} ]]; then
    case $ZOOWAY_PG_DATA in
        /*) mkdir -p -- "$ZOOWAY_PG_DATA" ;;
    esac
fi

if (( ${#pending_keys[@]} > 0 )); then
    write_env_vars "$env_file"
fi

# The parent holds the same lock as standalone init-env.sh until Compose has
# consumed the file. Source the helper in a subshell to avoid taking it twice.
cd -- "$ZOOWAY_DIR"
( source ./init-env.sh )
# Bash 3.2 does not apply errexit to a failed subshell in the parent.
init_status=$?
(( init_status == 0 )) || exit "$init_status"

compose_args=(--env-file .env -p "$project_name" -f compose.yaml)
for override in compose.override.yaml compose.override.yml; do
    if [[ -f $ZOOWAY_DIR/$override ]]; then
        compose_args+=(-f "$override")
        break
    fi
done
printf 'Pulling images and starting Zooway (%s) ...\n' "$stack_label"
unset CONTROL_ACCOUNTS_DB_PASSWORD CONTROL_ACCOUNTS_ADMIN_TOKEN ZOOWAY_CREDENTIAL_KEY CONTROL_ACCOUNTS_SERVICE_TOKEN
unset CONTROL_ACCOUNTS_JDBC_URL CONTROL_ACCOUNTS_DB_USER ZOOWAY_PG_DATA
docker compose "${compose_args[@]}" pull 8>&-
docker compose "${compose_args[@]}" up -d --wait 8>&-

if [[ $mode == external-pg ]]; then
    pg_data_hint="External PostgreSQL (CONTROL_ACCOUNTS_JDBC_URL)"
elif [[ -n $effective_pg_data ]]; then
    pg_data_hint="${effective_pg_data} (persisted across container rebuilds)"
else
    pg_data_hint="Docker volume ${project_name}_pg-data (persisted across container rebuilds)"
fi

check_host="$bind"
if [[ $check_host == "0.0.0.0" || $check_host == "::" || $check_host == "[::]" ]]; then
    check_host="127.0.0.1"
fi
url_host="$check_host"
case $url_host in
    *:*) [[ $url_host == '['*']' ]] || url_host="[${url_host}]" ;;
esac

if curl -fsS --max-time 5 "http://${url_host}:${port}/readyz" >/dev/null 2>&1; then
    printf '\nZooway is up and ready!\n'
else
    printf '\nContainers started. Check health with: curl -fsS http://%s:%s/readyz\n' "$url_host" "$port"
fi

token_service=app
if [[ $mode == cluster ]]; then token_service=control; fi
compose_hint="docker compose ${compose_args[*]}"
cat <<EOF

  Operator Console : http://${url_host}:${port}/control/
  Tenant Portal    : http://${url_host}:${port}/portal/
  OpenAI-compat API: http://${url_host}:${port}/gateway/v1
  PostgreSQL Data  : ${pg_data_hint}

Next steps:
  1. Read the active first-time setup token in a private terminal:
       cd ${dir_hint}
       ${compose_hint} exec -T ${token_service} printenv CONTROL_ACCOUNTS_ADMIN_TOKEN
  2. Open the Operator Console and click "首次初始化" to create your admin account.
  3. Manage the stack from the same directory:
       ${compose_hint} ps
       ${compose_hint} logs -f
       ${compose_hint} down
EOF
