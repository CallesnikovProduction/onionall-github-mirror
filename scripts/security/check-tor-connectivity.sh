#!/usr/bin/env bash
set -Eeuo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
exec "${PYTHON:-python3}" "$root/test/transport/tor_preflight.py" "$root/.runtime/transport/connectivity-preflight" "$@"
