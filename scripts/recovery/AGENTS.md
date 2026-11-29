# Local runtime recovery

Inherited repository and ancestor AGENTS.md constraints remain in force.

## MODULE PURPOSE

Bounded supervision and fail-closed recovery of an explicitly owned local transport runtime.

## RESPONSIBILITIES

Qualify transport failure, quarantine consumers, restart only the identified gateway and resume only after actual required health; preserve all persistent identity/state.

## IMPLEMENTED ARCHITECTURE

The shared Docker toolchain builds `onionall-recovery`. The root launcher
dispatches `./onionall recover` and `./onionall supervise` to that binary.
Recovery permits one qualified SOCKS CONNECT cycle. Supervision permits at most
two finite crawler batches and one in-process recovery. Both share an OS file
lock and retain exclusive journals. Frontier remains the scheduler.

## KEY COMPONENTS

`src/recover.rs`, `src/supervise.rs`, `src/docker.rs` and `src/evidence.rs`.

## DATA FLOW

Owned project/evidence identity -> qualifying detection -> consumer quarantine -> same gateway restart -> health/readiness -> controlled resume or retained quarantine.

## DEPENDENCIES

Pinned Rust in `../../docker/toolchain/Dockerfile`, Compose transport service names,
Docker ownership labels, structured probes under `test/transport` and prebuilt runtime
artifacts.

## INVARIANTS

Do not reseed URLs or rewrite Frontier metadata. Preserve gateway identity/pinned endpoint, volumes/onion keys and evidence. Never alter host DNS/VPN/routes/firewall, repeatedly restart, or call assisted recovery spontaneous.

## CHANGE GUIDELINES

Test detection rejection, partial quarantine, health failure, restart attribution, retained state and signal cleanup. Unknown ownership or readiness must prevent resume; do not broaden cleanup selectors.

## RELATED MODULES

[Runtime](../../docker/tor/AGENTS.md); [Recovery fixtures](../../test/transport/AGENTS.md); [Archive worker ownership](../../src/main/java/dev/onionall/brawler/admission/AGENTS.md).

## KNOWN LIMITATIONS

Log interpretation remains diagnostic. Gateway restart cannot prove every consumer recovered; these scripts do not provide OS process containment or distributed worker recovery.
