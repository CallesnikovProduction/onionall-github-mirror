# Container implementation boundaries

Inherited repository and ancestor AGENTS.md constraints remain in force.

## MODULE PURPOSE

Infrastructure images and the focused Storm lifecycle dependency patch.

## RESPONSIBILITIES

Keep image provenance, service ownership and network/state boundaries explicit across canonical Compose and local Docker implementations.

## IMPLEMENTED ARCHITECTURE

tor/ contains official packaged Tor/obfs4 launch and health/state helpers; storm-lifecycle/ contains the pinned Nimbus shutdown patch image. The root compose.yaml supplies canonical infrastructure; generated test overrides select isolated stock-client fixtures.
The shared toolchain image builds the Rust operational tooling and recovery controller
in pinned build stages and carries the executables used by the root launcher.

## KEY COMPONENTS

`tor/`, `storm-lifecycle/`; root compose.yaml is the only tracked deployment declaration.

## DATA FLOW

Pinned image/build inputs + explicit Compose configuration -> scoped containers/networks/state -> selected runtime fixture or crawler.

## DEPENDENCIES

Docker/Compose, documented image digests, application and Frontier JARs, scripts/runners and test/ fixtures.

## INVARIANTS

No published service ports or direct egress added as a workaround. Preserve internal crawler networks, read-only roots, dropped capabilities, nosuid temporary mounts and persistent identities. JNI runtime /tmp execution needs must not silently become noexec.

## CHANGE GUIDELINES

Inspect every affected Compose consumer and UID/mount/health interaction. Use owned disposable fixtures; no down -v, prune or volume deletion. Keep bridge secrets out of image layers/logs.

## RELATED MODULES

[Tor image](tor/AGENTS.md); [Storm image](storm-lifecycle/AGENTS.md); [Runtime contours](../test/AGENTS.md).

## KNOWN LIMITATIONS

Container configuration alone does not prove a runtime network boundary. Historical root startup recipes are not generated-product qualification.
