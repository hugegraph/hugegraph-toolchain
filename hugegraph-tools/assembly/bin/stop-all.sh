#!/bin/bash
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with this
# work for additional information regarding copyright ownership. The ASF
# licenses this file to You under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
# WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
# License for the specific language governing permissions and limitations
# under the License.
#
function abs_path() {
    SOURCE="${BASH_SOURCE[0]}"
    while [ -h "$SOURCE" ]; do
        DIR="$(cd -P "$(dirname "$SOURCE")" && pwd)"
        SOURCE="$(readlink "$SOURCE")"
        [[ $SOURCE != /* ]] && SOURCE="$DIR/$SOURCE"
    done
    echo "$(cd -P "$(dirname "$SOURCE")" && pwd)"
}

BIN="$(abs_path)"
. "$BIN/util.sh" || exit 1

install_path=.
version=
usage() {
    echo "Usage: $0 [-p installation-directory] [-v version]"
}

while getopts "p:v:h" option; do
    case "$option" in
        p) install_path="$OPTARG" ;;
        v)
            version="${OPTARG#version-}"
            [[ "$version" =~ ^[0-9]+[.][0-9]+$ ]] || { usage >&2; exit 1; }
            ;;
        h) usage; exit 0 ;;
        *) usage >&2; exit 1 ;;
    esac
done
shift $((OPTIND - 1))
if (( $# )) || [[ -z "$install_path" ]]; then
    usage >&2
    exit 1
fi

[[ "$install_path" = /* ]] || install_path="./$install_path"
install_path="$(CDPATH= cd -P -- "$install_path" && printf '%s.' "$PWD")" || exit 1
install_path="${install_path%.}"
platform="$(uname -s)" || exit 1
case "$platform" in
    Linux) ;;
    Darwin)
        command -v lsof >/dev/null || { echo "Install lsof to identify the JVM working directory." >&2; exit 1; }
        ;;
    *)
        echo "Cannot verify installation ownership on $platform; no processes stopped." >&2
        exit 1
        ;;
esac

if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/jps" ]]; then
    jps="$JAVA_HOME/bin/jps"
else
    jps="$(command -v jps)" || { echo "A JDK with jps is required to identify HugeGraph processes." >&2; exit 1; }
fi

server_dirs=()
studio_dirs=()
add_component() {
    local path kind="$2"
    # Accept aliases only for component directories within this installation.
    path="$(installation_component_path "$install_path" "$1")" || return 0
    path="${path%.}"
    if [[ "$kind" == server && -f "$path/bin/start-hugegraph.sh" ]]; then
        server_dirs+=("$path")
    elif [[ "$kind" == studio && -f "$path/bin/hugegraph-studio.sh" ]]; then
        studio_dirs+=("$path")
    fi
}

if [[ -n "$version" ]]; then
    server_version="$(parse_yaml "$BIN/version-map.yaml" "version-$version" server)"
    studio_version="$(parse_yaml "$BIN/version-map.yaml" "version-$version" studio)"
    if [[ -z "$server_version" || -z "$studio_version" ]]; then
        echo "Unknown HugeGraph version '$version'." >&2
        exit 1
    fi
    add_component "$install_path/hugegraph-$server_version" server
    add_component "$install_path/hugegraph-studio-$studio_version" studio
else
    for path in "$install_path"/{hugegraph-*,apache-hugegraph-*}; do
        case "${path##*/}" in
            *hugegraph-studio-*) add_component "$path" studio ;;
            *)                  add_component "$path" server ;;
        esac
    done
