# Frontier — admission, quota и scheduling

`frontier-server/` — owning URLFrontier 2.4 с аддитивным admission поверх его RocksDB. Сервер — единственная authority для reservations, quota, enqueue, leases и nextFetch; crawler/H2 не имеют второй очереди или authoritative counter.

## Durable admission

`AdmissionLedger`, `AdmissionRpc`, `AdmissionState`, `RocksDBService` обеспечивают версионированный `Admission/Command` через protobuf `BytesValue` с bounded JSON. Это реализованный контракт, а не раннее предложение о generated typed RPC.

- Immutable session связывает approved plan, crawl ID, origin, seed set, depth и max unique URLs (до 100). Seed consumes quota. Сервер повторно валидирует canonical URL, scope, parent/depth и policy; произвольный HTML не источник authority.
- Под server-owned lock проверяются уникальность `(session, canonical URL)` и quota; reservation, count и ordinary queue row коммитятся одним sync-WAL WriteBatch. In-memory scheduling delta публикуется после commit. Одна запись не может расходовать квоту повторно, даже при ACK loss; stable reservation ID/ordinal сохраняются.
- Timeout/malformed response не доказывает отказ. Клиент выполняет read-only reconciliation того же session/URL; только положительный verified readback разрешает progress. Отрицательный read может предшествовать позднему commit. Нет автоматического нового session, count-before-put или anonymous fallback.
- Protected crawl IDs запрещают unreserved legacy creation; reserved Known updates quota-neutral. Authenticated mutation/lease policy — [Security](security-README.md).

## Storage и декомпозиция

Пакет `crawlercommons.urlfrontier.service.rocksdb`:

| Компонент | Ответственность |
|---|---|
| `RocksDBService` | Владеет DB/CF handles, locks, lifecycle, put/lease/delete и координацией batch/commit. |
| `QueueRecovery` | Восстановление очередей/счётчиков, scan и queue metadata; borrowed DB, не закрывает её. |
| `UrlIndex` | Scheduling-key encoding и read-only наблюдение URL pointers; не выдаёт leases. |
| `AdmissionLedger` / `AdmissionState` | Durable reservation/immutable session и bounded state readback. |

Package-private helpers оставлены в прежнем Java package. Публичный/protected API, key encoding, CF и порядок блокировок/публикации сохранены. Shutdown запрещает новые команды и дожидается active admission до закрытия native handles.

Четвёртая CF `admissionV1` несовместима со stock binary: stock 2.4 отказывается открыть upgraded DB. Миграция только на offline copy/explicit opt-in; rollback — admission-aware compatible binary, без DROP CF/потери guards. Проверены изолированные upgrade/rollback fixtures, не пользовательские базы.

## Readback и retry

`STATE_LIST`/`STATE_COUNTS` v1 читают не более 100 reservations; page limit 1..200 и bounded JSON (64 KiB envelope, более строгий внутренний byte budget). Cursor фиксирует ordinal membership, но scheduler states и wall-clock readback обновляются по страницам. Клиент строго проверяет version, identities, pagination, counts/nullability. Readback не выдаёт lease и не мутирует RocksDB.

Состояния: PENDING, HELD, SCHEDULED_WAIT, UNSCHEDULED, UNKNOWN. Lease transient: server restart может вернуть работу раньше прежнего hold expiry. Processing at-least-once, не exactly-once. Terminal update оставляет пустой existence pointer без исходной причины: UNSCHEDULED не доказывает success/failure, authoritative terminal/success/done/retry counts остаются null. DefaultScheduler — 120 минут между ошибками, max fetch errors 3, success сбрасывает consecutive error count; короткий interval используется только в контролируемых профилях.

## Проверка и незакрытые участки

Семь реальных conformance drivers покрывают quota/duplicates, migration, shutdown, capability RPC, recovery counters, state reads и ambiguous RPC; в том числе restart, precommit halt и commit/ACK-loss. `RocksDbDecompositionChecks` входит в RecoveryCountersConformance, не отдельный восьмой suite. Проверены прежние key/metadata bytes и открытие копии baseline DB.

Следующие проблемы остаются наблюдениями по коду, а не исправлениями или всеобщим runtime-доказательством: partial-init resource cleanup; продолжение `getURLStatus` после `onError`; ownership/EOF нативного iterator; конкурентные delete markers и раздельные range deletes; static `DecimalFormat` между экземплярами, возможная гонка lease check/emit/hold, non-object RPC JSON. `recoveryQscan(false)` и half-open queueInfos cleanup остаются dormant при текущих constructors. Отдельные RED fixtures и concurrency/stress нужны прежде изменения storage contract. Sharded/distributed/memory upstream классы не признаны мёртвым кодом.
