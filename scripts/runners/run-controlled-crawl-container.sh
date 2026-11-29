#!/usr/bin/env bash
set -euo pipefail
: "${ONIONALL_RUN_REL:?Use scripts/runners/run-controlled-crawl.sh or scripts/runners/run-controlled-crawl.ps1}"
exec storm local -c storm.log.dir=/tmp/storm-logs -c storm.local.dir=/tmp/storm-local -c dev.zookeeper.path=/tmp/storm-zookeeper "$ONIONALL_RUN_REL/crawler-controlled.jar" org.apache.storm.flux.Flux "$ONIONALL_RUN_REL/topology.flux" --local-ttl 45
