#!/usr/bin/env bash
set -Eeuo pipefail
: "${ONIONALL_RUN_REL:?Use scripts/runners/run-tor-acceptance.sh}"
[[ ${ONIONALL_VERIFY_BEFORE_CRAWL:-0} == 0 || ${ONIONALL_VERIFY_BEFORE_CRAWL:-0} == 1 ]] || { echo 'ONIONALL_VERIFY_BEFORE_CRAWL must be 0 or 1' >&2; exit 2; }
# Verify from this exact container/client-address isolation context, not a
# different Compose probe. One finite series; any failure prevents Storm start.
if [[ ${ONIONALL_VERIFY_BEFORE_CRAWL:-0} == 1 ]]; then
    java -cp "/apache-storm/lib/*:/apache-storm/lib-common/*:$ONIONALL_RUN_REL/crawler-transport.jar" \
        dev.onionall.brawler.transport.RecoverySeriesProbe "${ONIONALL_SERIES_OUTPUT:-resumed-series.json}"
fi
exec storm local -c storm.log.dir=/tmp/storm-logs -c storm.local.dir=/tmp/storm-local -c dev.zookeeper.path=/tmp/storm-zookeeper "$ONIONALL_RUN_REL/crawler-transport.jar" org.apache.storm.flux.Flux "$ONIONALL_RUN_REL/${ONIONALL_TOPOLOGY:-topology.flux}" --local-ttl "${ONIONALL_CRAWL_TTL:-120}"
