<p align="center">
  <img src="./.github-assets/header.svg" alt="Onionall Brawler — Discover. Crawl. Index. Research." width="100%" />
</p>

<h1 align="center">Onionall Brawler</h1>

<p align="center"><strong>A local-first, Tor-native research platform.</strong></p>
<p align="center"><a href="README.md">English</a> · <a href="README.ru.md">Русский</a></p>
<p align="center"><a href="#quick-start">Quick start</a> · <a href="#under-the-surface">Architecture</a> · <a href="#research-workflows">Research</a> · <a href="#documentation">Documentation</a> · <a href="#roadmap">Roadmap</a></p>

## Overview

Onionall Brawler is a personal search and research system for discovering, exploring and preserving information on publicly accessible, permitted onion services. It combines a JVM crawler, durable URL admission, a local archive and tools for working with captured documents and discussions.

The long-term goal is an independent searchable corpus: less manual browsing and more time spent studying sources, connecting ideas and turning information into knowledge. The system is designed to work without AI; intelligent research tools can be added on top of the reliable acquisition and storage foundation later.

Tor v3 has no global directory of all onion services. The project measures coverage of known, permitted resources rather than claiming to enumerate the entire network. It is not a Tor Browser replacement, a general proxy, or a tool for bypassing authentication.

**Current workflow:** Discover → Select → Approve → Crawl → Archive → Explore.

## Current capabilities

| Capability | Current state |
| --- | --- |
| Discovery | Offline HTML link analysis, manual seed import and permission-scoped Ahmia candidate discovery. |
| Durable crawling | Approved immutable plans, server-side URL reservation and quota, bounded Storm execution, robots and retry handling. |
| Tor transport | Explicit SOCKS5, onion-v3 validation, remote destination resolution and fail-closed policy; no direct fallback. |
| Research archive | H2 metadata, immutable content-addressed snapshots, provenance, local search and failure observations. |
| Research sessions | Explicit candidate selection, separate child plans, bounded sequential execution and resume. |
| Forum research | Controlled post extraction, observed pagination, replies, quotes and code; generic page fallback. |
| Reading and export | Local document readback, route evidence, JSON/JSONL/Markdown/text exports and file-candidate metadata. |
| Local search | URL, title and text search, with a specialized Java/JDK release query mode. No independent full-text search index yet. |
| CLI and deployment | Picocli terminal interface, Docker-based launcher, native content renderer and operational tools written in Rust. |

