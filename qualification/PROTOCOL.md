# Test protocol and evidence ledger

Run on a clean, disposable checkout of a trusted commit, Python 3.12, JDK 25
(Frontier release 11), pinned Frontier service jar, prepared Maven/Cargo caches.
Never activate arbitrary network crawling or use real operator archives.
Ten original documents and their statuses are external; supply the directory
containing those ten .md files. Read CONTRACT.md first. Keep all historical
tests, configurations, fixtures and unchanged runner failures in the ledger.

## Procedure, one row at a time

1. Open traceability.csv by requirement or acceptance ID; the oracle and
   exact external source lines are binding. Each ID has an independent review.
   For each -AC- row the case ID, setup and stimulus are in cases.csv. The
   full oracle applies, not just the automated subset. Use a fresh sandbox
   per case, with a distinct sibling record and an unauthorized negative control.
2. Collect input and dependency revisions, platform, fixture IDs, monotonic
   duration, original source hash, start/end authoritative state, event trace,
   exit status, counters and failure detail with secrets removed. Run the
   control once without fault. Re-run with the listed single perturbation.
   Use latches/explicit state, not arbitrary sleeps. Where a limit is present
   test n−1, n and n+1 safely. Where replay is present reopen twice.
3. Map every acceptance observation through CONTRACT.md. Label unsupported
   positive operations BLOCKED, never fill in missing values. Record local
   fixture vs real production boundary. For each non-AC row apply the named
   verification_method directly to the specified oracle: inspect the real public
   path and owning persistent state, then the counterexample where its required
   evidence is missing, invalid or expired. Trace both results to file:line,
   test ID and before/after evidence. Architecture checks require dependency and
   execution review including generated wiring and resource ownership.
4. Mark FAIL on any prohibited effect or unsatisfied clause, even if summary
   status is positive. PASS requires every applicable observation with evidence;
   unresolved scenarios are INCOMPLETE/NOT_RUN/BLOCKED. Do not convert a partial
   positive test into a requirement-level pass. Run CORE before EXTENDED and
   keep EXPERIMENTAL disabled unless separately qualified. No maturity changes
   based on test convenience. Record new outcomes outside the frozen tree.
5. For a review-only observation, have AGENT-01 independently replay or inspect
   the procedure against actual production paths and compare evidence. A class
   name, log string or successful build is not evidence of domain correctness.

## Fixture keys for cases.csv

- AUTH: two identities with disjoint allowed operations and a no-credential
  peer. Capture all protected state reads and mutations; use a separate
  unsupported service reporting health. No credential in output.
- V1: guarded, compatible isolated server and caller, fresh local RocksDB.
  Compare scope/counter/identity; distinguish protected refusal from v1 behavior.
- DB: copy only disposable fixture stores. Establish intact authoritative and
  derived pre-state, pause at indicated transition, verify reopen/replay twice.
  Do not infer a power-loss result from a process exit.
- RACE: barrier with bounded executor and independent requests/handles, record
  linearization history, terminal states, worker termination and durable totals.
- LEASE: current plus stale observer and same work identity, controlled owner,
  issuance and quiescence events. Check current version and matching release
  before/at/after expiry. Never perform an actual acquisition.
- TIME: virtual or owner-controlled clock; compare one tick below, exactly
  at and above policy limits, including restart. No delay-based synchronization.
- DATA: isolated actual H2 and immutable content objects. Compare verified bytes,
  provenance, identities, durable receipt, published files and failure states.
- RECON: independent isolated H2 and RocksDB; controlled parser/sink, event
  collector and interruption at the stated commit/delivery boundary. No single
  mock is a substitute for either durable store or the assembled graph.
- APP: private bounded worker fixture with observed descendant ownership,
  separate scheduling/evidence views and an unrelated sentinel. Assert worker
  start/stop and explicit uncertainty separately. Do not signal user processes.
- POL: closed transport spy with no direct route or DNS. Count all dispatches,
  peer decisions, suppressed fallback and released resource ownership.
- DISC: local inert documents, explicit base label, denied and permitted
  canaries, local transport trap, pre/post planner and authoritative counts.
- PRIV: artificial markers only. Inspect CLI channels, logs, exported files,
  exception chains and both retained stores with no sensitive payloads.
