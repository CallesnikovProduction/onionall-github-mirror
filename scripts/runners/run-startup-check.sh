#!/usr/bin/env bash
set -Eeuo pipefail
if [[ ${1:-} == --help ]]; then
    echo 'Run an isolated empty-store canonical Frontier/CLI startup smoke. Requires the built CLI, owning Frontier JAR, Python and Docker. Retains .runtime/startup evidence and volumes.'
    exit 0
fi
(( $# == 0 )) || { echo 'Unexpected arguments; use --help.' >&2; exit 2; }
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
exec "${PYTHON:-python3}" -B "$root/test/controlled/startup.py"