fi
if (( ${#server_dirs[@]} + ${#studio_dirs[@]} == 0 )); then
    echo "No Server or Studio installation found under '$install_path'." >&2
    exit 1
fi

# The JDK reports the actual Java main class, unlike substring matching in ps.
read_jvms() {
    "$jps" -l
}

process_signature() {
    if [[ "$platform" == Linux ]]; then
        local stat
        local fields=()
        IFS= read -r stat 2>/dev/null < "/proc/$1/stat" || return 1
        # The command name in parentheses can itself contain spaces or parentheses.
        read -r -a fields <<< "${stat##*) }"
        [[ "${fields[19]:-}" =~ ^[0-9]+$ ]] || return 1
        case "${fields[0]}" in Z|X) return 1 ;; esac
        printf '%s ' "${fields[19]}"
        LC_ALL=C ps -ww -p "$1" -o args=
    else
        LC_ALL=C ps -ww -p "$1" -o lstart= -o args=
    fi
}

process_cwd() {
    if [[ "$platform" == Linux ]]; then
        # Capture the directory now rather than returning a path that tracks the PID.
        CDPATH= cd -P -- "/proc/$1/cwd" 2>/dev/null && printf '%s.' "$PWD"
        return
    fi
    local field
    while IFS= read -r -d '' field; do
        if [[ "$field" == n/* ]]; then
            printf '%s.' "${field#n}"
            return
        fi
    done < <(lsof -a -p "$1" -d cwd -F0n 2>/dev/null)
    return 1
}

identify_component() {
    local cwd="$1" path
    shift
    for path in "$@"; do
        if [[ ! -L "$path" && "$cwd" -ef "$path" ]]; then
            printf '%s.' "$path"
            return 0
        fi
    done
    return 1
}

jvms="$(read_jvms)" || { echo "Unable to list JVMs; no processes stopped." >&2; exit 1; }
pids=()
classes=()
scopes=()
signatures=()
status=0

while read -r pid main extra; do
    [[ "$pid" =~ ^[1-9][0-9]*$ && -z "$extra" ]] || continue
    case "$main" in
        com.baidu.hugegraph.dist.HugeGraphServer|org.apache.hugegraph.dist.HugeGraphServer|\
        org.apache.hugegraph.bootstrap.HugeGraphServerBootstrap)
            scope=("${server_dirs[@]}") ;;
        com.baidu.hugegraph.studio.HugeGraphStudio|org.apache.hugegraph.studio.HugeGraphStudio)
            scope=("${studio_dirs[@]}") ;;
        *) continue ;;
    esac
    (( ${#scope[@]} > 0 )) || continue
    signature="$(process_signature "$pid")" || continue
    if ! cwd="$(process_cwd "$pid")"; then
        echo "Cannot verify the installation of pid $pid; skipping it." >&2
        status=1
        continue
    fi
    cwd="${cwd%.}"
    component="$(identify_component "$cwd" "${scope[@]}")" || continue
    pids+=("$pid")
    classes+=("$main")
    scopes+=("${component%.}")
    signatures+=("$signature")
done <<< "$jvms"

if (( ${#pids[@]} == 0 )); then
    echo "No matching HugeGraph JVM is running under '$install_path'."
    exit "$status"
fi

signaled=()
for i in "${!pids[@]}"; do
    pid="${pids[$i]}"
    main="${classes[$i]}"
    active="$(read_jvms)" || { echo "Unable to verify JVM $pid; skipping it." >&2; status=1; continue; }
    if ! awk -v pid="$pid" -v main="$main" '$1 == pid && $2 == main { found=1 } END { exit !found }' <<< "$active" ||
       ! cwd="$(process_cwd "$pid")" ||
       ! component="$(installation_component_path "$install_path" "${scopes[$i]}")" ||
       [[ "${component%.}" != "${scopes[$i]}" || ! "${cwd%.}" -ef "${component%.}" ]] ||
       [[ "$(process_signature "$pid")" != "${signatures[$i]}" ]]; then
        echo "JVM $pid exited or changed identity; no signal sent." >&2
        continue
    fi
    if kill -TERM "$pid"; then
        echo "Sent TERM to ${main##*.} (pid $pid) in '$install_path'." >&2
        signaled+=("$i")
    else
        status=1
    fi
done

# Every selected JVM receives at least 10 seconds after its TERM signal.
deadline=$((SECONDS + 10))
for i in "${signaled[@]}"; do
    pid="${pids[$i]}"
    while [[ "$(process_signature "$pid")" == "${signatures[$i]}" ]]; do
        if (( SECONDS >= deadline )); then
            echo "JVM $pid did not stop within 10 seconds." >&2
            status=1
            break
        fi
        sleep 1
    done
done
exit "$status"
