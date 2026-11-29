# CLI — работа с Onionall Brawler

В canonical runtime команды запускаются через `./onionall cli ...`. Установленный JVM CLI (`onionall` или `target/onionall/bin/onionall`) также поддерживает офлайн-команды. Для native crawl/run/status требуются явные runtime descriptor и capability file; canonical launcher подставляет свои defaults, но никогда не подставляет approval.

## Базовые команды

```sh
./onionall cli --help
./onionall cli research --help
./onionall cli --json status
```

| Команда JVM CLI | Назначение |
| --- | --- |
| `fetch` | Один разрешённый bounded HTML-запрос через TorProtocol; не рекурсивный robots-aware crawl. |
| `inspect FILE` | Офлайн JSoup-анализ сохранённого HTML: title, description, charset, links. |
| `discover FILE --base-url URL --json` | Офлайн извлечение, нормализация и классификация ссылок; не admission. |
| `status` | Локальная диагностика; TCP-доступность не доказывает Tor. |
| `crawl` / `archive` / `pages` / `page` / `search-local` | Планы, исполнение и локальный архив. |
| `research` | Сессии, provider discovery, поиск, обсуждения, маршруты и экспорт. |

Глобальные `--json`, `--archive-dir PATH`, `NO_COLOR` и `ONIONALL_ARCHIVE_DIR` сохраняют существующие CLI-контракты. Для неизвестных деталей синтаксиса использовать `--help` конкретной команды.

`inspect`/`discover` работают без сетевых запросов, входной HTML до 4 MiB. Offline discovery обрабатывает до 1000 anchors, URL до 2048 символов, сохраняет порядок и явное truncation; `processed = unique + duplicates + rejected`, `unique = in_scope + out_of_scope`. `eligible_for_admission` означает лишь URL-level eligibility; поле admission остаётся false. Отчёты могут содержать чувствительные query parameters — хранить приватно.

Интерактивный CLI использует Picocli, ANSI/Java Console и headless Java2D. Alternate screen восстанавливается при обычном выходе, EOF и обработанном SIGINT; `NO_COLOR`/`ONIONALL_ASCII=1` предоставляют упрощённый вывод. Progress показывает elapsed time, не выдуманный процент загрузки.

## Обычный crawl

Запустить runtime по [инструкции](runtime-README.md). Подставить явно разрешённый onion URL, затем использовать реальный `plan_id` из ответа:

```sh
SEED_URL='YOUR_EXPLICITLY_APPROVED_ONION_URL'
./onionall cli --json crawl plan --seed "$SEED_URL" --scope same-host --depth 2 --max-pages 20
./onionall cli crawl show PLAN_ID
./onionall cli crawl approve PLAN_ID
./onionall cli crawl start --plan PLAN_ID
./onionall cli crawl status PLAN_ID
./onionall cli pages --job PLAN_ID
./onionall cli crawl errors PLAN_ID --limit 20
./onionall cli page show PAGE_ID
./onionall cli search-local keyword --job PLAN_ID
```

Approval относится к неизменяемой области. Seed расходует reservation; robots-denied и failed URL тоже остаются в квоте. Frontier управляет retry и leases. Resume — повторный start того же плана после due date и подтверждённой остановки worker. PAUSED/INCOMPLETE с данными — нормальный bounded outcome, exit 0 не означает COMPLETE. Текущий runtime выполняет один fetch одновременно.

В fixture режиме использовать `./onionall --fixture cli ...` и только подготовленный synthetic URL из fixture configuration. Fixture не отправляет запросы во внешний Tor.

## Локальный архив

```sh
./onionall cli archive import /state/saved.html --plan PLAN_ID --url APPROVED_ONION_URL
./onionall cli archive export --job PLAN_ID --output /state/summary.json
```

Импорт требует approved plan и сохраняет `MANUAL_IMPORT`, HTTP status 0 и неизвестное fetch time. Он не подтверждает реальный Tor fetch. Archive поддерживает HTML и explicit UTF-8 text/Markdown API; не следует считать их поддержкой произвольной загрузки файлов через crawler. Исходное содержимое, хеш и snapshot — основа evidence. Экспорт не перезаписывает существующий output.

## Research: discovery и multi-seed

Провайдер Ahmia использует обычную разрешённую поисковую форму и возвращает candidates, не обращаясь к их target sites. Новые источники требуют отдельного явного одобрения конкретных URL/scope и budgets.

