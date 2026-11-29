# Runtime — сборка, запуск и эксплуатация

Каноническая точка входа — `./onionall` из корня репозитория. Bash-лаунчер использует общий Docker toolchain, Rust operational CLI, JVM CLI и `compose.yaml`. Frontier — отдельный authenticated server; Tor — клиент, не bridge relay.

## Сборка

Нужны Bash и работающие Docker Engine / Compose с Linux containers. На Windows используется Git Bash и Docker Desktop (`desktop-linux`). Основной target — `linux/amd64`; native ARM отдельно не квалифицирован.

```sh
./onionall build --images
./onionall test
```

Toolchain содержит JDK 25, закреплённый Maven и Rust; host Java/Maven не требуются для контейнерного пути. Maven собирает CLI и native content library, отдельно проверяется Frontier. Кеши находятся в `.runtime/`, `--clean` касается generated Maven outputs, а не runtime storage.

Для самостоятельной JVM-сборки нужны JDK 25, Maven и Rust 1.93+ с платформенным linker. `scripts/cli/build-cli.sh` создаёт `target/onionall/`. При прямом JVM запуске вне packaged launcher нужны `--enable-native-access=ALL-UNNAMED` и абсолютный путь к библиотеке через `-Donionall.content.library=...` либо `ONIONALL_CONTENT_LIBRARY`. Maven формирует `.so`/`.dll` под `target/content-native/release/`; packaged launcher использует managed library рядом с JAR. При отсутствии/несовместимости ABI операция обработки HTML завершается ошибкой.

IDEA: импортировать `crawler/pom.xml` и `frontier-server/pom.xml` отдельно с Maven JDK 25. Для Frontier сначала подготовить SHA-pinned baseline по `frontier-server/README.md`; его bytecode остаётся release 11. Подробности — [Build & Verification](../engineering/build-verification-README.md).

## Tor bridges

Получить private obfs4 bridge lines официальным способом. Файл принимает только строки `Bridge obfs4 ...` и комментарии, а не полный host torrc. `docker/tor/bridges.example.conf` содержит неработающие placeholders.

Linux, только если собственного файла ещё нет:

```sh
install -d -m 700 .secrets/tor
cp -n docker/tor/bridges.example.conf .secrets/tor/bridges.conf
chmod 600 .secrets/tor/bridges.conf
```

Заменить placeholders локальным редактором. Windows: ограничить NTFS ACL владельцем с необходимым доступом Docker Desktop. CRLF и UTF-8 BOM поддерживаются. Существующий private файл можно оставить на прежнем месте, указав абсолютный путь:

```sh
export ONIONALL_BRIDGES_FILE=/absolute/path/to/private-bridges.conf
```

Bridges монтируются read-only при запуске; generated torrc находится в private tmpfs. Не передавать строки bridges в build args, shell arguments, Git, логи или публичные отчёты. Обычная остановка не удаляет Tor identity.

## Запуск и остановка

```sh
./onionall up
./onionall status
./onionall down
```

Для контролируемого стенда без внешнего Tor:

```sh
./onionall --fixture up
./onionall --fixture status
# Выполнить fixture-команды CLI.
./onionall --fixture down
```

Не включать оба режима одновременно. Не заменять launcher произвольным `docker compose up`: он управляет профилем, readiness и one-off services.

| Сервис | Назначение |
| --- | --- |
| `frontier-init`, `frontier` | Инициализация volume и authenticated RocksDB server. |
| `tor-state-init`, `tor` | Retained Tor state и официальный Tor/obfs4 gateway (tor). |
| `socks-fixture` | Internal synthetic SOCKS responder без внешней пересылки (fixture). |
| `crawler`, `probe` | One-off CLI и диагностика (tools). |

Только Tor подключён к outbound network; crawler/Frontier/probes — internal, без опубликованных портов. Docker socket использует управляющий toolchain, не crawler. Crawler root filesystem read-only; writable executable `/tmp` нужен RocksDB JNI.

