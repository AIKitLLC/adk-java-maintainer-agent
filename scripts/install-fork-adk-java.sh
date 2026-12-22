#!/usr/bin/env bash
# Builds/links the AIKitLLC/adk-java fork runtime into ~/.m2 for -Pdogfood-fork self-dogfooding.
# Never writes to upstream google/adk-java (read-only).
set -euo pipefail

export GIT_TERMINAL_PROMPT=0

FORK_DIR="${ADK_JAVA_FORK_DIR:-}"
CHECK_ONLY=0
for arg in "$@"; do
  case "${arg}" in
    --check-only) CHECK_ONLY=1 ;;
    --fork-dir=*) FORK_DIR="${arg#*=}" ;;
    *) echo "Unknown arg: ${arg}" >&2; exit 2 ;;
  esac
done

M2_MARKER="${HOME}/.m2/repository/com/google/adk/google-adk"
STAMP_FILE="${HOME}/.m2/repository/com/google/adk/.adk-java-fork-sha"

if [[ "${CHECK_ONLY}" == "1" ]]; then
  if [[ -d "${M2_MARKER}" ]]; then
    echo "adk-java fork artifacts found in ${M2_MARKER} (stamp=$(cat "${STAMP_FILE}" 2>/dev/null || echo unknown))"
    exit 0
  fi
  echo "adk-java fork artifacts not yet installed in ${M2_MARKER}; run with ADK_JAVA_FORK_DIR=/path/to/AIKitLLC/adk-java."
  exit 0
fi

if [[ -z "${FORK_DIR}" ]]; then
  echo "ADK_JAVA_FORK_DIR is unset; skipping fork install (standalone CI mode)."
  exit 0
fi

if [[ ! -d "${FORK_DIR}" ]]; then
  echo "ERROR: ADK_JAVA_FORK_DIR does not exist: ${FORK_DIR}" >&2
  exit 1
fi

FORK_SHA="$(git -C "${FORK_DIR}" rev-parse HEAD 2>/dev/null || echo unknown)"
if [[ "${FORK_SHA}" != "unknown" && -f "${STAMP_FILE}" && "$(cat "${STAMP_FILE}")" == "${FORK_SHA}" && -d "${M2_MARKER}" ]]; then
  echo "adk-java fork ${FORK_SHA} already installed in ~/.m2; skipping rebuild."
  exit 0
fi

MVN_BIN="${FORK_DIR}/mvnw"
if [[ ! -x "${MVN_BIN}" ]]; then
  MVN_BIN="mvn"
fi

echo "Installing AIKitLLC/adk-java (${FORK_SHA}) from ${FORK_DIR} into ~/.m2..."
"${MVN_BIN}" -B -ntp -f "${FORK_DIR}/pom.xml" \
  -Daether.connector.http.connectionTimeout=30000 \
  -Daether.connector.http.requestTimeout=120000 \
  -DskipTests install

mkdir -p "$(dirname "${STAMP_FILE}")"
echo "${FORK_SHA}" > "${STAMP_FILE}"
echo "Installed AIKitLLC/adk-java ${FORK_SHA} into ~/.m2."