```sh
./onionall cli research discover --provider ahmia --query 'Kotlin multiplatform' --limit 20
./onionall cli research candidates SESSION_ID
./onionall cli research select SESSION_ID --ids CANDIDATE_ID_1,CANDIDATE_ID_2
./onionall cli research plan --session SESSION_ID --depth 2 --pages-per-seed 5 --global-pages 10
./onionall cli research approve SESSION_ID
./onionall cli research run --session SESSION_ID --total-seconds 900 --slice-seconds 90 --request-timeout-ms 30000
./onionall cli research status SESSION_ID
./onionall cli research pages SESSION_ID
./onionall cli research links SESSION_ID
./onionall cli research files SESSION_ID
./onionall cli research export SESSION_ID --format markdown --output /state/new-research-export
```

Ручной ввод: `research import --seed URL --seed URL --label TEXT`. Выбор можно изменить до планирования; `--all-valid` и `--exclude` применяются после просмотра candidates. Поддерживается до 20 seeds, per-seed 1..20, global cap до 100. Обычный session navigation depth 0..3; legacy single-plan research — до 2. Сумма child caps не превышает global cap. Выполнение последовательное, per-host 1. `--resume` сначала обрабатывает pending children и не создаёт новый budget.

Ahmia: одна наблюдаемая страница, result limit 1..20, query до 100 символов и 10 слов. `search-provider QUERY --provider ahmia` — отдельная assisted/manual операция. `research search` — локальный поиск, не provider request.

Legacy single-plan workflow:

```sh
./onionall cli research plan --url "$SEED_URL" --depth 2 --max-pages 20
./onionall cli research run --plan PLAN_ID --approve
./onionall cli research results PLAN_ID
```

`--approve` — явное решение по сохранённой области; без него требуется ранее записанное approval.

## Форумное исследование

Для навигации по сайту использовать research session с depth 3. Для темы — отдельный thread plan с проверяемой numeric pagination и новым явно одобряемым budget:

```sh
./onionall cli research thread plan APPROVED_THREAD_URL --max-pages 5
./onionall cli research approve THREAD_SESSION
./onionall cli research thread crawl THREAD_SESSION --total-seconds 600 --slice-seconds 90
./onionall cli research thread show THREAD_SESSION
./onionall cli research export THREAD_SESSION --format markdown --output /state/new-thread-export
```

Поддерживаемые DOM-контракты не универсальны. Unknown author/date/reply остаются неизвестными, generic page может вернуть zero structured posts. Полнота всего обсуждения не доказана даже при захвате всех наблюдаемых pagination links. File candidates — hints, без загрузки/верификации бинарных файлов.

## Поиск и проверяемое чтение

```sh
./onionall cli --json research search --query 'Java 25 virtual threads documentation' --job JOB_ID
./onionall cli --json research document PAGE_ID --snapshot SNAPSHOT_ID --max-chars 16000
./onionall cli --json research route --job JOB_ID --from SOURCE_PAGE_ID --to TARGET_PAGE_ID --max-hops 4
```

`research search` поддерживает специальный `jvm-release` режим: явная версия Java/JDK и тема в заголовке, версия в заголовке или URL path; противоречащие версии отклоняются. Другие запросы — literal search. `--host APPROVED_ONION_HOST` ограничивает поиск хостом. `document` проверяет blob/hash и требует текущий cited snapshot при `--snapshot`; body limit измеряется в Unicode code points. `route` возвращает кратчайший путь в загруженном same-job графе (до 100 pages / 100 links), а не доказательство нового сетевого обхода; caps/hop limits отмечаются `LIMITED`.

## Export и batch

Research export поддерживает `json`, `jsonl`, `markdown`, `text`, до 8 MiB на вывод. Каждый формат сохранять в новой директории под `/state` при контейнерном запуске. Markdown/text предназначены для чтения, JSON/JSONL сохраняют machine evidence. Неизвестные данные не фабрикуются; remote content остаётся недоверенным, в том числе при передаче модели. Защита от prompt injection не гарантирована одним форматом.

```sh
./onionall cli --json research batch validate /state/research-intents.json
```

Валидатор принимает до 200 objectives и 256 KiB, проверяет структуру, duplicate IDs и budgets. Валидный файл не выдаёт approval и не начинает исполнение (`NOT_GRANTED`, `NOT_STARTED`). Batch execution, MCP adapter и explicit binary download lifecycle пока не подтверждены/не реализованы.

Инженерные контракты: [Crawl](../engineering/crawl-execution-README.md), [Research](../engineering/research-README.md), [Archive](../engineering/archive-README.md).
