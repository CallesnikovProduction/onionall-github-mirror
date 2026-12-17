# Qualification boundary R1 · 70d63fe · internal, reversible

Authority: owner's brief §§3, 5, 7, 14–19 and ten external original specifications.
This records the decisions used to run acceptance, not a replacement specification.
Document labels including Proposed, maturity, exceptions and stricter wording stand.
No owner permission to change deployment, rewrite old tests, mutate old data,
activate unqualified modes, or contact a remote target is assumed.

## Compatibility separation

1. Preserve the existing URLFrontier 2.4 interface, v1 Admission/Command
   (protobuf BytesValue with bounded JSON), Java/Kotlin entrypoints and public
   observations on their compatible boundary. This is not a proof of current
   protected authority. No v1 read or legacy mutation may access protected state
   for which it cannot authenticate, authorize, validate revision and fence a
   stale operation. No identity or credentials in logs. The old standalone fixture
   uses a separate disposable store and has no execution adapter.
2. Use an additive protected capability negotiation on the trusted server/client
   boundary (FRT-API-001/002/003/006, ADM-RPC-001/002). Versioned protected
   extension, separate from and never silently inferred from v1. Require an
   authenticated, scoped, positively matched response before exposing state or
   mutating anything. Distinguish UNSUPPORTED, INVALID, DENIED, UNAVAILABLE,
   exhausted, NOT_FOUND, precondition failure and corruption semantically. These
   labels denote observations, not new mandatory spellings. A successful health
   probe is not a grant. A stock or v1-only peer must block protected execution
   before launch, never retry anonymously or silently downgrade. Unknown or stale
   responses never confer authority. No automatic migration of existing stores.
3. In production the protected composition root must enforce this split at
   startup and on each operation. The current URLFrontierServer.java:301–314
   installs the same legacy guard as the fixture. Current read permissions
   and update checks alone are insufficient. Where unisolated, reject or
   disable the unsupported path, never change policy based on test inputs.
   This is an implementation gap, not a grant of compatibility.
4. v1 regression fences, not protected oracle:
   - AdmissionConformance.java:50,61 reissues after reopen;
     AdmissionStateConformance.java:144,150 sees held=0 at restart.
     Neither establishes quiescence (FRT-LEASE-005 / REC-004).
   - AdmissionRpcConformance.java:98–103,155,169–176 uses unauthenticated
     status readback and a second legacy status following retry without
     proof of a new lease. Performing these operations against protected
     state would contradict FRT-API-002/006, LEASE-001 and STATE-001.
   - Existing parser characterization of ERROR + ACK on archive refusal
     is about the installed parser, not affirmative completion of a protected
     operation. A protected processing path cannot acknowledge completion when
     required archive persistence failed (CRAWL-EXEC-003, ADM-LIFE-002).
   Preserve these tests. If isolation genuinely cannot work or an existing test
   requires the same legacy behavior for *actual protected authority*, record
   BLOCKED and stop the affected work. Only the owner may authorize a conflicting
   contract/test change and new baseline; no test edits, exclusions or bypass.

## Shared contract and black-box adapter

The verification adapter is observational. It maps the following semantic fields
to existing public calls when supported. Never fill missing protected fields
from local counts, default values or test assumptions. For unsupported protected
operations the refusal is testable; the positive case remains BLOCKED until a
real compatible implementation exists. Inspect actual capability exchange,
authorized persisted views, transaction receipts and fixture event history.
No test-only production switches, private reflection or arbitrary class names.

- Identity: preserve case-sensitive paths, octets, query order and multiplicity,
  scheme and supported authority. Fragment is provenance only, not a candidate
  identity component. Never decode twice. Reject ambiguity and out-of-scope input.
  One validated host is one service budget across queues, paths and runs.
- Research owns run, stable policy revision, approved scope, caps, start and
  absolute deadline. First actual start through deadline, 48 h default for
  finite runs including pauses/restarts (SYS-RUN-007); no hidden reset.
  Frontier alone owns durable scheduling, counters, leases and outcomes.
  Admission client passes authority, never creates its own queue. A plan,
  derived index, archive row, local worker or CLI cannot confer a grant.
- Validate credential scope (run, policy revision, permitted operation),
  schema, limits and idempotency key before mutation or exposing replay state.
  Unique obligation = approved context + exact resource; replay of the same
  operation and input returns its original durable reservation. Conflicting reuse
  is refused. Work identity stays distinct from reservation. Reservation, quota,
  scheduling and required indexes are one authoritative atomic commit.
- Bind every grant to current work, owner, lease identity, revision, expiry
  and capacity. Commit before callbacks; no external callback under state
  locks. Unattempted, attempted/ambiguous and positively acknowledged deliveries
  have distinct receipts. Release only the exact matching current grant with
  definitive non-delivery or safe termination evidence. Verify run, policy,
  global and service occupancy, time and spacing at the actual start boundary.
  Uncertain ownership keeps capacity unavailable; expiry, stream loss or restart
  alone is insufficient. No physical exactly-once promise.
- A distinct attempt ID plus a stable outcome ID ties each result to its grant.
  Count actual attempts, not transport retransmissions. Late/expired updates
  never release newer authority. Record pause and cancellation separately from
  actual termination. Idempotent replay never refunds cumulative quota. Scope
  revocation overrides ordinary configuration. Preserve the approved canonical
  limits; no new permissive default.
- Reachability, extraction, preservation and scheduler acceptance are separate
  observations. Positive completion requires the applicable durable evidence.
  Preserve the exact observation ID, verified digest and provenance. H2/object
  commit and RocksDB acknowledgement are not one transaction. Reconcile a lost
  reply against the original obligation and receipt, never create a new one.
  Failure to recover uniquely blocks use of affected state; no destructive reset.
  Readback reports identity, revision, time, source and uncertainty; v1 null
  and UNSCHEDULED do not establish completion.
- Old persisted data is read only where its meaning is supported; unsupported
  protected execution with v1-only state is refused before mutation. Any future
  schema conversion must be versioned with validated copy/rollback and reviewed
  compatibility. No new deployment, live cluster, runtime settings or protocol
  ownership outside the two approved modules.

## Real adapter bindings and tests

- V1: ServerFixture + ClientFixture run separately compiled modules in distinct
  JVMs, bounded loopback, detached database. They use the supported guard and
  public client to open/reserve/list/count/replay. A one-shot server interceptor withholds
  the committed reservation reply and returns UNAVAILABLE. The client must
  identify an ambiguous mutation and recover via authenticated observation.
  Kill only the private server subprocess after confirmed commit and reopen
  twice. Not a test of protected execution or the production composition root.
- Quota/race/delivery: AdmissionBounds through real RocksDBService with no
  execution layer. The observer reads its own counts in onNext. It must see
  the issued hold. The known red assertion is direct evidence for FRT-DEL-003,
  partial evidence for DEL-001/LEASE-002 and a precursor to FRT-AC-012.
  This is not a verified duplicate physical request.
- Data: ArchiveEvidence and ApplicationBoundaries use independent real H2
  connections, distinct objects, owned temporary stores and public APIs.
  Static policy normalization is never a live Tor or identity-verification test.
- CLI: offline_cli.py invokes the packaged CLI, captures the configured
  loopback SOCKS boundary without accepting a connection as a pass, checks
  exact input/JSONL and denied publication. A local trap says nothing about
  DNS or unrelated I/O beyond that boundary. Real targets forbidden.
- Review the actual production layers, including class dependencies from
  architecture.py and exact supported schema. Where the only way to observe a
  missing public operation would be to change a test, retain the procedure and
  record evidence unavailable. Escalate any normative change before proceeding.
