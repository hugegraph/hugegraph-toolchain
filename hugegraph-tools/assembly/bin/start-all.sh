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
VERSION=""
INSTALL_PATH=""

function print_usage() {
    echo "USAGE: $0 -v {hugegraph-version} -p {install-path}"
    echo "eg   : $0 -v 0.8 -p ."
}

while getopts "v:p:" arg; do
    case ${arg} in
        v) VERSION="${OPTARG#version-}" ;;
        p) INSTALL_PATH="$OPTARG" ;;
        ?) print_usage && exit 1 ;;
    esac
done

if [[ "$VERSION" = "" || "$INSTALL_PATH" = "" ]]; then
    print_usage
    exit 1
fi

function abs_path() {
    SOURCE="${BASH_SOURCE[0]}"
    while [ -h "$SOURCE" ]; do
        DIR="$(cd -P "$(dirname "$SOURCE")" && pwd)"
        SOURCE="$(readlink "$SOURCE")"
        [[ $SOURCE != /* ]] && SOURCE="$DIR/$SOURCE"
    done
    echo "$(cd -P "$(dirname "$SOURCE")" && pwd)"
}

BIN=$(abs_path)
. "${BIN}"/util.sh

ensure_path_writable "${INSTALL_PATH}"

# Convert to absolute path
INSTALL_PATH="$(CDPATH= cd -P -- "${INSTALL_PATH}" && printf '%s.' "$PWD")" || exit 1
INSTALL_PATH="${INSTALL_PATH%.}"

cd "$BIN" || exit

# Check input version can be found in version-map.yaml
OPTIONAL_VERSIONS=$(awk -F ':' '/^version-[0-9]+[.][0-9]+:/ {printf "%s%s", sep, $1; sep=" "}' version-map.yaml)
if [[ ! "$VERSION" =~ ^[0-9]+[.][0-9]+$ || " $OPTIONAL_VERSIONS " != *" version-$VERSION "* ]]; then
    echo "Invalid version '${VERSION}' for hugegraph, the optional values are [$OPTIONAL_VERSIONS]"
    exit 1
fi

# The startup signal handler uses the same prerequisites as stop-all.
if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/jps" ]] && ! command -v jps >/dev/null; then
    echo "A JDK with jps is required. Set JAVA_HOME or add the JDK bin directory to PATH." >&2
    exit 1
fi
platform="$(uname -s)" || exit 1
case "$platform" in
    Linux) ;;
    Darwin)
        if ! command -v lsof >/dev/null; then
            echo "Install lsof to verify the JVM working directories before shutdown." >&2
            exit 1
        fi
        ;;
    *)
        echo "start-all requires Linux or macOS. Found '$platform'." >&2
        exit 1
        ;;
esac

# Parse module version from 'version-map.yaml'
SERVER_VERSION=$(parse_yaml version-map.yaml "version-${VERSION}" "server")
if [ "$SERVER_VERSION" = "" ]; then
    echo "Please check the format and content of file 'version-map.yaml' is normal"
    exit 1
fi
STUDIO_VERSION=$(parse_yaml version-map.yaml "version-${VERSION}" "studio")
if [ "$STUDIO_VERSION" = "" ]; then
    echo "Please check the format and content of file 'version-map.yaml' is normal"
    exit 1
fi

SERVER_DIR="${INSTALL_PATH}/hugegraph-${SERVER_VERSION}"
STUDIO_DIR="${INSTALL_PATH}/hugegraph-studio-${STUDIO_VERSION}"

if [ ! -d "${SERVER_DIR}" ]; then
    echo "The server dir ${SERVER_DIR} doesn't exist"
    exit 1
fi

if [ ! -d "${STUDIO_DIR}" ]; then
    echo "The studio dir ${STUDIO_DIR} doesn't exist"
    exit 1
fi

for component in "$SERVER_DIR" "$STUDIO_DIR"; do
    if ! installation_component_path "$INSTALL_PATH" "$component" >/dev/null; then
        echo "Component '$component' is outside the selected installation '$INSTALL_PATH'." >&2
        exit 1
    fi
done

function start_hugegraph_server() {
    "$SERVER_DIR"/bin/start-hugegraph.sh
    if [ $? -ne 0 ]; then
        echo "Failed to start HugeGraphServer, please check the logs under '$SERVER_DIR/logs' for details"
        exit 1
    fi
}

function start_hugegraph_studio() {
    # TODO: Let hugegraph-studio.sh can execute in any directory instead of $STUDIO_DIR
    cd "$STUDIO_DIR" || exit

    local server_host=$(read_property "conf/hugegraph-studio.properties" "studio.server.host")
    local server_port=$(read_property "conf/hugegraph-studio.properties" "studio.server.port")
    local server_url="http://${server_host}:${server_port}"
    local start_timeout_s=20

    echo "Starting HugeGraphStudio..."
    bin/hugegraph-studio.sh >/dev/null 2>&1 &

    pid="$!"
    trap '"$BIN/stop-all.sh" -p "$INSTALL_PATH" -v "$VERSION"; exit $?' SIGHUP SIGINT SIGQUIT SIGTERM

    wait_for_startup 'HugeGraphStudio' "$server_url" $start_timeout_s || {
        echo "Failed to start HugeGraphStudio, please check the logs under '$STUDIO_DIR/logs' for details"
        "$SERVER_DIR/bin/stop-hugegraph.sh"
        exit 1
    }
    cd ..
}

start_hugegraph_server
start_hugegraph_studio

echo "[OK] Started HugeGraphServer and HugeGraphStudio"
