# Research — discovery, поиск, навигация и экспорт

Kotlin-first прикладной контур над существующими Java `CrawlService` и `ArchiveStore`; не отдельный crawler, scheduler или database.

## Компоненты и workflow

`ResearchCommands` / `SessionCommands` → `ResearchWorkflow` → `ResearchCatalog` → bounded child jobs через CrawlService. `AhmiaDiscoveryProvider` выполняет разрешённый обычный GET формы и поиск на fixed authorized origin: валидирует v3 URLs, dedup/provenance, считает фактические результаты. Поддерживается одна страница provider; discovered targets не запрашиваются автоматически.

`ResearchCatalog` хранит `research_sessions_v1` (H2 JSON, revision CAS, 4 MiB document/100 sessions bounds). Candidate import/select → immutable plan с per-seed/global limits → явное approval → sequential bounded child jobs → local results/links/files/search/export. CAS merges обновляют только owned fields после свежего read; child launch failures агрегируются в exit 6. Raw href/base проверяются до URL resolution, symlink runtime parents отклоняются.

Локальный поиск использует literal URL/title/text и job/host filters. `research search` добавляет учёт явной версии JVM в title или URL path и релевантность темы в title; противоречащие версии исключаются до result limit. Это не универсальный семантический search engine. `research document` сверяет blob, job/page и pinned snapshot; `research route` показывает путь по уже наблюдаемым same-job links с исходными evidence IDs, не доказывая новый fetch или глобальный shortest path. Граф результатов агрегирует latest snapshots каждого listed page вместо прежнего общего cap100; per-page bounds сохранены.

## Форумы и документы

`ThreadCommands` использует approval и существующую topology; thread plan — 1..5 pages, same origin, verified numeric pagination, hop depth без reset. Ordinary research navigation допускает depth 3, legacy plan/run — depth 2. `UriReferences` сохраняет path для query-only href/Location, raw query/percent escapes; entity decoding один раз. Arbitrary query ordering не меняется.

`ForumExtractor`, `ResearchThreads`, `ArchiveForumExtractor` извлекают сообщения из контролируемых DOM contracts, сохраняют source order, author/date/post ID, quotes, replies, links, attachment hints, snapshot/job/page provenance; ambiguous поля остаются null. Observation IDs отделены от source IDs. Generic/dynamic shell fallback сохраняет читаемый page content, mixed pagination units явно PARTIAL. Код постов/цитат хранится раздельно без потери пробелов; наблюдаемое время изменения и дедупликация сохраняют источники/snapshot evidence.

File candidates (PDF/EPUB/TXT/Markdown/DOCX/ODT/RTF) — observed hints; MIME/length неизвестны без file response. Binary approval/download lifecycle не реализован.

JSON/JSONL/Markdown/text exports ограничены 8 MiB, не перезаписывают существующий output directory. Readback/export проверяют согласованность snapshot/hash; untrusted Markdown/HTML/images остаются данными, не активным содержимым/инструкциями. Human output содержит sources, discussions, files, limitations вместо serialized maps. Формат архивного bundle описан в `docs/archive/README.md`.

## Batch и границы масштабирования

`research batch validate` принимает до 200 intents / 256 KiB, проверяет budgets и duplicate IDs без approval, запуска или создания архива. Batch execution и MCP adapter не реализованы/не подтверждены. ResearchWorkflow выполняет child jobs последовательно; archive-wide lock и single-process H2 ограничивают параллелизм. General navigation ranking/selection-before-reserve, measured crawler concurrency, 200 concurrent workloads и real-source batch остаются открытыми. Метрики fetch/retry/terminal неизвестны без авторитетных наблюдений.

## Верификация

- Реальный Tor: разрешённый crawl Ahmia получил 7 HTTP200 snapshots (46 233 bytes, 66 edges, фактическая depth 1 при cap2), результат PAUSED/INCOMPLETE. Отдельный provider search обнаружил 61 уникальный valid URL, сохранил 20 candidates без запросов к targets. Approved three-seed smoke: только один seed дал 5 HTML, остальные robots denial/fetch failure; archive/restart/export проверены. Это частичное acquisition, не универсальная доступность.
- Deterministic multi-seed fixture: 3 hosts, 9 HTML, 33 edges, 15 reservations, retry/redirect и restart. Реальный external forum/post crawl не доказан.
- 27.11 research evaluation: из 100 сценариев 1 PASS, 20 PARTIAL, 9 NOT IMPLEMENTED, 70 NOT RUN; version-specific search на двух локальных корпусах улучшил precision 0.50→1.00 при recall 1.00, затем прошёл controlled Docker acquisition/recreate. Не переносить эти метрики на реальные источники или весь поиск.
- 200-intent validation прошла, acquisition — 0 intents; two-process spike подтвердил busy H2/exit6, saturation не измерен. Golden export LF фиксируется через `.gitattributes`; Windows CRLF ранее ломал byte-exact regression.