- PRESS: bounded fixture, seeded fixed ordering, explicitly set storage,
  memory, output and queue caps. Measure high-water usage and overload behavior.
  Do not exhaust the host; simulate storage refusal in a disposable volume.
- CLI: packaged executable in a new working directory, invocation deadline,
  process result, bounded stdout/stderr, directory diff and local contact trap.
- TOOLS: local owned probes, unavailable and a liveness-only peer, unsignalled
  sentinel and before/after digest. No contact beyond the test boundary.
- SHARE: only after requisite authorization and qualification, two approved
  synthetic contexts and independent receipts; denied and incompatible controls.
- PLATFORM: separately isolated supported OS. Capture process identity, command,
  retained paths/startup config and restart observations. A Linux-only run
  cannot qualify Windows or Docker.
- EXPERIMENT: eligibility/disallowed-mode review first, disabled by default.
  Only bounded in-memory simulation subject to prerequisites. Never enable an
  unqualified experimental deployment to obtain evidence.

## Execution

Validate the guard against the known external commit, not the candidate's own
claim. Use a clean disposable checkout. Do not trust an unreviewed copy of the
guard: compare its contents to `git show "$BASE:qualification/integrity.py"`
before execution. A manipulated Git repository cannot be its own trust anchor.

```sh
python3 -B qualification/integrity.py "$BASE" "$INPUTS" --owner none
java frontier-server/build-support/FrontierBuild.java prepare "$URLFRONTIER_BASE_JAR" frontier-server
mvn -B -o -f frontier-server/pom.xml verify
mvn -B -o -f crawler/pom.xml verify
cargo test --offline --locked --manifest-path src/native/content/Cargo.toml
bash scripts/cli/build-cli.sh
python3 -B scripts/runners/verify.py --offline --maven "$(command -v mvn)" --maven-repository "$M2"
python3 -B qualification/architecture.py "$PWD"
python3 -B qualification/offline_cli.py "$PWD"
python3 -B qualification/reproduce.py "$PWD" "$URLFRONTIER_BASE_JAR" --repeats 3
python3 -B qualification/status_mutants.py "$PWD"
```

Execute and record each exit separately, even after failure; never use shell
constructs to mask a nonzero outcome. Supply actual pinned caches (or the
equivalent Maven local repository setting per command). Only use the official
build entrypoints in a prepared, reviewed environment. The distributable CLI
build may require approved access to official dependency registries; it is
not an offline-only command. Production E2E, unsupported adapters, Docker,
other platforms and missing fault boundaries remain explicit evidence gaps.
`coverage-command.txt` reproduces initial instrumentation in a clean tree;
run plain CLI assertion tests without Java agent pick-up on stderr.
The targeted status-mutant audit operates on temporary compiled copies only,
not the worktree; it is diagnostic, not a project-wide score. Preserve all
failure logs. No custom coverage exclusions or production behavior switches.

## Review record for this baseline

- AGENT-01: reviewed stimulus vs original oracle, public boundaries, test
  discovery and nonzero outcomes. The generated case index is not a test run.
  The per-ID procedures cover the acceptance scope; most have not yet been
  executed. No release or qualified feature is inferred from this freeze.
- The finite property check exhausts count compositions from 0 through 5
  across five states and four worker observations plus missing evidence.
  Bounded concurrency exercises four caps with 16 concurrent calls each.
  CLI pressure uses 1,001 references and 4 MiB + 1 byte, not a claim of
  thousand-job production throughput. The four status mutation checks count
  an assertion only if the unmutated control passes and the expected signal
  occurs, not merely because a process failed to start.
- Quota and v1 recovery probes do not qualify scoped grants, process ownership,
  policy escalation, cancellation or mixed workloads. Private fixture crash
  is after confirmed state and withheld response; pre-commit and publication
  fault boundaries require independent evidence. An in-process read-only
  observer is not equivalent to actual execution. Review delivery on v1 and
  separately on the protected composition root. No pressure test justifies
  changing limits or timeouts in this baseline.
- Baseline coverage: selection and runner in coverage-command.txt; all JVM
  class outputs from both modules, no manual class exclusions. This and the
  inherited runners, all tests, fixture data, decisions and configuration are
  hash-locked by PROTECTED.sha256 + the externally recorded commit SHA.
  The guard's production allowance is deliberately restricted to Java/Kotlin
  sources per module. New cross-scope work or test corrections require separate
  review and, for tests, explicit owner approval and a new baseline.
