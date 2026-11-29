# ADR 0008 - Research runtime owner

Date: 2026-11-28. Status: **PROPOSED**. Implementation: **NOT STARTED**.
Decision required for execution-pack package 04 and its dependent lifecycle work.
This proposal is not approval, test evidence, or permission to change persistence
or recovery contracts. Package 03 runtime fixtures remain a prerequisite.

## Problem and existing boundaries

[ResearchWorkflow.run](../../src/main/kotlin/dev/onionall/brawler/research/ResearchWorkflow.kt)
is synchronous, takes the archive-wide research-run lock and launches bounded
child slices. [ArchiveCommands.sessions](../../src/main/java/dev/onionall/brawler/cli/ArchiveCommands.java)
opens ArchiveStore per operation. A detached CLI alone does not provide another
CLI with safe status/cancel access while a worker owns H2.

[ArchiveContext](../../src/main/java/dev/onionall/brawler/archive/internal/ArchiveContext.java)
uses AUTO_SERVER=FALSE and serializes transactions through catalog_guard.
[ArchiveParseFilter.configure/filter](../../src/main/java/dev/onionall/brawler/archive/ArchiveParseFilter.java)
and [ArchiveStatusUpdaterBolt.recordOutcome](../../src/main/java/dev/onionall/brawler/archive/ArchiveStatusUpdaterBolt.java)
open H2 inside the Storm child. A permanently connected owner JVM therefore
requires worker persistence adapters; moving only orchestration is insufficient.

[WorkerOwnership.read/stopped/claim](../../src/main/java/dev/onionall/brawler/admission/WorkerOwnership.java)
and [WorkerProcessIdentity.scope](../../src/main/kotlin/dev/onionall/brawler/admission/WorkerProcessIdentity.kt)
bind cleanup proof to path, run, PID/start identity, boot and PID namespace.
A new container cannot silently adopt an old marker, even one marked STOPPED.
[ADR 0007](0007-worker-crash-ownership-review.md) remains authoritative for
existing process guards; [ADR 0005](0005-job-state-and-completion.md) retains
UNKNOWN when terminal outcome provenance is unavailable.

## Proposed decision

One long-lived Kotlin owner JVM per archive owns H2 and application run admission.
It coordinates at most one active crawl per archive through the existing
[CrawlService](../../src/main/java/dev/onionall/brawler/crawl/CrawlService.java),
[CrawlExecution](../../src/main/java/dev/onionall/brawler/admission/CrawlExecution.java)
and [WorkerLauncher](../../src/main/java/dev/onionall/brawler/admission/WorkerLauncher.java).
Wrapper and Storm child remain separate processes in that owner's container/PID
namespace. No in-process Storm rewrite or new URL scheduler is proposed.

The owner has a bounded local IPC control interface: submit/status/wait/cancel/result.
The initial Linux route is a loopback-only listener inside the owner container;
short CLI clients enter through compose exec and never open H2. No port is
published. Reuse the existing capability file, with strict archive/session/job
binding, request limits and deadlines. No anonymous, direct-H2 or network fallback.
Do not expose arbitrary paths, SQL, commands or runtime configuration through IPC.
The shared capability still provides no tenant or operator/worker role isolation.

Java supplies narrow forwarding interfaces where required by Kotlin-before-Java
compilation. Preserve public entrypoints and reflection constructors. Existing
standalone behavior remains separate from the service-owned deployment.

### Durable intent and transitions

Use the existing research session UUID and immutable approved child-plan IDs.
Add a versioned, bounded execution block to its existing JSON document: run ID,
idempotency key and normalized payload digest, immutable scope/budget/plan revision,
owner epoch, execution state and cancellation request. Bound retained run history;
reject overflow instead of forgetting accepted work. Queue order must be durable.

[ResearchCatalog.create/update/mutate](../../src/main/kotlin/dev/onionall/brawler/research/ResearchCatalog.kt)
provides CAS, catalog_guard and commit-outcome handling. Persist acceptance before
ACK. The same session/key/payload returns the same run ID after lost ACK; a different
payload conflicts. Unknown commit outcome triggers readback, never invented success
or a new logical submission. Accepted work survives owner restart independently
of whether execution is currently permitted. MAX_SESSIONS=100 and the existing
4 MiB document limit remain unchanged; this increment does not qualify C200.

```mermaid
stateDiagram-v2
    [*] --> ACCEPTED: durable CAS commit
    ACCEPTED --> QUEUED
    QUEUED --> RUNNING: approval and ownership guards
    QUEUED --> CANCELLED: no worker was launched
    RUNNING --> PAUSED: bounded slice or deadline
    RUNNING --> PARTIAL: verified incomplete evidence
    RUNNING --> FAILED: observed execution failure
    RUNNING --> CANCEL_REQUESTED: durable cancellation request
    CANCEL_REQUESTED --> CANCELLED: owned work stopped and cleanup proved
    CANCEL_REQUESTED --> BLOCKED: cleanup or ownership unknown
    RUNNING --> BLOCKED: recovery proof unavailable
    PAUSED --> QUEUED: explicit compatible resume
```