The implementation is under active development. Controlled fixtures and selected real Tor research runs have demonstrated acquisition, persistence and export; complete real-Tor recovery, exhaustive terminal-outcome reporting and distributed parallel execution are not established. See [Verification and limits](#verification-and-limits).

---

<p align="center"><img src="./.github-assets/architecture.svg" alt="Architecture: CLI, crawl execution, URLFrontier, StormCrawler, Tor, Archive and Rust" width="100%" /></p>

The diagram is a simplified ownership and data-flow map, not a literal call graph.

- **CLI and Research:** expose plans, explicit approval, local queries, exports and bounded research workflows. The canonical launcher supplies runtime configuration, not approval.
- **Crawl execution:** reserves seeds before launching a worker. The generated Storm topology uses `CapabilitySpout`, `URLPartitionerBolt`, `SimpleFetcherBolt`, `JSoupParserBolt` and `StdOutIndexer`; the capability-aware status updater writes results to Frontier. Discovery reserves eligible child URLs through the durable admission contract before further processing.
- **URLFrontier:** the only authority for reservations, quota, queue, leases and scheduling. A server-owned RocksDB batch commits the reservation, quota count and queue entry atomically. Idempotent replay does not spend a second reservation; this is not exactly-once fetching.
- **Tor transport:** validates policy and uses a fixed numeric SOCKS endpoint with unresolved onion destinations. Automatic redirects and direct fallback are disabled; inaccessible robots rules deny crawler fetches. The Docker runtime isolates crawler and Frontier from outbound networking.
- **Archive and Research:** store original bytes separately from H2 metadata. Archive commits and Frontier status writes are separate durability boundaries, not a distributed transaction. Local extraction and export preserve source identity and expose unknown or incomplete evidence.
- **Rust:** handles text normalization and Markdown rendering through Java 25 FFM and a versioned C ABI. JVM code retains DOM, policy, storage and provenance ownership. Rust also implements operational runtime/recovery tooling.

### Technology stack

| Layer | Technology |
| --- | --- |
| Application | Java 25, Kotlin, Picocli, JSoup |
| Crawl engine | Apache Storm 3.1.0, StormCrawler 3.7.0 |
| Scheduling and admission | Custom URLFrontier 2.4, RocksDB, gRPC / Protobuf |
| Transport | Tor, obfs4, SOCKS5, OkHttp, crawler-commons |
| Local persistence | H2, SHA-256 content-addressed object storage |
| Native code | Rust, Java Foreign Function & Memory API (FFM) |
| Build and delivery | Maven Wrapper, Docker, Docker Compose |
| Verification | JVM tests, Rust tests, Frontier conformance, Python and shell harnesses |

The product topology currently writes to `StdOutIndexer`, not an OpenSearch index. A local web application and dedicated search index remain future work.

## Quick start

<p align="center"><img src="./.github-assets/terminal.svg" alt="Research starts here — example terminal commands for build, test and startup" width="100%" /></p>

The terminal illustration is decorative; all executable commands are provided below as ordinary copyable code blocks.

### 1. Prerequisites

- Git, Bash and standard Unix utilities.
- A working local Docker Engine or Docker Desktop with Compose and Linux containers.
- Linux or WSL2; Git Bash with Docker Desktop's Linux engine is also documented for Windows. Native Windows runtime and ARM are not fully qualified.
- A private, valid obfs4 bridge configuration for managed Tor mode.

The Docker toolchain targets `linux/amd64`. Host Java, Maven and Rust are not required for the canonical container build. An initial build needs access to the pinned images and dependencies. Commands below assume a shell in the repository root.

### 2. Build and verify

```bash
./onionall build --images
./onionall test
```

The launcher builds the JVM application, native content library and independent custom Frontier server, plus the runtime images. It uses a JDK 25 toolchain, the checksum-pinned Maven Wrapper and pinned Rust compiler. Maven and wrapper caches persist under `.runtime/`.

For later builds:

```bash
./onionall build
./onionall build --clean
```

`--clean` removes generated build outputs only, not runtime data. Use `ONIONALL_OFFLINE=1 ./onionall build` only with a complete dependency cache; image builds may still need registry access. No live Tor traffic is required for ordinary build/test work.

### 3. Configure Tor privately

Obtain bridge lines through official Tor channels. The committed [bridge template](docker/tor/bridges.example.conf) contains placeholders, not usable credentials. Create a private file containing only `Bridge obfs4 ...` lines and comments, or point the launcher to an existing one:

```bash
export ONIONALL_BRIDGES_FILE=/absolute/path/to/private-bridges.conf
```

Keep the file outside version control, restrict access (mode `600` on Linux or an appropriate Windows ACL), and never pass actual bridge lines or admission tokens as command arguments. The file is mounted read-only at runtime. See the [runtime guide](docs/usage/runtime-README.md) for detailed setup.

### 4. Start and inspect the runtime

```bash
./onionall up
./onionall status
./onionall cli --help
```

Use the launcher rather than a bare `docker compose up`. It selects the appropriate profiles in [`compose.yaml`](compose.yaml), starts infrastructure and checks readiness. `crawler` and `probe` are on-demand services. Only managed Tor joins the outbound network; application services remain internal without published ports.

`status` checks the managed runtime; an open port or successful SOCKS negotiation alone does not prove that an onion target is reachable. A configured Frontier readback is also not proof that a crawl has completed.

To stop:

```bash
./onionall down
```

The launcher stops owned crawler containers and services without deleting the archive or named volumes. Do not use `down -v` as normal cleanup.

### Controlled fixture (no external Tor)

Use a separate internal SOCKS fixture to exercise the product topology with synthetic content. Do not run it concurrently with canonical Tor mode.

```bash
./onionall --fixture up
./onionall --fixture status
./onionall --fixture cli --help
```

For the documented synthetic fixture, create a small isolated plan, then use the returned ID:

```bash
FIXTURE_SEED='http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/a'
./onionall --fixture cli --json crawl plan --seed "$FIXTURE_SEED" --scope same-host --depth 2 --max-pages 20
FIXTURE_PLAN='REPLACE_WITH_RETURNED_PLAN_ID'
./onionall --fixture cli crawl show "$FIXTURE_PLAN"
./onionall --fixture cli crawl approve "$FIXTURE_PLAN"
./onionall --fixture cli crawl start --plan "$FIXTURE_PLAN"
./onionall --fixture cli pages --job "$FIXTURE_PLAN"
./onionall --fixture down
```

This synthetic address is meaningful only within the fixture. The fixture does not forward requests externally and does not establish real Tor availability. The [runtime guide](docs/usage/runtime-README.md) explains its storage and operating boundaries.

## Research workflows

All examples use placeholders for IDs and permitted URLs. Replace them with values returned by the preceding command; inspect candidates and scope before granting approval. The canonical container launcher provides the runtime descriptor and admission capability for commands that require them.

### Bounded crawl

Create a plan for an explicitly permitted onion seed. Planning is offline and does not start a worker.

```bash
SEED_URL='YOUR_EXPLICITLY_APPROVED_ONION_URL'
./onionall cli --json crawl plan --seed "$SEED_URL" --scope same-host --depth 2 --max-pages 20
```

Set `PLAN_ID` to the returned `plan_id`. Inspect the immutable plan before approving it:

```bash
PLAN_ID='REPLACE_WITH_RETURNED_PLAN_ID'
./onionall cli crawl show "$PLAN_ID"
./onionall cli crawl approve "$PLAN_ID"
./onionall cli crawl start --plan "$PLAN_ID"
./onionall cli crawl status "$PLAN_ID"
```

Read the resulting local evidence:

```bash
./onionall cli pages --job "$PLAN_ID"
./onionall cli crawl errors "$PLAN_ID" --limit 20
./onionall cli search-local keyword --job "$PLAN_ID"
# Replace PAGE_ID with an identifier returned by pages.
./onionall cli page show PAGE_ID
```

The canonical foreground run is bounded (default 180 seconds). Seed depth is zero; depth 2 permits children and grandchildren. The page cap counts unique reservations, including seeds and robots-denied URLs, rather than only successful documents. Current execution fetches sequentially, with effective concurrency one.

A bounded run can leave pending or future-due work. `PAUSED` / `INCOMPLETE` is a valid outcome with acquired data. Resume using the same approved plan after its next due date and confirmed worker stop; do not create a fresh plan merely to reset quota. Frontier remains the scheduling authority.

### Discover and select sources

Use the configured, authorized Ahmia discovery operation to obtain candidate links, not to automatically crawl their destinations. Operator authorization and source policy must be respected. Manual imports are available when external provider access is not appropriate.

```bash
./onionall cli research discover --provider ahmia --query 'Kotlin multiplatform' --limit 20
# Alternatively, import explicitly permitted seeds:
./onionall cli research import --seed "$SEED_URL" --label 'Documentation research'
```

Choose one returned session ID, inspect candidates and select only the desired sources. The following example uses two selected candidates:

```bash
SESSION_ID='REPLACE_WITH_RETURNED_SESSION_ID'
./onionall cli research candidates "$SESSION_ID"
./onionall cli research select "$SESSION_ID" --ids CANDIDATE_ID_1,CANDIDATE_ID_2
./onionall cli research plan --session "$SESSION_ID" --depth 2 --pages-per-seed 5 --global-pages 10
./onionall cli research approve "$SESSION_ID"
./onionall cli research run --session "$SESSION_ID" --total-seconds 900 --slice-seconds 90 --request-timeout-ms 30000
```

Each selected seed owns a separate immutable same-origin plan. Up to 20 seeds, 1–20 reservations per seed, 100 global reservations and navigation depth 0–3 are supported in the session workflow. The sum of child allocations cannot exceed the global cap. Current execution is sequential; a coroutine does not authorize a second active H2 worker. Use the same session and explicit `--resume` to resume within the existing budget.

```bash
./onionall cli research status "$SESSION_ID"
./onionall cli research pages "$SESSION_ID"
./onionall cli research links "$SESSION_ID"
./onionall cli research files "$SESSION_ID"
```

`research files` reports observed file candidates. Names, extensions and HTML type hints do not prove actual MIME, length or availability. Binary downloads and automatic extraction are not implemented.

### Study a forum thread

Thread acquisition has its own explicitly approved, same-thread pagination budget. Inspect the returned plan before approval. Only use a permitted thread URL.

```bash
./onionall cli research thread plan APPROVED_THREAD_URL --max-pages 5
./onionall cli research approve THREAD_SESSION
./onionall cli research thread crawl THREAD_SESSION --total-seconds 600 --slice-seconds 90
./onionall cli research thread show THREAD_SESSION
```

Controlled phpBB-like and schema.org post layouts are supported. Unknown layouts fall back to readable page text, not invented posts. Observed pagination does not prove complete thread coverage; unknown authors, dates or reply relationships stay unknown. A separate thread plan consumes its own approved allocation.

### Search and read locally

```bash
./onionall cli --json research search --query 'Java 25 virtual threads documentation' --job JOB_ID
./onionall cli --json research document PAGE_ID --snapshot SNAPSHOT_ID --max-chars 16000
./onionall cli --json research route --job JOB_ID --from SOURCE_PAGE_ID --to TARGET_PAGE_ID --max-hops 4
```

Search reads the local H2 archive, not a remote search provider. Ordinary queries use literal matching; explicit Java/JDK release queries can use release evidence in titles and URL paths. `document` validates the stored blob and cited current snapshot. `route` finds a supported path within a bounded loaded graph; it does not perform a new network traversal. Results expose limits and possible truncation.

### Export research

```bash
./onionall cli research export "$SESSION_ID" --format markdown --output /state/new-research-export
```

Use a new output directory for each format (`markdown`, `text`, `json`, `jsonl`). `/state` is the retained runtime bind mount. Research export is bounded to 8 MiB, preserves provenance and refuses overwrite. Markdown is suitable for reading or manual Obsidian import; automatic vault synchronization is not implemented.

A separate archive API supports manual HTML and explicit UTF-8 text/Markdown documents. For example, import a permitted saved HTML file already available inside `/state` into an approved plan:

```bash
./onionall cli archive import /state/saved.html --plan "$PLAN_ID" --url "$SEED_URL"
./onionall cli archive export --job "$PLAN_ID" --output /state/summary.json
```

Manual import is recorded as `MANUAL_IMPORT`, with unknown fetch time, not a successful crawler request. The archive format and evidence contract are described in [Archive & Research Export](docs/archive/README.md).

### Offline HTML analysis and batch validation

The packaged JVM CLI can inspect and classify saved HTML without making requests or writing to Frontier. For native use, select JDK 25 and the compatible Maven/Rust build tools described below; use an existing local file and an explicit base URL:

```bash
./scripts/cli/build-cli.sh
target/onionall/bin/onionall inspect ./saved.html --json
target/onionall/bin/onionall discover ./saved.html --base-url "$SEED_URL" --json
```

`inspect` and `discover` read at most 4 MiB. Discovery processes up to 1,000 anchors and distinguishes eligibility from actual admission. The installed CLI also provides `fetch` for a single bounded approved HTML request, not a recursive robots-aware crawl. Check `--help` for its transport configuration.

For a prepared research-intent manifest in `/state`:

```bash
./onionall cli --json research batch validate /state/research-intents.json
```

The validator accepts up to 200 objectives / 256 KiB and checks schema and budget constraints. Validation grants no approval and starts no acquisition. Batch execution and an MCP adapter are future work.

## Development and operation

### Native / IDE builds

The preferred development path remains the Docker toolchain. For an explicit host build, use JDK 25, a compatible Rust compiler (1.93+ with platform linker) and the Maven Wrapper. The root POM is not a Maven aggregator; import `crawler/pom.xml` and `frontier-server/pom.xml` independently in the IDE.

```bash
./mvnw -B -f crawler/pom.xml verify
```

The Frontier build requires the pinned upstream service artifact and prepared local dependencies; follow [Frontier Server](frontier-server/README.md). Its bytecode target remains release 11. The packaged JVM CLI includes the native library alongside the application; direct JVM launches require `--enable-native-access=ALL-UNNAMED` and an explicit absolute library path via `ONIONALL_CONTENT_LIBRARY` or `-Donionall.content.library=...`. Missing/incompatible native code fails diagnostically. See [Build & Verification](docs/engineering/build-verification-README.md) and [Native](docs/engineering/native-README.md).

### Storage and maintenance

| Location | Purpose |
| --- | --- |
| `.runtime/local/` | Product descriptor, private capability, H2 catalog, content objects and worker execution state. |
| `.runtime/local-fixture/` | Separate controlled fixture state. |
| `onionall-runtime_frontier-data` | Retained product RocksDB volume. |
| `onionall-runtime_tor-state` | Retained Tor client identity/state volume. |
| `.runtime/maven-linux-repository/`, `.runtime/toolchain-home/` | Reusable build caches. |
| `.runtime/frontier-input/`, `.runtime/frontier-maven-repository/` | Pinned Frontier build inputs / prepared repository. |

Never remove `.runtime/` wholesale, erase worker ownership markers to force restart, or open an admission-aware RocksDB database with stock Frontier. Backup a stopped archive together with its objects and preserve compatible Frontier state. Test evidence, raw logs and secrets stay private; normal build/down does not erase retained data. Follow [runtime ownership rules](.runtime/AGENTS.md).

### Diagnostics

| Symptom | First action |
| --- | --- |
| Docker unavailable | Check `docker info`, the local Docker socket/context and Linux engine. |
| Missing images or dependencies | Run `./onionall build --images`; offline mode needs a populated cache. |
| Tor not ready | Check private bridge configuration and `./onionall status`; do not disable isolation or switch to DIRECT. |
| SOCKS endpoint mismatch | Inspect `./onionall cli config proxy show`; `system doctor` checks SOCKS negotiation, not real onion HTTP. |
| Busy H2 catalog | Wait for the owned worker to stop, then repeat the local inspection. Do not start competing writers. |
| Unknown or live worker ownership | Keep the marker and investigate ownership. Exit zero is not sufficient cleanup evidence. |
| Missing native library | Rebuild the package with its managed Rust library; verify native-access and the configured path for direct JVM use. |

Recovery/supervision commands are bounded local transport-test tooling, not an independent production watchdog. See [Tor & Recovery](docs/engineering/tor-recovery-README.md) before using them.

## Verification and limits

Documented controlled runs cover real generated Storm/Frontier pipelines, robots, URL deduplication, quotas, retry, archive/export consistency, persistent state and restart. The latest supplied engineering records also describe selected real Tor acquisition, including seven archived Ahmia HTML pages in a bounded incomplete run. These observations establish specific paths, not universal service availability.

Important boundaries:

- Durable reservation is idempotent; fetching remains at-least-once. Worker exit, archived content and `UNSCHEDULED` do not establish terminal crawl completion.
- Tor recovery is not consistently qualified. Bootstrap and a successful canary do not establish future onion connectivity or system-wide absence of DNS leaks.
- Actual worker crash containment prevents conflicting restarts in observed tests, but whole-tree cleanup has not been fully established. Archive-write-before-ACK failure handling also remains an open contract.
- H2 and archive-wide worker ownership constrain concurrency. Process/container recreation is not power-loss durability evidence.
- Capability-authenticated internal RPC is not a general Internet-facing authorization/TLS deployment. Remote content remains untrusted evidence; neither Markdown nor a local archive makes external instructions safe to execute.

The test entry point is `./onionall test`; deeper gates and their scope are documented in [Build & Verification](docs/engineering/build-verification-README.md) and [Security](docs/engineering/security-README.md). No production-readiness or comprehensive security certification is implied.

## Roadmap

The following are intended directions, not currently shipped guarantees or scheduled releases.

| Direction | Future work |
| --- | --- |
| Independent discovery | Long-lived resource registry, source relationships, availability history, controlled background discovery and revisit policies. |
| Search engine | Dedicated full-text index (OpenSearch is a candidate), ranking, filters, snippets, query history and source metadata. |
| Local web workspace | Localhost application/API, search and archive UI, crawler controls, dashboards and an inert Safe Reader with optional Tor Browser handoff. Ktor/Koin were proposed, not committed runtime dependencies. |
| File registry and storage | Explicitly approved file downloads in a separate bounded/quarantine lifecycle, retention policy, reference-safe cleanup and possible WARC support. |
| Reliability and scale | Authoritative terminal outcomes, archive-fault handling, recovery qualification, safe multi-origin concurrency, observability and controlled continuous crawling. |
| Knowledge integration | Obsidian-oriented export/synchronization, linked notes, resource graphs and reusable research collections. |
| Intelligent research | Optional semantic retrieval, classification, clustering, summarization, knowledge graphs, RAG and research agents over approved archived data. |

The order is intentional: reliable discovery, acquisition, storage and search first; a richer interface and AI-assisted research afterwards. No automatic execution of retrieved code, unrestricted crawling or automatic binary download is part of the current product contract.

## Documentation

| Document | Responsibility |
| --- | --- |
| [Runtime](docs/usage/runtime-README.md) | Build, deployment, Tor setup, health and safe maintenance. |
| [CLI](docs/usage/cli-README.md) | Commands, research sessions, search, forums and export. |
| [Architecture decisions](docs/adr/README.md) | Architectural decisions and their consequences. |
| [Archive formats](docs/archive/README.md) | Research bundles, source evidence and export structure. |
| [Archive engineering](docs/engineering/archive-README.md) | H2, object storage, transaction and ownership boundaries. |
| [Frontier](docs/engineering/frontier-README.md) | Durable admission, RocksDB, quota and scheduling. |
| [Crawl execution](docs/engineering/crawl-execution-README.md) | Topology, worker lifecycle and job state. |
| [Research](docs/engineering/research-README.md) | Discovery, sessions, document extraction and evaluation. |
| [Tor & Recovery](docs/engineering/tor-recovery-README.md) | Transport policy, failure handling and qualification. |
| [Security](docs/engineering/security-README.md) | Capability RPC, trust boundaries and open gates. |
| [Native](docs/engineering/native-README.md) | Rust engine, ABI/FFM and operational tooling. |
| [Build & Verification](docs/engineering/build-verification-README.md) | Toolchains, packaging, tests and evidence. |
| [Scripts](scripts/README.md) · [Frontier Server](frontier-server/README.md) | Component-specific entry points and build contracts. |

## Directory-specific instructions

Before modifying documentation, read [docs/AGENTS.md](docs/AGENTS.md). Before creating, modifying or deleting runtime artifacts, explicitly read [.runtime/AGENTS.md](.runtime/AGENTS.md). Runtime cleanup must follow the ownership and retention policy. For the README cover and illustrations, see [asset customization](GitHub-Assets/README.md).
