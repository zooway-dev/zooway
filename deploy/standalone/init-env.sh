#!/usr/bin/env bash
set -euo pipefail
set +x
umask 077
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

keys=(CONTROL_ACCOUNTS_DB_PASSWORD CONTROL_ACCOUNTS_ADMIN_TOKEN ZOOWAY_CREDENTIAL_KEY CONTROL_ACCOUNTS_SERVICE_TOKEN)
locked=.env.init.lock
lockdir=.env.init.lock.d
tmp=""
lock_owned=0
cleanup() {
    if [[ -n $tmp ]]; then rm -f -- "$tmp"; fi
    if (( lock_owned )); then rmdir -- "$lockdir" 2>/dev/null || true; fi
}
trap cleanup EXIT

# install.sh sources this helper under the same directory lock it already holds.
if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    [[ ! -L $locked && ! -L $lockdir ]] || { echo "Refusing a symlink at $locked" >&2; exit 1; }
    if command -v flock >/dev/null 2>&1; then
        exec 9>>"$locked"
        # Serialize the read/merge/rename of .env. The kernel releases flock on exit or interruption.
        flock -x 9
    else
        # Portable atomic directory lock fallback for macOS (where flock is not installed by default).
        waited=0
        while ! mkdir -- "$lockdir" 2>/dev/null; do
            waited=$((waited + 1))
            if (( waited >= 100 )); then
                echo "Timed out waiting for $lockdir (remove it if no other init-env.sh is running)." >&2
                exit 1
            fi
            sleep 0.1
        done
        lock_owned=1
    fi
fi
[[ ! -L .env && ( ! -e .env || -f .env ) ]] || { echo "Expected a regular .env file" >&2; exit 1; }

# Some WSL mounts ignore Unix modes. Fail before writing credentials if the filesystem cannot enforce 0600.
file_mode() {
    stat -c %a -- "$1" 2>/dev/null || stat -f %Lp -- "$1" 2>/dev/null || true
}

private_file() {
    chmod -- 600 "$1"
    [[ $(file_mode "$1") == 600 ]] || { echo 'The filesystem cannot enforce 0600. Use init-env.ps1 on Windows or a Linux/macOS filesystem.' >&2; exit 1; }
}

# Read only assignment names. Quoted multi-line values can themselves contain a line resembling NAME=value.
existing=()
if [[ -f .env ]]; then
    private_file .env
    quote=''
    while IFS= read -r line || [[ -n $line ]]; do
        if [[ -z $quote ]]; then
            line=${line#$'\xef\xbb\xbf'}
            line=${line#"${line%%[![:space:]]*}"}
            if [[ $line == export[[:space:]]* ]]; then
                line=${line#export}
                line=${line#"${line%%[![:space:]]*}"}
            fi
            name=${line%%[[:space:]=:#]*}
            [[ -n $name ]] || continue
            tail=${line#"$name"}
            tail=${tail#"${tail%%[![:space:]]*}"}
            case $tail in
                ''|'#'*) existing+=("$name"); continue ;;
                '='*|':'*) existing+=("$name") ;;
                *) continue ;;
            esac
            line=${tail:1}
            line=${line#"${line%%[![:space:]]*}"}
            case $line in \"*|\'*) quote=${line:0:1}; line=${line:1} ;; *) continue ;; esac
        fi
        for ((i=0; i<${#line}; ++i)); do
            ch=${line:i:1}
            if [[ $ch == "$quote" ]]; then quote=''; break; fi
            if [[ $ch == '\' ]]; then i=$((i + 1)); fi
        done
    done < .env
    [[ -z $quote ]] || { echo "Unterminated quoted value in .env. Correct it and retry." >&2; exit 1; }
fi

missing=()
for key in "${keys[@]}"; do
    for name in ${existing[@]+"${existing[@]}"}; do [[ $key != "$name" ]] || continue 2; done
    missing+=("$key")
done
if (( ${#missing[@]} > 0 )); then
    tmp=$(mktemp .env.init.XXXXXXXX)
    private_file "$tmp"
    if [[ -s .env ]]; then cat .env > "$tmp"; printf '\n' >> "$tmp"; fi
    for key in ${missing[@]+"${missing[@]}"}; do
        value=$(od -An -v -N32 -tx1 /dev/urandom | tr -d '[:space:]')
        [[ ${#value} == 64 ]] || { echo "Could not generate a 256-bit secret" >&2; exit 1; }
        printf '%s=%s\n' "$key" "$value" >> "$tmp"
    done
    mv -f -- "$tmp" .env
    tmp=""
fi
printf '.env ready (%d settings added).\n' "${#missing[@]}"