These are execution states; retain existing session/result projections and their
observation basis. They are not Frontier URL states. COMPLETE/COMPLETED requires
independent terminal evidence under ADR 0005; exit zero, empty queues or archived
pages cannot prove it. A stopped attempt can still have incomplete research results.

### Worker persistence and authority

The owner supplies bounded approved-job read and archive commit adapters for
ArchiveParseFilter, and failure-observation commit for ArchiveStatusUpdaterBolt.
Workers never open the service-owned H2. Existing ArchiveStore transactions,
content policy, content hashes, snapshot/edge replay and commit-before-ACK ordering
remain the persistence implementation. Do not duplicate them in the IPC handler.

At the persistence boundary, validate active run/epoch/job and mutate under the
same owner serialization/transaction boundary. A pre-request epoch check is not
sufficient. Reject stale worker commits without replacing current observations;
retry after a lost response must preserve existing snapshot idempotency. Control
and worker callbacks must not deadlock behind the thread waiting for worker exit.

Frontier remains the sole authority for admission, reservations, quota, URL
scheduling, leases and retries. Preserve all capability checks, approval, scope,
Tor-only transport and startup/worker locks. Application queue capacity is not URL
quota. Service restart is not permission to re-admit or overlap an unknown child.

Cancellation persists intent, prevents further owned slices, then interrupts only
tracked execution through existing identity-protected cleanup. It does not refund
quota, delete reservations, forge terminal URL status or add a Frontier cancel RPC.
Outstanding leases expire under Frontier rules; expose pending settlement/readback
separately. Unknown cleanup stays BLOCKED, even after a cancellation request.

## Recovery, compatibility and rollback

Keep ownership metadata; do not delete, rewrite scope or adopt foreign PIDs to
resume. A restart in a new PID namespace is explicitly BLOCKED for dispatch until
a separately approved stopped-proof contract exists. A released lock, missing
parent or container exit alone is insufficient proof. Status may report retained
observations, but must distinguish them from current liveness. Ownership markers
are not OS process containment; process-crash tests do not prove power-loss safety.

No SQL/protobuf migration is proposed. Additive research JSON still changes the
execution contract and needs review. New service-aware entrypoints must fail closed
when the required owner/protocol is unavailable, never fall back to standalone.
Already released binaries cannot be made to honor a new JSON field retroactively:
H2 contention protects a live owner, not a stopped service with accepted work.
Do not claim arbitrary old-binary write compatibility. Pin compatible deployment
artifacts; deny legacy write operation while accepted/in-flight/unknown work exists.
If enforced rejection by old binaries is required, stop for a separate persistent
compatibility-fence design; do not silently change the catalog version.

Rollback requires no accepted/in-flight work, proved worker cleanup, retained
intent/evidence and clean closure of owner H2. Reverting code is not a rollback
procedure while those conditions are unproved. Preserve archive data, markers,
capabilities, volumes and Frontier state; never clear them to enable rollback.

## Executable increments and gates after approval

| Slice | Implementation boundary | Required executable evidence |
| --- | --- | --- |
| A | Kotlin intent/CAS/control owner with fake execution; no Storm adapter yet | Real H2, two independently submitted sessions, separate client JVM exits while work continues; same-key replay after persisted accept before ACK; conflicting payload, stale revision, unauthorized/oversized requests rejected; restart recovers accepted IDs; queued cancel prevents launch. |
| B | Worker read/commit adapters and transactional run fencing | Owner is sole H2 writer; fake worker cannot open/write catalog; valid commit/readback, lost-response replay, stale epoch/job, commit fault and cancellation races; unchanged snapshots/quota and preserved partial evidence; callbacks/status stay responsive while worker wait blocks. |
| C | Permanent owner container and existing generated Storm/SOCKS fixture | Two sessions share one H2 safely with sequential active execution; submitter exits, second CLI reads status/results and cancels; actual worker callbacks commit through owner; exact worker cleanup and lease-expiry/readback evidence; package 03 network/auth/data-retention gates. |
| D | Controlled crash/recovery | Kill exact owned service/worker before admission, after accept before ACK, during fetch, after archive commit before response, before final state; no duplicate committed result/lost accepted intent/foreign signal/false completion; same-namespace recovery characterized; new namespace and UNKNOWN fail closed with retained evidence. |

A/B can use local JVM processes and disposable real H2 without Docker. They do not
prove container isolation. C/D require the Linux runtime, real generated Storm
process tree and local SOCKS fixture. Existing ResearchCatalogTest,
ResearchCatalogHardeningTest, ResearchWorkflowConcurrencyTest, WorkerOwnershipTest
and Frontier conformance remain regression gates, not substitutes for service E2E.

Stop the affected slice for schema/protobuf changes, replacement of existing
ownership/recovery authority, unsafe legacy downgrade, missing transactional epoch
fencing, unproved cleanup or required immediate lease cancellation. Never weaken
those gates to claim package 04 or C200 completion.
