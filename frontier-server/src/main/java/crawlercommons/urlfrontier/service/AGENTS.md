# Frontier RPC and backend boundary

Inherited repository and ancestor AGENTS.md constraints remain in force.

## MODULE PURPOSE

Server lifecycle, shared RPC orchestration and upstream URLFrontier queue contracts.
Backend implementations own storage, Admission decisions and lease reservations.

## RESPONSIBILITIES

- `URLFrontierServer` parses configuration, constructs the protected RocksDB
  implementation, registers guarded services and owns gRPC/metrics/backend cleanup.
- `AbstractFrontierService` owns read/write pools, common queue policy, finite
  request traversal, pending-work accounting, registry queries and public RPC hooks.
- `SynchronizedStreamObserver` serializes response events, captures caller Context,
  budgets queue tokens and suppresses further events after termination or delivery
  failure. It owns no backend mutation or resource cleanup.
- `QueueInterface` preserves the upstream queue policy/counter surface. Concrete
  queues own synchronization, counter invariants and leases.
- `QueueWithinCrawl` preserves upstream identity, comparison and persisted key
  encoding. Treat keys as stable after registry insertion; do not mutate identities
  through legacy setters while they serve as map keys. Preserve public compatibility.

## IMPLEMENTED ARCHITECTURE

URLFrontierServer wraps RocksDBService and Admission command with AdmissionRpc.guard.
Admission/Command, PutURLs and GetURLs require x-onionall-admission-token. Explicit
legacy reads are allowed; admin/unknown methods are denied even with capability.
Memory and cluster are upstream alternatives, not equivalent protected backends.

The server monitor serializes initialization/resource publication with stop. Only
one start invocation owns lifecycle cleanup; rejecting another start must not stop
that owner. Complete cleanup allows restart; retained resources block a new start
until cleanup is retried. Do not hold the monitor during normal awaitTermination.
Stop drains incoming RPC before closing backend/executors/native storage. A slow
constructor/configuration read can delay stop; there is no native-open cancellation
or new initialization timeout contract.

## DATA FLOW

gRPC -> allowlist/capability -> shared RPC orchestration -> owning backend ->
serialized response. Admission quota, persistence and lease ownership stay in the
backend. The common service never retries a potentially committed write.

Named and multi-queue GetURLs use the same eligibility/worker path. Normalize an
explicit crawl ID; absent crawl means all crawls, while a named queue requires a
crawl. Snapshot entries bound traversal despite registry changes; preserve queue
rotation and global response token limits. Recheck membership and queue policy
before executing queued work, releasing monitors before backend calls/callbacks.
Nested reads from this service's own worker run inline to avoid waiting on the
same saturated pool; remove the per-thread dispatch marker in finally.

PutURLs closes input admission on completion/error. Ignore later input and skip
queued mutations after failure/cancellation; an operation already executing may
finish. Pending counts must decrement on worker failure/rejection; closing pools
may discard tasks, so waiters must also check shutdown and caller cancellation.
Waiting uses completion notifications with a shutdown/cancellation recheck, not
an unbounded sleep loop. Keep observer calls outside pending-work monitors.

## DEPENDENCIES

gRPC/protobuf and generated Frontier stubs, backend queue implementations,
Prometheus/logging and the RocksDB candidate bootstrap. Preserve Java 11 and both
pinned-baseline build workflows. No new framework or independent scheduler is needed.

## INVARIANTS

- Preserve the public backend hooks, queue identities and protobuf descriptors.
  Do not remove apparently unused upstream public methods solely from IDE hints.
- All crawl IDs require capability for lease/status mutation. Preserve fail-closed
  allowlists, constant-time token comparison and bounded protobuf/JSON requests.
  GetURLs mutates leases; it is not an anonymous read.
- Zero scheduling bounds retain existing defaults; reject negative RPC bounds.
  Zero crawl limit remains unlimited, queue delay -1 inherits a nonnegative default.
- Queue-list pagination filters crawl/activity before applying offset and exact
  size. URL listing uses weakly consistent queue/cursor snapshots, with global
  offset/size and transport outside the registry monitor. Cursor native resource
  ownership remains with the backend; common code must not leave abandoned JNI state.
- Sum active counters using the protobuf's long range. In-process totals exceeding
  its int field fail explicitly instead of overflowing into a false negative value.
- Operation catches must not reinterpret observer delivery exceptions as backend
  failures or attempt another terminal response. A failed data callback stops the
  synchronized wrapper; delivery remains potentially ambiguous.
- Backend/observer callbacks must return cooperatively. Cancellation/deadline checks
  do not promise termination through an arbitrary blocked callback. Rechecking
  queued policy is not an atomic admin/dequeue transaction; durable backend locking
  and reservation guarantees remain necessary.
- Close rejects new work and drains pools before subclass resource cleanup. If
  workers cannot terminate, report failure and preserve owned storage for retry.
  Never invoke the legacy directory-cleaning helper on user/runtime data.

## CHANGE GUIDELINES

Exercise named/default/all-crawl dispatch, finite membership snapshots, queued
policy changes, reentrant callbacks, cancellation/deadlines, late stream input,
worker errors/rejection and undrained shutdown. Test filtered pagination, overflow,
terminal delivery and server repeated-start/start-stop races. Use disposable stores
and loopback RPC; never alter runtime data or enable an alternative backend in the
protected deployment. Register regressions in build.sh and FrontierBuild, verify
both paths and JAR reproducibility. Test authorization with unchanged persisted
scheduling, leases and quota after rejected calls and reopen.

## RELATED MODULES

[Durable backend](rocksdb/AGENTS.md);
[Paired clients](../../../../../../../src/main/java/org/apache/stormcrawler/urlfrontier/AGENTS.md);
[RPC conformance](../../../../../test/AGENTS.md).

## KNOWN LIMITATIONS

Shared token does not distinguish operator/worker. Read RPCs are not confidential;
authentication is checked at stream creation, not per-message revocation.
forPort/plaintext require deployment isolation. Local lifecycle/conformance tests
establish no live Tor or cross-node consensus guarantee. Package cycles include
backend inheritance and server wiring; analyzer size/coupling heuristics require
semantic review rather than mechanical class splitting.
