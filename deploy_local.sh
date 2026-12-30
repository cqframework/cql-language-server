#!/usr/bin/env bash

set -euo pipefail

CQL_REPO=""
CR_REPO=""
LS_REPO=""
RESTORE=false

usage() {
    echo "Usage: $0 --cql-repo <path> --ls-repo <path> --cr-repo <path>"
    echo "       $0 --restore"
}

restart_language_server() {
    echo "Checking for running language server..."

    local LS_PID
    LS_PID="$(pgrep -f 'cql-ls-server.*\.jar' || true)"

    if [[ -z "$LS_PID" ]]; then
        echo "No running language server found."
    elif [[ "$LS_PID" == *$'\n'* ]]; then
        echo "Multiple language server processes found." >&2
        echo "Please restart the language server manually." >&2
    else
        echo "Restarting language server (PID: $LS_PID)..."
        kill "$LS_PID"
    fi
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --cql-repo)
            CQL_REPO="${2:?Missing CQL repository path}"
            shift 2
            ;;
        --cr-repo)
            CR_REPO="${2:?Missing CQL repository path}"
            shift 2
            ;;
        --ls-repo)
            LS_REPO="${2:?Missing language server repository path}"
            shift 2
            ;;
        --help|-h)
            usage
            exit 0
            ;;
        --restore)
            RESTORE=true
            shift
            ;;
        *)
            echo "Unknown argument: $1" >&2
            usage
            exit 1
            ;;
    esac
done

if [[ "$RESTORE" == false ]] && [[ -z "$CQL_REPO" || -z "$LS_REPO"  || -z "$CR_REPO" ]]; then
    usage
    exit 1
fi

echo "Validating VSCode extension..."

EXTENSION_JAR="$(find "$HOME/.vscode/extensions" \
    -type f \
    -path '*/cqframework.cql-*/dist/java-support/jars/cql-ls-server-*.jar')"

if [[ -z "$EXTENSION_JAR" ]]; then
    echo "Installed language server JAR not found" >&2
    exit 1
fi

if [[ "$EXTENSION_JAR" == *$'\n'* ]]; then
    echo "Multiple installed language server JARs found:" >&2
    echo "$EXTENSION_JAR" >&2
    exit 1
fi

echo "Installed language server JAR: $EXTENSION_JAR"

if [[ "$RESTORE" == true ]]; then
    if [[ ! -f "$EXTENSION_JAR.bak" ]]; then
        echo "Error: No backup JAR found." >&2
        exit 1
    fi

    mv -f "$EXTENSION_JAR.bak" "$EXTENSION_JAR" || exit 1

    restart_language_server

    echo "Original language server JAR restored."
    exit 0
fi

if [[ ! -x "$CQL_REPO/gradlew" ]]; then
    echo "$CQL_REPO/gradlew must be executable" >&2
    exit 1
fi

if [[ ! -x "$CR_REPO/gradlew" ]]; then
    echo "$CR_REPO/gradlew must be executable" >&2
    exit 1
fi

if [[ ! -x "$LS_REPO/mvnw" ]]; then
    echo "$LS_REPO/mvnw must be executable" >&2
    exit 1
fi

CQL_REPO="$(cd "$CQL_REPO" && pwd -P)"
CR_REPO="$(cd "$CR_REPO" && pwd -P)"
LS_REPO="$(cd "$LS_REPO" && pwd -P)"

echo "CQL repository: $CQL_REPO"
echo "Language server repository: $LS_REPO"

JAR_NAME="$(basename "$EXTENSION_JAR")"
EXPECTED_LS_VERSION="${JAR_NAME#cql-ls-server-}"
EXPECTED_LS_VERSION="${EXPECTED_LS_VERSION%.jar}"
EXPECTED_LS_TAG="v${EXPECTED_LS_VERSION}"

echo "Current plugin version: $EXPECTED_LS_TAG"
echo "Checking local version..."

CURRENT_LS_TAG="$(git -C "$LS_REPO" describe --always --tags)"

if [[ "$CURRENT_LS_TAG" != "$EXPECTED_LS_TAG" ]]; then
    echo "Warning: Language server version mismatch." >&2
    echo "Expected: $EXPECTED_LS_TAG" >&2
    echo "Current: ${CURRENT_LS_TAG}" >&2
    echo "Proceeding with the currently checked-out version." >&2
fi

echo "Building and publishing CQL..."

CQL_VERSION="$("$CQL_REPO/gradlew" -p "$CQL_REPO" -q properties | grep '^version:' | cut -d ' ' -f 2)"

echo "CQL version: $CQL_VERSION"

(cd "$CQL_REPO" && ./gradlew publishToMavenLocal)

echo "Building and publishing clinical-reasoning..."

CR_VERSION="$("$CR_REPO/gradlew" -p "$CR_REPO" -q properties | grep '^version:' | cut -d ' ' -f 2)"

echo "Clinical-reasoning version: $CR_VERSION"

"$CR_REPO/gradlew" -p "$CR_REPO" \
    --include-build "$CQL_REPO" \
    clean publishToMavenLocal

echo "Building language server with engine version: $CQL_VERSION"

(cd "$LS_REPO" && ./mvnw clean package -Dcql.version="$CQL_VERSION" -Dcqf-fhir-cr.version="$CR_VERSION" -DskipTests)

echo "Locating language server JAR..."

LS_JAR="$(find "$LS_REPO/ls/server/target" \
    -maxdepth 1 \
    -type f \
    -name 'cql-ls-server-*.jar')"

if [[ -z "$LS_JAR" ]]; then
    echo "Language server JAR not found" >&2
    exit 1
fi

echo "New language server JAR: $LS_JAR"

if [[ ! -f "$EXTENSION_JAR.bak" ]]; then
    echo "Backing up original language server JAR..."
    cp "$EXTENSION_JAR" "$EXTENSION_JAR.bak"
fi

echo "Deploying local language server JAR..."

cp "$LS_JAR" "$EXTENSION_JAR.tmp"
mv -f "$EXTENSION_JAR.tmp" "$EXTENSION_JAR"

echo "Language server JAR deployed successfully"

restart_language_server

echo "Local deploy complete."
echo "Please make sure VSCode is running in extension debug mode: code --inspect-extensions=9333 ."
echo "Java debugger at localhost:1044."
