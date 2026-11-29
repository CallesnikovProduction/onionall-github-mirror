# Archive — хранение и целостность данных

Archive хранит локальный каталог исследований, исходные документы, версии, наблюдения и связи между страницами. Frontier остаётся единственным владельцем scheduling, admission и retry; H2 не является очередью.

## Ответственности в source

Базовый пакет: `src/main/java/dev/onionall/brawler/archive/`.

| Компонент | Ответственность |
|---|---|
| `ArchiveStore` | Стабильный публичный фасад, wiring и делегирование; без SQL/JDBC-логики. |
| `ArchiveContext`, `ArchiveSchema`, `ArchiveSupport` | Владение connection, сериализация операций, транзакции, DDL и общая валидация. |
| `PlanRepository`, `ObservationRepository` | Планы, approval, наблюдения admission и состояния. |
| `SnapshotRepository`, `DocumentRepository` | Версии HTML и текстовых документов, readback и поиск по собственным представлениям. |
| `BlobStore` | SHA-256, безопасная публикация и проверка объектов, без JDBC. |
| `GraphRepository` | Первичные связи и происхождение ссылок. |
| `FailureRepository` | Агрегированные ошибки и append-only наблюдения. |
| `ArchiveQueryService` | Проекции job, объединение HTML/text search, фильтры и экспорт. |
| `ResearchSessions` | Мост к Kotlin `ResearchCatalog` на borrowed connection. |

Репозитории физически размещены в `internal/repository`, но используют Java package `archive.internal`, сохраняя package-private доступ. Последняя интеграция устранила прежнюю ошибку компиляции после переноса; public JDBC accessor не вводился. `SnapshotRepository.search` владеет SQL и private ResultSet mapping; query service сохраняет orchestration, общий guard и итоговую сортировку/limit.

## Хранение и транзакции

- H2 2.4.240, core schema v2, аддитивные расширения. `AUTO_SERVER=FALSE`, `WRITE_DELAY=0`, `DB_CLOSE_ON_EXIT=FALSE`.
- Один monitor `ArchiveContext` защищает connection и close. Разные stores имеют отдельные connections; `catalog_guard FOR UPDATE` сериализует составные mutations и capacity scan. Research использует borrowed savepoint/CAS, не коммитит внешнюю транзакцию.
- HTML проверяется по approval/scope/bounds, копируется и хешируется. Под guard публикуется объект, затем коммитятся metadata, graph и latest pointer. Blob публикуется через forced temp и `Files.createLink` без перезаписи; существующий объект проверяется по digest. Повреждённый blob не заменяется, отсутствующий может быть восстановлен проверенным replay.
- Ошибка body вызывает rollback; rollback failure выводит connection из эксплуатации. Ошибка commit означает `UNKNOWN`; успешный commit с ошибкой cleanup/readback — `COMMITTED`. Ошибка после commit не отменяет запись. Nested transactions и reentrant close запрещены.
- Approval и поля спецификации авторитетны; наблюдения и legacy JSON не могут подменять `plan_id`, provider и другие защищённые поля. Search выполняет literal URL/title/text и job/host predicates до LIMIT; объединённая выдача упорядочена по времени записи (Instant DESC) и page ID. Составной search удерживает guard до materialization.

## Evidence и история

Граф хранит первые наблюдаемые edges версии с source/snapshot/job/time/disposition; target page разрешается динамически только внутри job. Replay одинакового snapshot не создаёт новую историю refetch; backfilled clocks отмечаются `SNAPSHOT_RECORDED`. Manual import имеет `MANUAL_IMPORT`, HTTP 0 и неизвестное время fetch, не подменяя Tor provenance.

`failure_observations_v1` дополняет прежний агрегат `UNIQUE(job_id,url,category)`. Агрегат и event записываются одной транзакцией до Frontier status write; события отражают callback intent, а не доказанные отдельные сетевые attempts. Raw exceptions не хранятся; stale HTTP metadata маскируется, неизвестная причина остаётся UNKNOWN. `crawl errors` использует sequence watermark, limit 1..100 и явную truncation; старые агрегаты не backfill-ятся выдуманными событиями. Лимиты: 1000 observations/job и 128 MiB каталога; исчерпание блокирует запись, без автоматической очистки.

## Ограничения

- H2 остаётся single-process; busy archive — явная ошибка, не пустой результат. Cross-process concurrency не квалифицирована.
- Нет общей транзакции H2/RocksDB. Ошибка каталога не отменяет уже зарезервированный URL. Контракт parser ACK при ошибке архивирования описан в [crawl execution](crawl-execution-README.md).
- Hard-link требует поддерживаемой FS; fallback с overwrite отсутствует. Возможны orphan/temp objects после rollback/crash; они учитываются в capacity, GC не реализован. Внешний writer и TOCTOU, directory fsync/power loss не квалифицированы.
- Link provenance — первое сохранение версии, не журнал всех обнаружений. Старые отсутствующие связи нельзя восстановить из предположений.
- Backup — закрытый каталог вместе с objects; копирование работающего H2 не считается consistent backup. Старые core-v2 readers сохраняют additive observation extension, но не записывают новые events.

## Проверка

Последняя интеграция Archive в main (28.11): Maven verify — 470 выбранных тестов, 0 failures/errors, 11 platform skips. H2 negative control подтвердил необходимость общего search guard; public `ArchiveStore` signatures сохранены. Docker/Storm и real Tor в этой проверке не запускались. Форматы research export и native rendering описаны в [Research](research-README.md) и [Native](native-README.md).
