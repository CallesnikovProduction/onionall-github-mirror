<p align="center">
  <img src="./.github-assets/header.svg" alt="Onionall Brawler — Discover. Crawl. Index. Research." width="100%" />
</p>

<h1 align="center">Onionall Brawler</h1>

<p align="center"><strong>Локальная исследовательская платформа для сети Tor.</strong></p>
<p align="center"><a href="README.md">English</a> · <a href="README.ru.md">Русский</a></p>
<p align="center"><a href="#быстрый-запуск">Быстрый запуск</a> · <a href="#архитектура">Архитектура</a> · <a href="#исследовательские-сценарии">Исследования</a> · <a href="#документация">Документация</a> · <a href="#roadmap">Roadmap</a></p>

## О проекте

Onionall Brawler — персональная поисково-исследовательская система для обнаружения, изучения и сохранения информации из публично доступных onion-ресурсов, допускающих соответствующий обход. Она объединяет JVM-краулер, устойчивый механизм допуска URL, локальный архив и инструменты работы с сохранёнными документами и обсуждениями.

Долгосрочная цель — собственный поисковый корпус, позволяющий тратить меньше времени на ручной поиск и больше — на изучение источников, сопоставление идей и превращение информации в знания. Базовая система должна работать без AI: интеллектуальные инструменты появятся как надстройка над надёжным сбором и хранением данных.

Tor v3 не предоставляет глобального реестра всех onion-сервисов. Проект оценивает охват известных и разрешённых ресурсов, а не обещает обнаружить всю сеть. Это не замена Tor Browser, не универсальный прокси и не инструмент обхода авторизации.

**Текущий цикл:** обнаружение → выбор → одобрение → обход → архив → исследование.

## Реализованные возможности

| Возможность | Текущее состояние |
| --- | --- |
| Discovery | Офлайн-анализ HTML-ссылок, ручной импорт seed URL и поиск кандидатов через Ahmia в рамках разрешённого доступа. |
| Durable crawling | Неизменяемые одобренные планы, серверное резервирование URL и квоты, ограниченное выполнение Storm, robots и retry. |
| Tor transport | Явный SOCKS5, проверка onion v3, удалённое разрешение целей, fail-closed; без прямого fallback. |
| Research Archive | Метаданные H2, неизменяемые content-addressed snapshots, provenance, локальный поиск и наблюдения ошибок. |
| Research sessions | Выбор кандидатов, отдельные дочерние планы, ограниченное последовательное исполнение и resume. |
| Исследование форумов | Разбор контролируемых DOM-структур постов, наблюдаемой пагинации, ответов, цитат и кода; fallback на текст страницы. |
| Чтение и экспорт | Проверяемое чтение документа, маршруты по сохранённым связям, JSON/JSONL/Markdown/TXT и метаданные найденных файлов. |
| Локальный поиск | URL, заголовок, текст; отдельный режим запросов с версией Java/JDK. Собственный полнотекстовый индекс пока отсутствует. |
| CLI и развёртывание | Терминальный интерфейс Picocli, Docker-лаунчер, нативная обработка документов и операционные инструменты на Rust. |

