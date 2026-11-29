#!/usr/bin/env bash
set -Eeuo pipefail

if [[ ${1:-} == --help ]]; then
    printf '%s\n' 'Run the controlled HTTP crawl and persistence acceptance. Requires ./onionall build --images, JDK25, Python and Docker. Each run retains its volume and evidence. Settings: JAVA_HOME, PYTHON, ONIONALL_HTTP_PROJECT_NAME, ONIONALL_HTTP_CACHED_IMAGES, ONIONALL_STORM_IMAGE.'
    exit 0
fi
(( $# == 0 )) || { echo 'Unexpected arguments; use --help.' >&2; exit 2; }

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
cd -- "$root"
python=${PYTHON:-python3}
javac=${JAVA_HOME:+$JAVA_HOME/bin/}javac
jar_tool=${JAVA_HOME:+$JAVA_HOME/bin/}jar
for tool in docker "$python" "$javac" "$jar_tool"; do
    command -v "$tool" >/dev/null || { echo "Required command unavailable: $tool" >&2; exit 1; }
done
[[ -s target/onionall-brawler.jar ]] || { echo 'Build first: mvn clean verify' >&2; exit 1; }
project=${ONIONALL_HTTP_PROJECT_NAME:-"onionall-controlled-$("$python" -c 'import uuid; print(uuid.uuid4().hex[:12])')"}
[[ $project =~ ^(onionall-controlled-[a-f0-9]{12}|onionall-transport-[a-f0-9]{12}-controlled)$ ]] || { echo 'Invalid ONIONALL_HTTP_PROJECT_NAME' >&2; exit 2; }
[[ ${ONIONALL_HTTP_CACHED_IMAGES:-0} == 0 || ${ONIONALL_HTTP_CACHED_IMAGES:-0} == 1 ]] || { echo 'ONIONALL_HTTP_CACHED_IMAGES must be 0 or 1' >&2; exit 2; }
export ONIONALL_PULL_POLICY=missing
if [[ ${ONIONALL_HTTP_CACHED_IMAGES:-0} == 1 ]]; then export ONIONALL_PULL_POLICY=never; fi
export ONIONALL_RUN_REL=".runtime/controlled/$project"
export ONIONALL_RUN_DIR="$root/$ONIONALL_RUN_REL"
run_dir=$ONIONALL_RUN_DIR
[[ ! -e $run_dir ]] || { echo "Refusing to reuse Controlled HTTP evidence: $run_dir" >&2; exit 2; }
mkdir -p -- "$run_dir/classes"
export ONIONALL_RUNTIME_DIR="$run_dir"
export ONIONALL_RUNTIME_USER="${ONIONALL_RUNTIME_USER:-1000:1000}"
compose=(docker compose -p "$project" -f compose.yaml -f "$run_dir/deployment.json")
cleanup_needed=false
verified=false

compose_log() {
    local log=$1
    shift
    "${compose[@]}" "$@" 2>&1 | tee "$run_dir/$log"
}
cleanup() {
    local status=$? cleanup_status=0 remaining
    trap - EXIT ERR INT TERM
    set +e
    if $cleanup_needed; then
        "${compose[@]}" ps -a --format json > "$run_dir/services-final.json" || cleanup_status=1
        "${compose[@]}" logs --no-color > "$run_dir/services.log" 2>&1 || cleanup_status=1
        compose_log cleanup.log down --timeout 60 || cleanup_status=1
        remaining=$("${compose[@]}" ps -aq) || cleanup_status=1
        [[ -z $remaining ]] || cleanup_status=1
        docker volume ls --filter "label=com.docker.compose.project=$project" --format '{{.Name}}' > "$run_dir/retained-volumes.txt" || cleanup_status=1
        docker volume inspect "${project}_frontier-data" > "$run_dir/retained-volume.json" || cleanup_status=1
        if (( cleanup_status != 0 )); then
            echo "Cleanup could not be verified; inspect $project. Volume retained." >&2
            if (( status == 0 )); then status=1; fi
        elif $verified && (( status == 0 )); then
            "$python" - "$run_dir" "$project" "$ONIONALL_RUN_REL" <<'PY'
import json, pathlib, sys
path, project, relative = sys.argv[1:]
result = dict(assertions_passed=True, containers_removed=True, project=project,
              evidence=relative, volume_retained=project + '_frontier-data')
(pathlib.Path(path) / 'result.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
PY
            status=$?
        fi
    fi
    if (( status != 0 )); then
        echo "Controlled HTTP failed (exit $status). Evidence: $run_dir; persistent volumes are never deleted." >&2
    else
        echo "Controlled HTTP assertions and cleanup passed. Evidence: $run_dir"
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'echo "Controlled HTTP command failed at line $LINENO: $BASH_COMMAND" >&2' ERR
trap 'exit 130' INT
trap 'exit 143' TERM

ready() {
    local phase=$1 probe_name="$project-probe-$1" ids
    docker network inspect "${project}_crawler" > "$run_dir/network-$phase.json"
    ids=$("${compose[@]}" ps -aq frontier fixture)
    local -a services=()
    mapfile -t services <<< "$ids"
    [[ ${#services[@]} == 2 && -n ${services[0]} && -n ${services[1]} ]]
    docker inspect "${services[@]}" > "$run_dir/services-$phase.json"
    "$python" - "$run_dir/services-$phase.json" "${project}_crawler" <<'PY'
import json, sys
services = json.load(open(sys.argv[1], encoding='utf-8'))
if len(services) != 2:
    raise SystemExit('Controlled HTTP requires two services')
for service in services:
    name = service['Config']['Labels']['com.docker.compose.service']
    network = service['NetworkSettings']['Networks'].get(sys.argv[2], {})
    if not service['State']['Running'] or name not in network.get('Aliases', []):
        raise SystemExit(name + ' stopped or missing network alias')
PY
    "$python" test/controlled/deployment.py "$run_dir" --fixture-inspection "$run_dir/services-$phase.json"
    local code=0
    compose_log "ready-$phase.log" run --name "$probe_name" --no-deps probe ready || code=$?
    docker inspect "$probe_name" > "$run_dir/probe-$phase.json" || { if (( code == 0 )); then code=1; fi; }
    docker rm "$probe_name" > "$run_dir/probe-cleanup-$phase.log" 2>&1 || { if (( code == 0 )); then code=1; fi; }
    return "$code"
}

docker info > "$run_dir/docker-info.log" 2>&1 || { echo "Docker API unavailable or denied; run this runner in a host terminal. See $run_dir/docker-info.log" >&2; exit 1; }
"$python" test/controlled/prepare.py "$run_dir"
"$javac" --release 25 -cp target/onionall-brawler.jar -d "$run_dir/classes" test/controlled/*.java
cp -- target/onionall-brawler.jar "$run_dir/crawler-controlled.jar"
"$jar_tool" --update --file "$run_dir/crawler-controlled.jar" -C "$run_dir/classes" . -C test/controlled/resources .
"${compose[@]}" config --quiet
"${compose[@]}" --profile tools config --format json > "$run_dir/compose.json"
if [[ ${ONIONALL_HTTP_CACHED_IMAGES:-0} != 1 ]]; then compose_log pull.log pull frontier-init frontier fixture; fi
printf '{"cached_images":%s,"pull_policy":"%s"}\n' "$([[ ${ONIONALL_HTTP_CACHED_IMAGES:-0} == 1 ]] && echo true || echo false)" "$ONIONALL_PULL_POLICY" > "$run_dir/image-policy.json"
docker image inspect crawlercommons/url-frontier:2.4 "${ONIONALL_STORM_IMAGE:-onionall-storm:3.1.0-jre25-cleanup2}" python:3.12-slim > "$run_dir/images.json"
cleanup_needed=true
compose_log startup.log up -d --wait --wait-timeout 60 frontier fixture
compose_log filter-check.log run --rm --no-deps probe filter-check
compose_log delay-check.log run --rm --no-deps probe delay-check
ready initial
"${compose[@]}" run --rm --no-deps probe snapshot empty.json
"$python" - "$run_dir/empty.json" <<'PY'
import json, sys
if json.load(open(sys.argv[1], encoding='utf-8-sig'))['entries'] != []:
    raise SystemExit('Fresh volume was not empty')
PY
"${compose[@]}" run --rm --no-deps probe seed root
compose_log crawl-first.log run --rm --no-deps crawler
printf '%s\n' '{"first_exit_code":0}' > "$run_dir/crawl-runtime.json"
"${compose[@]}" run --rm --no-deps probe snapshot crawled.json
"${compose[@]}" run --rm --no-deps probe seed pending
"${compose[@]}" run --rm --no-deps probe snapshot before.json
compose_log frontier-stop.log stop --timeout 30 frontier
compose_log frontier-before.log logs --no-color frontier
# Only the container is removed; the same named RocksDB volume is reopened.
"${compose[@]}" rm -f frontier
"${compose[@]}" up -d --wait --wait-timeout 60 frontier
ready recreated
"${compose[@]}" run --rm --no-deps probe snapshot after.json
compose_log crawl-second.log run --rm --no-deps crawler
printf '%s\n' '{"first_exit_code":0,"second_exit_code":0}' > "$run_dir/crawl-runtime.json"
"${compose[@]}" run --rm --no-deps probe snapshot final.json
"$python" test/controlled/verify.py "$run_dir" 2>&1 | tee "$run_dir/verification.log"
verified=true
