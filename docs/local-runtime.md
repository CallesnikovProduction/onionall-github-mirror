# Local product runtime

`./onionall` is the canonical Linux/Bash entrypoint. It reuses the JVM CLI,
generated product graph and authenticated custom Frontier through the single
`compose.yaml`. Stock-client test scenarios use generated overrides in their
isolated evidence directories; existing historical volumes remain untouched.

## Build

Requires Bash and Docker Engine/Compose. All build toolchains run in Docker.
Use the [portable development workflow](../README.md#development-without-installing-java).

```sh
./onionall build --images
./onionall test
```

The launcher builds the JDK 25 toolchain image, verifies root and crawler POMs,
packages the CLI and prepares/builds the independent Frontier Maven project.
The image also builds `libonionall_content.so` with the pinned Rust compiler.
`target/onionall/lib/` carries the library with the CLI. The launcher supplies
its absolute path and enables Java 25 native access. Archive HTML Markdown and
Research session results/export require the library when processing archived HTML.
The operation reports an error if the library or its ABI is unavailable.
The same image ships the Rust operational CLI. It owns Compose lifecycle and
forwards JVM commands with the existing deployment defaults.
The exact pinned base is extracted automatically; no manual JAR download needed.
Maven/Wrapper caches persist under `.runtime/`, outputs use the caller UID/GID.
`--clean` affects generated Maven outputs, never runtime storage. Legacy native
build scripts remain available with an explicitly selected JDK 25 and Rust 1.93+
with its platform linker. A direct Maven build places the native library under
`target/content-native/release/` (`onionall_content.dll` on Windows).
For direct JVM CLI invocations, pass
`--enable-native-access=ALL-UNNAMED -Donionall.content.library=<absolute-library-path>`
or supply the absolute path through `ONIONALL_CONTENT_LIBRARY`.
The packaged launcher selects the managed library beside the CLI JAR.

IDEA: import `crawler/pom.xml` and `frontier-server/pom.xml` as separate Maven
projects, with Maven JDK 25. First prepare the server's exact pinned dependency:

```sh
java frontier-server/build-support/FrontierBuild.java prepare "$URLFRONTIER_BASE_JAR" frontier-server
```

Use standard `src/main/java` and `src/test/java`. Never mark the whole server
directory as Sources Root. Its bytecode remains release 11 on JDK 25. This is
independent Maven import; the root POM does not aggregate these projects.

## Transport recovery

The local transport controllers share the application's toolchain image.
`./onionall build` builds the Rust binary with the pinned Docker toolchain,
and `./onionall test` runs formatting, lint, Rust tests and CLI replays.
For recovery on Windows, build the image from the checkout in PowerShell or
Git Bash, then run the commands in Git Bash with Docker Desktop in the
`desktop-linux` context.

```sh
docker build --platform linux/amd64 -f docker/toolchain/Dockerfile -t onionall-toolchain:jdk25 .
```

Use an existing isolated transport project and its matching evidence directory under
`.runtime/transport/`. The configured bridge file and probe JAR are required.
`ONIONALL_BRIDGES_FILE` and `ONIONALL_STORM_IMAGE` select the same inputs as the transport harness.
The full transport scenario runner uses the same image for assisted recovery.

```sh
./onionall recover "$project" ".runtime/transport/$project"
./onionall supervise "$project" ".runtime/transport/$project"
```

Both commands return JSON. Exit 0 means the operation passed, 1 means it was
blocked, and 2 means the usage was invalid. Recovery accepts
`--detection <filename>` to read a specific observation and `--diagnostics`
to enable protocol diagnostics. Each command reserves its existing journal
and refuses to repeat it. See the [recovery contract](m2-hardening.md#single-cycle-recovery-contract).

## Compose services and profiles

| Service | Lifecycle | Profile |
| --- | --- | --- |
| `frontier-init` | One-shot named-volume ownership initialization | Core |
| `frontier` | Long-running authenticated Admission/RocksDB server | Core |
| `tor-state-init` | One-shot retained Tor state initialization | `tor` |
| `tor` | Long-running official Tor/obfs4 gateway | `tor` |
| `socks-fixture` | Internal synthetic SOCKS responder, no external forwarding | `fixture` |
| `crawler` | On-demand packaged application CLI | `tools` |
| `probe` | On-demand bounded runtime diagnostics | `tools` |

`./onionall up` selects `tor`; `./onionall --fixture up` selects `fixture`.
The lifecycle controller waits for existing readiness checks and invokes
`crawler`/`probe` explicitly. Do not use an unqualified `compose up` as the
application launcher. `.env.example` documents deployment inputs. Plain
`docker compose config` needs no unrelated test variables or private bridges.
The platform stays `linux/amd64`: pinned images and native JVM/JNI/content
artifacts are qualified for that target; native ARM remains unverified.

Compose project `onionall-runtime` is retained intentionally. Its effective
volume names and `.runtime/local` bind mount are unchanged; renaming the Compose
file does not migrate, copy or delete existing data. Fixture and test projects
have separate volumes. Do not run a stock-client override against product state.

## Start, health and safe stop

Existing installations keep their private bridge file in place. If it is still
under `.secrets/m2/`, set `ONIONALL_BRIDGES_FILE` to that existing absolute path
before `up`; the new default is `.secrets/tor/bridges.conf`. No secret or Tor
identity is moved automatically. Historical isolated test projects remain on
their original volumes/evidence; use the matching old checkout for their old
recovery controller. New test runs use fresh semantic project names.

```sh
export ONIONALL_BRIDGES_FILE=/absolute/path/to/private-bridges.conf
./onionall up
./onionall status
./onionall down
```

The private file follows the existing [obfs4 format](../docker/tor/bridges.example.conf).
Only Tor joins the outbound network. Crawler/Frontier/probes stay internal with
no published ports. Tor health requires authenticated bootstrap 100%, bridges
and a running obfs4 transport. A separate SOCKS5 negotiation checks the protocol;
it does not prove target onion availability. Frontier health uses an authenticated
read-only Admission RPC, without creating sessions or acquiring leases. Stock
Frontier cannot pass it. Crawler PREPARED means CLI and installed Storm version
execute; a successful crawl and persisted data require separate observations.

`up` waits at most 120 seconds for health; failures retain diagnostics and data.
Check Docker, private bridges and `status` before retrying. It requires the
cleanup2 image label and refuses simultaneous canonical fixture/Tor modes.
`down` first stops owned one-off crawler containers, then services. It never
passes `-v` or deletes data. It is safe to call after a failed startup.

## Crawl and inspect

```sh
SEED_URL='YOUR_EXPLICITLY_APPROVED_ONION_URL'
PLAN_ID=$(./onionall cli crawl plan --seed "$SEED_URL" --scope same-host --depth 2 --max-pages 20 | python3 -c 'import json,sys; print(json.load(sys.stdin)["plan_id"])')
./onionall cli crawl show "$PLAN_ID"
./onionall cli crawl approve "$PLAN_ID"
./onionall cli crawl start --plan "$PLAN_ID"
./onionall cli crawl status "$PLAN_ID"
./onionall cli pages --job "$PLAN_ID"
./onionall cli crawl errors "$PLAN_ID"
./onionall cli search-local keyword --job "$PLAN_ID"
# Replace PAGE_ID with an actual identifier returned by pages:
./onionall cli page show PAGE_ID
```

The launcher supplies default runtime/token paths for `crawl start/status` and
`research run/results`. It also supplies the runtime descriptor for `config proxy`
and `system doctor`; those commands do not receive the capability. Explicit paths
remain supported, and the launcher never inserts approval.
Inherited root options such as `cli --json research results PLAN_ID` or
`cli --archive-dir /state/archive config proxy show` retain these defaults.
The existing implementation still owns plans, explicit approval, scope, durable
reservations, deduplication, retry and robots. Seed depth is 0, children 1,
grandchildren 2; depth 3 is not fetched. Foreign-host/binary-extension links are
metadata observations. The 20-page limit caps reservations (including robots
denials), so archived HTML can be fewer. The current product graph performs one
fetch at a time: effective global 1 <= ceiling 4 and per-host 1. Four concurrent
requests to the same host are not enabled.

Start runs foreground for 180 seconds plus bounded cleanup. Pending or future
due work may remain PAUSED; resume with the same plan ID and `crawl start`.
Frontier v1 cannot establish reliable success/terminal provenance for every
unscheduled row. Status separates archive/failure/worker observations from
pending, held, scheduled-wait, unscheduled and unknown scheduler states. Worker
exit zero alone never establishes COMPLETE. H2 can report contention during
live callbacks; inspect after foreground start returns.

## Research commands

The prepared runtime's proxy can be inspected/configured without changing host
proxy/DNS settings. Start runtime first so its descriptor exists:

```sh
./onionall cli config proxy show
./onionall cli config proxy set --type socks5 --host tor --port 9050
./onionall cli system doctor
```

Use `socks-fixture` with `--fixture`; container `127.0.0.1` means that container,
not the host. Explicit native CLI deployments can pass `--runtime PATH` and
configure `127.0.0.1:9050` if their official Tor client runs there. Only SOCKS5,
gateway hostname/IPv4 and ports 1..65535 are accepted; no proxy credentials or
DIRECT fallback. `set` atomically updates host/port for the next worker and
preserves other descriptor fields. Canonical up preserves the selected endpoint.
`doctor` is a bounded SOCKS negotiation, not proof of official Tor identity,
bootstrap, onion HTTP or Frontier readiness; use canonical `status` for the
managed Tor/Frontier health checks. Raw descriptors/secrets are not printed.

New Kotlin commands reuse the same plan ID, catalog, approval and authenticated
Frontier execution. They cap research plans at depth 2 and 20 reservations:

```sh
./onionall cli research plan --url "$SEED_URL" --depth 2 --max-pages 20
# Inspect the returned scope and use its plan_id:
./onionall cli crawl show PLAN_ID
./onionall cli research run --plan PLAN_ID --approve
./onionall cli research results PLAN_ID
./onionall cli research links PLAN_ID
./onionall cli research files PLAN_ID
./onionall cli research search --query keyword --job PLAN_ID --host APPROVED_ONION_HOST
```

`--approve` is explicit approval of the stored immutable scope. Without it only
an already approved plan can run. `results` separates scheduler observations
from archive counts, lists stored source-to-target links and file candidates,
and reports unknown fetch/retry-attempt counts and durations as null. Lists are
bounded at 100 and label possible truncation. File candidates are never downloaded.
Legacy `crawl` commands and their JSON contracts remain supported.

`research search` is local URL/title/text search using the existing H2 catalog,
with SQL job/host filters applied before the result limit. It makes no provider
request and reports possible truncation. `--provider ahmia|torch` is rejected
explicitly: automated provider access is not implemented/permitted by the current
verified contract. Existing `search-provider QUERY --provider ahmia` prepares a
manual URL; selected permitted URLs can enter `crawl plan --import FILE --provider
ahmia`. A manual plan does not prove downloaded provider results or Tor acquisition.

## Controlled fixture

After building and preparing images, select the existing internal SOCKS graph:

```sh
./onionall --fixture up
./onionall --fixture status
SEED_URL='http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/a'
PLAN_ID=$(./onionall --fixture cli crawl plan --seed "$SEED_URL" --scope same-host --depth 2 --max-pages 20 | python3 -c 'import json,sys; print(json.load(sys.stdin)["plan_id"])')
./onionall --fixture cli crawl approve "$PLAN_ID"
./onionall --fixture cli crawl start --plan "$PLAN_ID"
./onionall --fixture cli crawl status "$PLAN_ID"
./onionall --fixture cli pages --job "$PLAN_ID"
./onionall --fixture cli crawl errors "$PLAN_ID"
./onionall --fixture down
```

The fixture never forwards or resolves actual destinations. Real TorProtocol and
the product graph process `/a → /b → /c` at depths 0/1/2. `/b` returns 503 once,
then retries after one minute; `/blocked` is robots-denied, `/deep` depth-denied,
foreign host scope-denied and `/dump.zip` metadata-only. A relative `/redirect`
returns 302 to the already admitted `/b`; it does not add a new admission path.
Worker duration is 120
seconds. Reuse the same plan for resume/deduplication; a new plan is a new crawl.
Retained fixture HTTP logs are cumulative. Tor is explicitly NOT_RUN_FIXTURE.

## Storage and verification boundaries

Default `.runtime/local/`, fixture `.runtime/local-fixture/`: private
`admission-token`, `runtime.json`, H2 `archive/catalog.mv.db`, HTML
`archive/objects/` and `execution/PLAN_ID/` configs/logs/ownership evidence.
Named volumes: `onionall-runtime_frontier-data`, `onionall-runtime_tor-state`;
fixture Frontier: `onionall-runtime-fixture_frontier-data`. Build/stop never
delete these. Never use stock Frontier on admission databases or erase ownership
markers. Raw runtime logs may contain credentials; keep them private.

Container assembly, controlled fixture acceptance and real Tor acceptance are
separate checks; see the engineering evidence for executed results. Docker-free
`test/admission/native_smoke.py` checks the real generated CLI/Frontier/Storm
graph with the existing fixture in a separate Linux network namespace containing
only loopback. It requires extracted Storm 3.1.0 libraries and the existing
cleanup2 patched server JAR. This is separate evidence and never substitutes for
Compose/Tor acceptance; no native production crawl launcher is introduced.

Add `--branching` to the native smoke invocation to exercise
`index.html -> category-a/category-b -> article-1/article-2/article-3` at depths
0/1/2. It verifies real HTTP 503 retry, relative/duplicate links, a 302 redirect,
depth-3/robots/scope/binary exclusion, and every HTML object's hash after an
authenticated Frontier process restart. Existing fixture modes are unchanged.

The [2026-11-11 checkpoint](engineering/astra-checkpoint.md) records a separate
approved real Tor crawl: 7 archived Ahmia HTML pages and 66 link observations,
with CLI/hash readback after Frontier restart. Its actual successful depth was 1;
future scheduling and two failed depth-2 candidates prevent a completed-crawl
claim. The retained run lives under `.runtime/sol-real-b70lba2e/`, separate from
canonical `.runtime/local/`; no downloaded HTML, bridge configuration or raw logs
belong in Git.