Проект активно развивается. Контролируемые стенды и отдельные реальные Tor-исследования подтвердили получение, сохранение и экспорт данных. Полная квалификация восстановления Tor, достоверный учёт всех терминальных исходов и распределённый параллелизм остаются открытыми. См. [Верификация и ограничения](#верификация-и-ограничения).

## Архитектура

<p align="center"><img src="./.github-assets/architecture.svg" alt="Under the surface: CLI, исполнение crawl, URLFrontier, StormCrawler, Tor, Archive и Rust" width="100%" /></p>

На схеме показаны основные границы ответственности и потоки данных, а не точный граф вызовов.

- **CLI и Research** предоставляют команды планирования, явного одобрения, локального поиска, экспорта и ограниченных исследовательских сценариев. Канонический launcher подставляет конфигурацию runtime, но не approval.
- **Crawl execution** резервирует seed URL до запуска worker. Генерируемая Storm-топология использует `CapabilitySpout`, `URLPartitionerBolt`, `SimpleFetcherBolt`, `JSoupParserBolt` и `StdOutIndexer`; capability-aware status updater записывает результаты во Frontier. Обнаруженные дочерние URL резервируются через durable admission до дальнейшей обработки.
- **URLFrontier** — единственный владелец reservations, квот, очереди, leases и scheduling. Сервер атомарно фиксирует резервирование, счётчик квоты и запись очереди в RocksDB WriteBatch. Повтор запроса не расходует квоту второй раз; это не exactly-once fetching.
- **Tor transport** валидирует политику и использует закреплённый числовой SOCKS endpoint, оставляя onion-адрес цели неразрешённым для передачи через прокси. Автоматические редиректы и прямой fallback отключены; недоступность robots запрещает обход. Docker изолирует crawler и Frontier от внешней сети.
- **Archive и Research** сохраняют исходные байты отдельно от H2-метаданных. Archive commit и запись статуса Frontier — разные границы устойчивости, а не распределённая транзакция. Извлечение и экспорт сохраняют происхождение и явно обозначают неполные/неизвестные данные.
- **Rust** нормализует текст и формирует Markdown через Java 25 FFM и версионированный C ABI. JVM остаётся владельцем DOM, политики, хранилища и provenance. На Rust также реализованы операционные runtime/recovery-инструменты.

### Технологический стек

| Уровень | Технологии |
| --- | --- |
| Прикладное ядро | Java 25, Kotlin, Picocli, JSoup |
| Crawler | Apache Storm 3.1.0, StormCrawler 3.7.0 |
| Scheduling и admission | Модифицированный URLFrontier 2.4, RocksDB, gRPC / Protobuf |
| Сеть | Tor, obfs4, SOCKS5, OkHttp, crawler-commons |
| Локальное хранилище | H2, content-addressed objects на SHA-256 |
| Нативный код | Rust, Java Foreign Function & Memory API (FFM) |
| Сборка и доставка | Maven Wrapper, Docker, Docker Compose |
| Верификация | JVM-тесты, Rust-тесты, Frontier conformance, Python и shell harnesses |

Продуктовая топология сейчас использует `StdOutIndexer`, а не индекс OpenSearch. Отдельный поисковый индекс и локальное веб-приложение — будущие возможности.

## Быстрый запуск

<p align="center"><img src="./.github-assets/terminal.svg" alt="Research starts here — команды сборки, тестирования и запуска в терминале" width="100%" /></p>

SVG-терминал — только визуальное дополнение. Все исполняемые команды ниже представлены обычными копируемыми блоками Markdown.

### 1. Требования

- Git, Bash и стандартные Unix-утилиты.
- Работающий локальный Docker Engine или Docker Desktop с Compose и Linux containers.
- Linux или WSL2; для Windows также описан путь Git Bash с Linux-движком Docker Desktop. Native Windows runtime и ARM полностью не квалифицированы.
- Приватная действующая конфигурация obfs4 bridges для режима managed Tor.

Docker toolchain ориентирован на `linux/amd64`. Для канонической контейнерной сборки не требуется устанавливать Java, Maven или Rust на хост. Первичная сборка требует доступа к закреплённым образам и зависимостям. Все команды предполагают запуск из корня репозитория.

### 2. Сборка и тестирование

```bash
./onionall build --images
./onionall test
```

Launcher собирает JVM-приложение, native content library, отдельный модифицированный Frontier Server и runtime-образы. Используются JDK 25, Maven Wrapper с закреплённой контрольной суммой и закреплённый Rust toolchain. Maven-кеш и дистрибутив Wrapper сохраняются в `.runtime/`.

Последующие сборки:

```bash
./onionall build
./onionall build --clean
```

`--clean` очищает сгенерированные build outputs, а не runtime storage. `ONIONALL_OFFLINE=1 ./onionall build` используй при наличии полного кеша зависимостей; сборка образов всё равно может потребовать доступ к registry. Для обычной сборки и тестирования реальный Tor не нужен.

### 3. Приватная настройка Tor

Получить bridge lines следует официальным способом. В [шаблоне bridges](docker/tor/bridges.example.conf) находятся только заглушки. Создай приватный файл со строками `Bridge obfs4 ...` и комментариями либо укажи путь к существующему:

```bash
export ONIONALL_BRIDGES_FILE=/absolute/path/to/private-bridges.conf
```

Не добавляй файл в Git; ограничь доступ (mode `600` в Linux или подходящий ACL в Windows). Не передавай bridge lines и admission token в аргументах команд. Файл монтируется read-only при запуске. Подробности — в [руководстве по runtime](docs/usage/runtime-README.md).

### 4. Запуск и проверка состояния

```bash
./onionall up
./onionall status
./onionall cli --help
```

Используй launcher, а не произвольный `docker compose up`. Он выбирает профиль в [`compose.yaml`](compose.yaml), поднимает инфраструктуру и проверяет readiness. `crawler` и `probe` — запускаемые по требованию сервисы. Только Tor подключён к outbound network, остальные сервисы находятся во внутренней сети без опубликованных портов.

`status` проверяет управляемое окружение. Открытый порт или успешный SOCKS handshake сами по себе не доказывают доступность onion-ресурса. Даже авторитетный readback Frontier не обязательно подтверждает завершение обхода.

Остановка:

```bash
./onionall down
```

Launcher останавливает принадлежащие ему crawler-контейнеры и сервисы, не удаляя архив и именованные volumes. `down -v` не должен использоваться как обычная очистка.

### Контролируемый стенд без внешнего Tor

Отдельный внутренний SOCKS fixture позволяет проверять продуктовую топологию на синтетическом контенте. Не запускай его одновременно с каноническим Tor-режимом.

```bash
./onionall --fixture up
./onionall --fixture status
./onionall --fixture cli --help
```

Для описанного в документации синтетического fixture создай небольшой изолированный план и подставь его возвращённый ID:

```bash
FIXTURE_SEED='http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/a'
./onionall --fixture cli --json crawl plan --seed "$FIXTURE_SEED" --scope same-host --depth 2 --max-pages 20
FIXTURE_PLAN='REPLACE_WITH_RETURNED_PLAN_ID'
./onionall --fixture cli crawl show "$FIXTURE_PLAN"
./onionall --fixture cli crawl approve "$FIXTURE_PLAN"
./onionall --fixture cli crawl start --plan "$FIXTURE_PLAN"
./onionall --fixture cli pages --job "$FIXTURE_PLAN"
./onionall --fixture down
```

Синтетический адрес имеет смысл только внутри fixture. Стенд не пересылает запросы наружу и не подтверждает доступность реального Tor. Его эксплуатационные границы описаны в [Runtime](docs/usage/runtime-README.md).

## Исследовательские сценарии

Примеры используют заглушки для идентификаторов и разрешённых URL. Подставляй значения, полученные на предыдущих шагах, и проверяй кандидатов, область обхода и бюджеты до approval. Канонический launcher передаёт runtime descriptor и admission capability тем командам, которые этого требуют.

### Ограниченный crawl

Создай план для явно разрешённого onion-адреса. Планирование выполняется без сетевого обхода и запуска worker.

```bash
SEED_URL='YOUR_EXPLICITLY_APPROVED_ONION_URL'
./onionall cli --json crawl plan --seed "$SEED_URL" --scope same-host --depth 2 --max-pages 20
```

Подставь `plan_id` из результата и проверь неизменяемый план перед одобрением:

```bash
PLAN_ID='REPLACE_WITH_RETURNED_PLAN_ID'
./onionall cli crawl show "$PLAN_ID"
./onionall cli crawl approve "$PLAN_ID"
./onionall cli crawl start --plan "$PLAN_ID"
./onionall cli crawl status "$PLAN_ID"
```

Чтение локальных результатов:

```bash
./onionall cli pages --job "$PLAN_ID"
./onionall cli crawl errors "$PLAN_ID" --limit 20
./onionall cli search-local keyword --job "$PLAN_ID"
# Подставь идентификатор страницы из результата pages.
./onionall cli page show PAGE_ID
```

Канонический foreground-запуск ограничен по времени (по умолчанию 180 секунд). Seed имеет depth 0; при depth 2 допускаются дочерние страницы и их потомки. Лимит страниц считает уникальные резервирования, включая seed и robots-denied URL, а не только успешно сохранённые документы. Текущий runtime выполняет один fetch одновременно.

После ограниченного запуска могут остаться pending или future-due URL. `PAUSED` / `INCOMPLETE` при наличии архивных данных — допустимый результат. Для продолжения используй тот же approved plan после наступления due date и подтверждённой остановки worker, а не новый план для сброса квоты. Scheduling остаётся во Frontier.

### Обнаружение и выбор источников

Разрешённая операция Ahmia возвращает кандидатов, но не начинает автоматически обход их целевых ресурсов. Доступ к провайдеру и источникам должен быть разрешён. Если внешнее discovery не подходит, используй ручной импорт.

```bash
./onionall cli research discover --provider ahmia --query 'Kotlin multiplatform' --limit 20
# Альтернатива — импорт явно разрешённых seed URL:
./onionall cli research import --seed "$SEED_URL" --label 'Documentation research'
```

Выбери один возвращённый session ID, просмотри кандидатов и отметь нужные источники. Пример для двух выбранных кандидатов:

```bash
SESSION_ID='REPLACE_WITH_RETURNED_SESSION_ID'
./onionall cli research candidates "$SESSION_ID"
./onionall cli research select "$SESSION_ID" --ids CANDIDATE_ID_1,CANDIDATE_ID_2
./onionall cli research plan --session "$SESSION_ID" --depth 2 --pages-per-seed 5 --global-pages 10
./onionall cli research approve "$SESSION_ID"
./onionall cli research run --session "$SESSION_ID" --total-seconds 900 --slice-seconds 90 --request-timeout-ms 30000
```

Каждый выбранный seed получает отдельный неизменяемый same-origin plan. Session workflow поддерживает до 20 seeds, 1–20 резервирований на seed, до 100 глобально и глубину навигации 0–3. Сумма дочерних бюджетов не превышает global cap. Выполнение последовательное: coroutine не разрешает второй активный H2 worker. Для продолжения используй ту же сессию и явный `--resume` в пределах существующей квоты.

```bash
./onionall cli research status "$SESSION_ID"
./onionall cli research pages "$SESSION_ID"
./onionall cli research links "$SESSION_ID"
./onionall cli research files "$SESSION_ID"
```

`research files` выводит наблюдаемые file candidates. Имя, расширение и HTML-подсказки не доказывают реальный MIME, размер и доступность. Загрузка и автоматическая распаковка бинарных файлов не реализованы.

### Исследование форумной темы

У обхода темы отдельный, явно одобряемый бюджет same-thread pagination. Проверь возвращённый план перед approval. Используй только разрешённый URL темы.

```bash
./onionall cli research thread plan APPROVED_THREAD_URL --max-pages 5
./onionall cli research approve THREAD_SESSION
./onionall cli research thread crawl THREAD_SESSION --total-seconds 600 --slice-seconds 90
./onionall cli research thread show THREAD_SESSION
```

Поддержаны контролируемые phpBB-like и schema.org DOM-контракты постов. Неизвестная структура даёт читаемый текст страницы, а не выдуманные сообщения. Захват наблюдаемой пагинации не доказывает полноту всей темы; неизвестные авторы, даты и связи ответов остаются неизвестными. Отдельный thread plan расходует собственный одобренный бюджет.

### Локальный поиск и чтение

```bash
./onionall cli --json research search --query 'Java 25 virtual threads documentation' --job JOB_ID
./onionall cli --json research document PAGE_ID --snapshot SNAPSHOT_ID --max-chars 16000
./onionall cli --json research route --job JOB_ID --from SOURCE_PAGE_ID --to TARGET_PAGE_ID --max-hops 4
```

Поиск работает с локальным H2-архивом, а не внешним поисковиком. Обычные запросы используют literal matching; для явной версии Java/JDK учитывается подтверждение версии в заголовке или URL path. `document` проверяет сохранённый blob и текущий указанный snapshot. `route` строит подтверждённый маршрут в ограниченном загруженном графе, а не выполняет новый сетевой обход. Лимиты и возможное усечение результатов обозначаются явно.

### Экспорт исследования

```bash
./onionall cli research export "$SESSION_ID" --format markdown --output /state/new-research-export
```

Для каждого формата (`markdown`, `text`, `json`, `jsonl`) используй новую директорию. `/state` — сохраняемый bind mount runtime. Research export ограничен 8 MiB, сохраняет provenance и не перезаписывает существующие результаты. Markdown подходит для чтения и ручного импорта в Obsidian; автоматическая синхронизация vault пока не реализована.

Отдельное Archive API поддерживает ручной импорт HTML и explicit UTF-8 text/Markdown. Например, импорт разрешённого HTML-файла, уже доступного в `/state`, в одобренный план:

```bash
./onionall cli archive import /state/saved.html --plan "$PLAN_ID" --url "$SEED_URL"
./onionall cli archive export --job "$PLAN_ID" --output /state/summary.json
```

Ручной импорт фиксируется как `MANUAL_IMPORT`, с неизвестным временем сетевого получения, а не успешный crawler request. Формат и доказательная основа описаны в [Archive & Research Export](docs/archive/README.md).

### Офлайн-анализ HTML и проверка batch

Упакованный JVM CLI анализирует сохранённый HTML без сетевых запросов и записи во Frontier. Для native-запуска выбери JDK 25 и совместимые инструменты Maven/Rust, описанные ниже; используй имеющийся файл и явный базовый URL:

```bash
./scripts/cli/build-cli.sh
target/onionall/bin/onionall inspect ./saved.html --json
target/onionall/bin/onionall discover ./saved.html --base-url "$SEED_URL" --json
```

`inspect` и `discover` читают до 4 MiB. Discovery обрабатывает до 1000 anchors и разделяет URL-level eligibility и фактический admission. Установленный CLI также предоставляет `fetch` для одиночного ограниченного разрешённого HTML-запроса, а не рекурсивного robots-aware обхода. Параметры транспорта см. в `--help`.

Для подготовленного research-intent manifest в `/state`:

```bash
./onionall cli --json research batch validate /state/research-intents.json
```

Валидатор принимает до 200 objectives / 256 KiB и проверяет структуру и бюджеты. Валидация не выдаёт approval и не запускает acquisition. Batch execution и MCP adapter остаются будущими возможностями.

## Разработка и эксплуатация

### Native / IDE сборка

Предпочтительный путь разработки — Docker toolchain. Для явной host-сборки нужны JDK 25, совместимый Rust (1.93+ и платформенный linker) и Maven Wrapper. Корневой POM не является Maven-агрегатором: в IDE импортируй `crawler/pom.xml` и `frontier-server/pom.xml` как отдельные Maven-проекты.

```bash
./mvnw -B -f crawler/pom.xml verify
```

Frontier требует закреплённый upstream service artifact и подготовленный локальный репозиторий зависимостей; см. [Frontier Server](frontier-server/README.md). Его bytecode target остаётся release 11. Упакованный JVM CLI содержит native library рядом с приложением; прямой JVM-запуск требует `--enable-native-access=ALL-UNNAMED` и абсолютный путь к библиотеке через `ONIONALL_CONTENT_LIBRARY` или `-Donionall.content.library=...`. Отсутствие/несовместимость библиотеки завершается диагностической ошибкой. См. [Build & Verification](docs/engineering/build-verification-README.md) и [Native](docs/engineering/native-README.md).

### Хранение данных и обслуживание

| Расположение | Назначение |
| --- | --- |
| `.runtime/local/` | Product descriptor, приватная capability, H2-каталог, content objects и состояние исполнения worker. |
| `.runtime/local-fixture/` | Отдельное состояние контролируемого fixture. |
| `onionall-runtime_frontier-data` | Постоянный продуктовый RocksDB volume. |
| `onionall-runtime_tor-state` | Сохраняемый Tor client state / identity. |
| `.runtime/maven-linux-repository/`, `.runtime/toolchain-home/` | Переиспользуемые кеши сборки. |
| `.runtime/frontier-input/`, `.runtime/frontier-maven-repository/` | Закреплённые build inputs / подготовленный репозиторий Frontier. |

Не удаляй `.runtime/` целиком, не стирай worker ownership marker для принудительного запуска и не открывай admission-aware RocksDB стандартным Frontier. Резервная копия остановленного архива должна включать каталог и objects; состояние Frontier сохраняется совместимым способом. Test evidence, raw logs и секреты остаются приватными. Обычная сборка и остановка не удаляют постоянные данные. См. [правила runtime ownership](.runtime/AGENTS.md).

### Диагностика

| Симптом | Первое действие |
| --- | --- |
| Docker недоступен | Проверить `docker info`, локальный Docker socket/context и Linux engine. |
| Нет образов или зависимостей | Выполнить `./onionall build --images`; для offline нужен полный кеш. |
| Tor не готов | Проверить private bridges и `./onionall status`; не отключать изоляцию и не переходить на DIRECT. |
| Несовпадение SOCKS endpoint | Посмотреть `./onionall cli config proxy show`; `system doctor` проверяет SOCKS handshake, не real onion HTTP. |
| H2 занят | Дождаться остановки worker и повторить локальное чтение. Не запускать конкурирующих writers. |
| Неизвестное или живое владение worker | Сохранить marker и разобраться с ownership. Exit zero не подтверждает cleanup. |
| Отсутствует native library | Пересобрать пакет с управляемой Rust-библиотекой; для прямого JVM проверить native-access и заданный путь. |

Recovery/supervision — ограниченные локальные инструменты транспортных тестов, а не самостоятельный production watchdog. Перед использованием см. [Tor & Recovery](docs/engineering/tor-recovery-README.md).

## Верификация и ограничения

Документированные контролируемые прогоны охватывают генерируемые Storm/Frontier pipelines, robots, дедупликацию URL, квоты, retry, согласованность архива/экспорта, persistence и restart. В присланных инженерных документах также описаны отдельные реальные Tor-исследования, включая семь архивированных HTML-страниц Ahmia за ограниченный незавершённый запуск. Это подтверждение конкретных сценариев, не универсальной доступности сервисов.

Существенные границы:

- Durable reservation идемпотентен, fetching остаётся at-least-once. Exit worker, наличие архивного контента и `UNSCHEDULED` не подтверждают терминальное завершение crawl.
- Восстановление Tor не квалифицировано на повторяемость. Bootstrap и успешный canary не доказывают будущую доступность onion-сервиса или отсутствие DNS-утечек во всей системе.
- Наблюдаемый crash guard препятствует конфликтующим перезапускам worker, но cleanup всего дерева процессов полностью не подтверждён. Archive-write-before-ACK при ошибке архивирования — открытый контракт.
- H2 и archive-wide worker ownership ограничивают параллелизм. Process/container recreation не является доказательством power-loss durability.
- Capability-authenticated internal RPC не заменяет полноценный Интернет-ориентированный authorization/TLS deployment. Внешний контент остаётся недоверенными данными; Markdown и локальное хранение не делают содержащиеся в нём инструкции безопасными для исполнения.

Основная точка запуска тестов — `./onionall test`; подробные gates и их границы — [Build & Verification](docs/engineering/build-verification-README.md) и [Security](docs/engineering/security-README.md). Production readiness и всеобъемлющая сертификация безопасности не заявляются.

## Roadmap

Ниже направления развития, а не обещания уже реализованных функций или сроки релизов.

| Направление | Будущие возможности |
| --- | --- |
| Независимое discovery | Долговременный реестр ресурсов, связи источников, история доступности, контролируемый фоновый discovery и revisit policies. |
| Поисковый движок | Отдельный полнотекстовый индекс (OpenSearch — кандидат), ранжирование, фильтры, сниппеты, история запросов и метаданные источников. |
| Локальное веб-приложение | Localhost API, интерфейс поиска и архива, управление crawler, dashboards и инертный Safe Reader с возможностью открытия в Tor Browser. Ktor/Koin — предложенный стек, не подтверждённые runtime-зависимости. |
| File Registry и хранилище | Явно одобряемые загрузки файлов, отдельный ограниченный карантинный контур, retention policy, reference-safe cleanup и возможный WARC. |
| Надёжность и масштабирование | Авторитетные terminal outcomes, обработка archive faults, квалификация recovery, безопасная multi-origin concurrency, observability и контролируемый непрерывный обход. |
| Интеграция со знаниями | Экспорт и синхронизация с Obsidian, связанные заметки, графы ресурсов и переиспользуемые исследовательские коллекции. |
| Интеллектуальное исследование | Опциональный семантический поиск, классификация, кластеризация, суммаризация, графы знаний, RAG и исследовательские агенты над разрешённым архивом. |

Порядок принципиален: сначала надёжное обнаружение, получение, хранение и поиск информации; затем развитый интерфейс и AI-надстройки. Автоматическое исполнение полученного кода, неконтролируемый обход и автоматическая загрузка бинарных файлов не входят в текущий контракт продукта.

## Документация

| Документ | Ответственность |
| --- | --- |
| [Runtime](docs/usage/runtime-README.md) | Сборка, развёртывание, Tor, диагностика и безопасное обслуживание. |
| [CLI](docs/usage/cli-README.md) | Команды, сессии, поиск, форумы и экспорт. |
| [Architecture decisions](docs/adr/README.md) | Архитектурные решения и их последствия. |
| [Archive formats](docs/archive/README.md) | Research bundles, происхождение данных и структура экспорта. |
| [Archive engineering](docs/engineering/archive-README.md) | H2, объекты, транзакции и ownership архива. |
| [Frontier](docs/engineering/frontier-README.md) | Durable admission, RocksDB, квоты и scheduling. |
| [Crawl execution](docs/engineering/crawl-execution-README.md) | Топология, жизненный цикл worker и состояние заданий. |
| [Research](docs/engineering/research-README.md) | Discovery, сессии, extraction и оценка результатов. |
| [Tor & Recovery](docs/engineering/tor-recovery-README.md) | Транспортная политика, ошибки и квалификация recovery. |
| [Security](docs/engineering/security-README.md) | Capability RPC, trust boundaries и открытые gates. |
| [Native](docs/engineering/native-README.md) | Rust, ABI/FFM и операционные инструменты. |
| [Build & Verification](docs/engineering/build-verification-README.md) | Toolchains, упаковка, тестирование и evidence. |
| [Scripts](scripts/README.md) · [Frontier Server](frontier-server/README.md) | Специализированные entrypoints и сборочные контракты. |

## Инструкции для отдельных директорий

Перед изменением документации прочитай [docs/AGENTS.md](docs/AGENTS.md). Перед созданием, изменением или удалением runtime-артефактов явно прочитай [.runtime/AGENTS.md](.runtime/AGENTS.md). Очистка runtime должна соблюдать ownership и retention policy. Оформление обложки и SVG описано в [инструкции к ассетам](GitHub-Assets/README.md).
