# Security — authority и границы доверия

## Frontier capability

Подтверждённый дефект прежней legacy RPC поверхности: неавторизованные mutation/lease вызовы могли менять durable scheduling state. Исправление в `AdmissionRpc.guard` требует существующий capability для Admission/Command, PutURLs и GetURLs **для всех crawl IDs** до mutation/lease. Admin/unknown RPC запрещены даже с token; разрешённые public reads проверяются по реальному service prefix.

`FrontierCapability`, `CapabilitySpout`, `CapabilityStatusUpdaterBolt`, `CapabilityArchiveStatusUpdaterBolt` обеспечивают paired client/server contract. Используются standard gRPC CallCredentials и source-pinned StormCrawler adapters с сохранением ACK/scheduler/reconnect logic. Capability file перечитывается при новых RPC/streams; missing/wrong token не вызывает anonymous fallback. String API представляет token snapshot.

Token global/shared (operator/worker), без role/session separation, TTL, overlap rotation и active-stream revocation. Удаление файла блокирует новые вызовы, не уже авторизованный stream. Rotation требует координированной остановки workers/streams и перезапуска server/client. Plaintext RPC допустим только в доверенной изолированной сети/loopback, без published Frontier ports. Token и parent paths принадлежат оператору с private permissions/ACL; hostile filesystem writer вне гарантий.

## Остальные security boundaries

- HTML/Markdown/metadata являются недоверенными данными; не могут выдавать approval, credentials или network policy. Scope, Tor v3 validation, robots и fixed transport описаны в [Tor recovery](tor-recovery-README.md).
- Worker PID/start/scope и journal — локальные ownership observations, не authentication. UNKNOWN не разрешает restart; signal только для pinned identity.
- Raw logs, downloaded research, bridge config, identity keys, tokens и runtime catalogs не публикуются. Git-ignored состояние не считается disposable.
- Rollback только совместимой admission-aware/authenticated парой; нельзя откатывать на stock 2.4 с upgraded CF, удалять marker/volume или отключать auth для старого клиента.

## Проверка Tor candidate

Rust tooling `candidate.rs` выполняет offline проверку цепочки signed InRelease → Packages → package hash/size; проверяются primary signing key, сроки, codename, version, architecture и ожидаемый путь. GnuPG работает в изолированном временном окружении; контейнер без сети и Docker socket, read-only input/root, dropped capabilities. Symlink, ambiguous fields и повторное output destination отклоняются. Dockerfile публикуется последним; incomplete output после ошибки не является готовым кандидатом. Актуальный upstream delivery не считается подтверждённым только по synthetic signed fixtures.

## Статус проверки

FIX IMPLEMENTED / PARTIALLY VERIFIED / NOT CLOSED. Actual RPC/DB regressions подтвердили отказ missing/wrong capability, отсутствие mutation/ACK/lease theft, запрет admin, valid scheduling/reconnect/replay. Scoped независимый post-review и обычный generated product E2E не закрывают полный controlled-deployment auth-negative gate. Shared token/plaintext/public reads/active-stream ограничения остаются. Fast-restart вне наблюдаемого TRANSIENT_FAILURE отдельно не квалифицирован.

Ограниченные secret-pattern/static checks не эквивалентны full SAST, dependency/image/CVE/secret audit. Security release readiness не доказана; подробный security review находится вне этой директории (`docs/security/SECURITY-REVIEW.md`).
