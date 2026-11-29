# Build & verification — воспроизводимая поставка

## Сборка и запуск

Приложение: Java 25 / Kotlin 2.3.21 (JVM target 25), Storm 3.1.0, StormCrawler 3.7.0, OkHttp 5.4.0. Frontier использует JDK25 с **--release 11**, не Java25 API. Root `pom.xml` и `crawler/pom.xml` — действующие application entrypoints с общими sources/output, не два независимых набора тестов; более поздний inventory уточняет, что root не Maven reactor. `frontier-server/pom.xml` независим.

Canonical `./onionall` запускает закреплённый Docker toolchain (`docker/toolchain/`, linux/amd64), Maven Wrapper 3.3.4 / Maven 3.10.0, Rust 1.93.0 и Python tooling. Host Java/Maven/Python не подменяют container toolchain. Build/test/images, `up/status/down/cli` используют существующий runtime/Compose (`compose.runtime.yaml`); управляющий container использует Docker socket, workers — нет. `down` сохраняет volumes и identity; clean ограничен generated outputs. ARM emulation/WSL и все варианты Windows native runtime не квалифицированы.

Thin CLI через `scripts/cli/build-cli.sh` использует pinned wrapper, packaged native libraries и dependency classpath. Windows long classpath обрабатывается Java argument files; Git Bash JAVA_HOME с Windows paths/пробелами, UTF-8 redirect и DLL path исправлены. Wrapper bootstrap требует distribution download при пустом cache; offline Maven не устраняет эту предпосылку.

## Frontier artifact

Вход — точный URLFrontier 2.4 service JAR из pinned image, не одноимённый Maven Central artifact. SHA-256:

`ff1b774bf81343234e6f34878f8b7c9a826371b3e305e96bf0e204895e3562df`

`frontier-server/build-support/FrontierBuild.java prepare` проверяет hash, подготавливает filtered local file repository, исключает заменённые service classes; retained entries проверяются byte-for-byte. Maven/Bash overlay на исходном артефакте проверены на бинарную эквивалентность. Нужен подготовленный Maven cache; hash mismatch блокирует build. Storm cleanup patches (`docker/storm-lifecycle/`) устраняют Nimbus metadata-before-commit и interruption active I/O при shutdown; baseline/patched lock/drain probes подтверждены, pins сохранены.

## Верификация

`scripts/runners/verify.py` — cross-platform entrypoint, отдельные process suites и fresh result/log evidence; все семь Frontier drivers запускаются через Maven, shell builder и verifier. Ошибки/отсутствующие prerequisites/skips не подменяются PASS. `--links-only` проверяет локальные Markdown file links, не fragments или prose references.

Основные команды из корня (с JDK25, подготовленным pin/cache и соответствующими native tools):

```sh
mvn -B verify
mvn -B -f crawler/pom.xml verify
mvn -B -f frontier-server/pom.xml verify
python -B scripts/runners/verify.py --links-only
./onionall build
./onionall test
```

Не запускать одновременно сборки, использующие общий target, или rebuild пока workers используют artifacts. Реальный product E2E — `test/admission/canonical_e2e.py` через portable workflow, отдельные fault/crash gates — verify workflow. Component fixtures, mocked Docker и local SOCKS не равны external Tor.

## Доказательства и открытая приёмка

- [Linux portable CI](https://github.com/CallesnikovProduction/onionall-github-mirror/actions/runs/46051847568): actual Docker build, 444 JVM / 7 Frontier / 43 tooling, durable research session, 3 pages depth 0/1/2, 9 edges, 5 reservations, 6 HTTP requests, 503→200 и 302. Recreate сохранил archive/graph/Frontier и exports; PAUSED/INCOMPLETE, real Tor NOT RUN.
- [Version-specific search Docker gate](https://github.com/CallesnikovProduction/onionall-github-mirror/actions/runs/46054294481/attempts/2): 458 JVM / 7 Frontier / 46 tooling; обе версии получены, нужная выбрана и readback сохранён после recreate. Это отдельный exact-revision fixture.
- Последний описанный main Archive verify (28.11): 470 selected, 0 failures/errors, 11 platform skips. Не суммировать counts root/crawler или старых ревизий. Skips относятся к POSIX/symlink/ACL; общий Windows native и Linux/container proof различаются.
- Normal portable CI PASS не закрывает archive-write fault, full Storm crash, auth-negative deployment или повторяемую Tor recovery. Полный verifier исторически сохраняет NOT RUN/FAIL для незакрытых gates. Container recreation на одном host не доказывает host/disk/power-loss recovery.

Logs/raw artifacts остаются в `.runtime`; хранить отдельно от исходников. Актуальность результатов всегда привязана к tested revision; новые изменения требуют своего gate.