`up` ждёт readiness до 120 секунд, требует совместимый cleanup2 Storm image и сохраняет диагностику при отказе. `down` останавливает owned one-off crawlers, затем сервисы, не удаляя volumes. Повторный запуск после ошибки — только после проверки состояния.

## Диагностика

```sh
./onionall cli config proxy show
./onionall cli config proxy set --type socks5 --host tor --port 9050
./onionall cli system doctor
```

Для fixture используется `socks-fixture`; container localhost — сам контейнер, не хост. Разрешён только SOCKS5; endpoint меняется для следующего worker. Команды не меняют host DNS/proxy/VPN и не печатают capability или raw runtime descriptor.

`system doctor` проверяет SOCKS negotiation, а не Tor identity/bootstrap или доступность onion. `status` проверяет authenticated bootstrap 100%, obfs4, SOCKS и read-only Admission readiness. Crawler PREPARED означает готовность CLI/Storm, но не успешный crawl. Исторический bootstrap в логах не равен текущей connectivity.

Для отдельных контролируемых transport gates предусмотрены `scripts/security/check-tor-connectivity.sh` и `scripts/runners/run-tor-acceptance.sh` с соответствующими PowerShell wrappers. Требуются подготовленные образы, private bridges и проверенные prerequisites; см. справку текущего runner. Не считать успешный preflight полноценной проверкой recovery/crawl.

| Симптом | Что проверять |
| --- | --- |
| Docker unavailable | Доступ к работающему Engine и правильный context. |
| Bootstrap не завершён | Bridge config, obfs4 и readiness; не отключать isolation. |
| SOCKS CONNECT timeout | Фазы transport и actual consumer context; успешный canary не гарантирует recovery. |
| `ROBOTS_UNAVAILABLE` / `SCOPE_REJECTED` | Причину отказа; не расширять scope и не отключать robots. |
| H2 busy / ownership unknown | Завершение owned worker; не удалять journal и не запускать второго владельца. |

## Локальное восстановление

Только для существующего изолированного transport test project, с его точным evidence directory и exclusive operator ownership. Не запускать как универсальный production watchdog.

```sh
./onionall recover "$project" ".runtime/transport/$project"
./onionall supervise "$project" ".runtime/transport/$project"
```

Нужны подходящий fixture, private bridge file, probe JAR и совместимый Storm image. Recovery поддерживает `--detection <filename>` и `--diagnostics`. Команды возвращают JSON: 0 — успешно, 1 — blocked, 2 — неверное использование. Exclusive journal ограничивает восстановление одной попыткой; повтор без новой осознанной процедуры запрещён. После ошибки сохраняются quarantine/evidence. Точный контракт и ограничения — [Tor recovery](../engineering/tor-recovery-README.md).

## Данные и безопасное обслуживание

- `.runtime/local/` и `.runtime/local-fixture/` — отдельные runtime descriptors, token, `archive/catalog.mv.db`, `archive/objects/`, `execution/PLAN_ID/`.
- Retained production volumes: `onionall-runtime_frontier-data`, `onionall-runtime_tor-state`; fixture: `onionall-runtime-fixture_frontier-data`. Изолированные transport tests также сохраняют свои onion-state volumes.
- `/state` — retained bind mount для CLI в canonical runtime; туда можно экспортировать результаты.
- Не запускать stock Frontier поверх admission-aware DB. Не смешивать stock fixture и production state. Backup закрытого каталога включает H2 и objects; rollback должен сохранять admission CF и capability policy.
- Не применять `down -v`, массовый prune, удаление ключей, журналов и `.runtime/` как обычную очистку. Raw logs, keys, tokens и captured content остаются вне Git.

Реальный Tor, controlled fixture, JVM/ABI tests и container recreation — отдельные проверки. Успешный запуск не доказывает завершение обхода, распределённое масштабирование или production recovery.

Следующий шаг: [CLI и Research](cli-README.md).
