# RocksDB admission and recovery

Inherited repository and ancestor AGENTS.md constraints remain in force.

## MODULE PURPOSE

Authoritative durable Frontier scheduling and authenticated Admission. Preserve one
native database owner and one scheduling/transaction consistency boundary.

## RESPONSIBILITIES

- `RocksDBService` coordinates Admission, committed queue transitions, leases,
  upstream RPC integration and shutdown under `admissionLock`.
- `FrontierStorage` exclusively owns DB, named CF handles, statistics and filter.
  It cleans partial initialization, aggregates cleanup failures and permits retry
  while native ownership remains. Other components borrow resources.
- `AdmissionLedger` owns canonical onion policy, immutable session approval,
  reservation/quota validation and the sync-WAL transaction. Persisted JSON is
  validated without changing v1 encoding. Dirty live projections require repair.
- `AdmissionState` validates bounded reservation sets, identities, ordinals and
  lineage; produces read-only pagination/counts and scheduler observations.
- `AdmissionRpc` owns JSON/protobuf bounds and capability authorization. Command
  classification is separate from observer delivery; transport exceptions must
  not trigger another terminal event. Apply its guard when registering services.
- `QueueMetadata` owns synchronized counters, queue timing, crawl limits, lease
  identities and a per-queue in-flight dispatch marker. It does not write storage.
- `QueueRecovery` reconstructs counters from both authoritative URL/scheduling CFs,
  checks reverse pointers/payloads and publishes only a fully validated scan.
  Single-queue repair preserves existing leases and queue policy.
- `UrlIndex` owns legacy key encoding, integrity readback, bounded due pages,
  Java cursors and atomic range deletion. Native iterators close inside reads;
  it does not commit Admission or own lease reservations.
- `ShardedRocksDBService` delegates local storage to one RocksDBService and owns
  the alternative cluster lifecycle. It is outside authenticated Admission runtime.

## DATA FLOW

Validate immutable session and its complete bounded reservation set -> validate
seed/parent/depth/origin/quota -> stage URL pointer and scheduling row -> commit
reservation, quota and enqueue in one sync-WAL WriteBatch -> publish counters.
Replay never enqueues or spends quota again. Postcommit publication failure repairs
only disposable counters; it must never compensate by undoing durable admission.
A failed repair remains dirty and blocks subsequent commands/lease issuance until
repair succeeds. Startup validates ledger keys, sessions, reservation sets and
membership of existing scheduling/index rows before publishing the service.

## DEPENDENCIES

RocksDB JNI, upstream Frontier queue/API abstractions, gRPC/protobuf and Gson.
H2/catalog observations never decide scheduling or mutate leases. The memory
backend is a behavioral reference, not a shared persistence implementation.
Cluster forwarding is not a capability or Admission security boundary.

## INVARIANTS

- CF names remain `default`, `queues`, `queueInfos`, `onionallAdmissionV1`.
  Preserve UTF-8 escaped crawl/queue keys, minimum-width ten-digit epoch encoding,
  URL pointer bytes, protobuf payloads and length-prefixed v1 Admission keys/JSON.
  Reject ambiguous queue identities and malformed/cross-queue pointers; never
  rewrite or silently repair authoritative rows. Canonical stored Unicode URLs
  may expand beyond the raw command limit; preserve that compatibility.
- `default` maps URL identities to scheduling keys, or an empty completed marker.
  Nonempty pointers and scheduling rows must agree in both directions and with
  URLInfo identity. In admitted crawls, existing rows require matching reservation
  and immutable origin. A reservation with no pointer remains observable UNKNOWN.
- `queueInfos` is an eight-byte counter checkpoint, never authority. Startup scans
  always validate persisted rows regardless of the legacy scan boolean. Failed
  scans do not publish a partial queue registry; repeated scans do not add counts.
- Lock order: `admissionLock` -> queue registry -> queue monitor. Validate counter
  transitions before storage commit and publish afterward under the same monitor.
  Counters stay nonnegative with overflow checks; zero crawl limit is unlimited.
- Reserve bounded delivery batches before callbacks, close native iterators and
  release storage/queue locks before acquiring observer monitors or invoking
  transport. Recheck queue identity and exact live lease ownership before delivery.
  Leases expire at `until <= now`; elapsed delivery time uses a monotonic clock.
  The dispatch marker prevents reentrant/concurrent queue cadence bypass.
- Release only unattempted/suppressed reservations with their exact owner token.
  A throwing delivery is ambiguous: retain that row's lease for at-least-once
  retry. An older rollback must not release a replacement with the same deadline.
- Status/stats/list/delete overrides separate operation failures from external
  observer calls. Listing uses weakly consistent queue/cursor snapshots, with
  global start/size pagination; it promises no snapshot across concurrent writes.
  Preserve capability-required mutations/dequeue, explicit read allowlist and
  administrative denial. No new unauthenticated RPC or transport bypass.
- Shutdown rejects new work, drains inherited workers before touching native
  resources, then checkpoints and closes under admissionLock. Failed worker drain
  must leave native resources open. WAL/cleanup errors propagate; repeated close
  must not access already released handles. Sharded shutdown drains outer workers
  before closing the delegate. Never purge, reset or implicitly migrate user data.

## CHANGE GUIDELINES

Preserve Java 11, protobuf/upstream APIs, immutable approval and canonical scope.
Use disposable stores for crash-before/after-WAL, publication repair, quota/replay,
corrupt keys/payloads/ledger membership, repeated recovery, adjacent deletion,
lease expiry/ownership/cancellation, concurrent dispatch and native cleanup tests.
Keep RPC terminal/authorization/protobuf-envelope and Unicode completion guards.
Register new regressions in both build.sh and FrontierBuild; run both supported
build paths and compare JAR bytes. Never bypass copy-only migration restrictions,
strip the Admission CF or alter user runtime data to make verification pass.

## RELATED MODULES

[Compatibility and rollback](../../../../../../../README.md);
[Durability drivers](../../../../../../test/AGENTS.md);
[Application projections](../../../../../../../../src/main/java/dev/onionall/brawler/admission/AGENTS.md).

## KNOWN LIMITATIONS

UNSCHEDULED proves no fetch success, terminal reason or archive persistence.
At-least-once delivery is not exactly-once processing or a distributed fencing
protocol. Sharded getURLStatus/listURLs/urlIterator remain explicitly unsupported:
there is no defined cross-shard observation/pagination contract to implement their
TODOs safely. Do not enable this alternative backend in the protected runtime.
Local native/loopback verification does not establish distributed recovery or
live Tor behavior. Complexity/coupling heuristics require semantic review, not
mechanical class splitting or new consistency owners.
