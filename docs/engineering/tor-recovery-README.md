# Tor transport & recovery — сетевой контур

## Tor-only transport

`src/main/kotlin/dev/onionall/brawler/tor/`: `TorProtocol`, `TorPolicy`, `TorScopeFilter`. Fixed SOCKS5 endpoint разрешается один раз до numeric gateway address, onion destination передаётся unresolved (ATYP 3). Это устраняет повторное разрешение gateway native JDK SOCKS. Новый gateway IP требует новой protocol/JVM конфигурации; restart того же container не равен recreation.

Валидация v3 checksum/version, canonical URL, scheme/port/userinfo, allowed hosts и metadata выполняется до сетевого вызова. Strict TLS/hostname verification, ограниченные body/deadlines, no automatic redirect/retry, zero idle connections. Redirect проверяется до передачи в crawler pipeline; прямой DNS и DIRECT fallback запрещены.

Robots fail-closed: успешно полученный HTTP200 rules document допускается к parsing; unavailable/malformed/redirect не превращается в ALLOW_ALL. Per-origin single-flight устранил глобальный head-of-line blocking: cache FIFO 16, monotonic TTL 10 минут от завершения load, неуспешные загрузки не кешируются. Terminal/idempotent cleanup отменяет зарегистрированные calls, освобождает dispatcher/connections, запрещает late cache publication.

Независимая граница — internal-only crawler network, egress через Tor gateway; capability traffic не публикуется наружу. Bootstrap100 и wire fixtures сами по себе не доказывают отсутствие system-wide DNS leaks или безопасность hostile host.

## Recovery

Rust crate `scripts/recovery/` заменил Python gateway recovery/supervision controllers (cutover 23.11). Recovery ограничена одним qualifying transport incident и одним exclusive journal, без повторных restart loops. Проверяет точную принадлежность Compose project/container, останавливает или возобновляет только принадлежащих ему consumers, проверяет тот же gateway ID и восстановление настоящего SOCKS/HTTP readiness до resume. При ошибке сохраняется quarantine; persistent volumes/identity не удаляются.

Supervisor ограничен двумя finite batches и одним recovery; следующий batch использует свежие transport/cache state и прежний Frontier без reseeding. Неподходящий exit 2 больше не классифицируется как transport failure. Journal replay после crash не реализован, существующий journal блокирует implicit continuation. Это локальный fixture-oriented контур, не distributed production supervisor.

## Что доказано

- Синтетические actual Storm/SOCKS/Frontier fixtures подтвердили persisted fetch error, stored-date retry без reseed, восстановление pending URL, lease redelivery и terminal characterization. В terminal tombstone отсутствует исходная причина.
- Rust CLI replay, 12 recovery unit tests, реальный disposable Compose restart/resume и отказ повторного запуска прошли через общий Docker toolchain. Live Tor recovery не проверялась этим переносом.
- Реальные Tor-инциденты неоднородны: после service/gateway restart несколько независимых клиентов могли зависать до HTTP; некоторые normal restart восстановили поток, другие нет. Cold replacement / namespace attribution не доказаны. Позднейший реальный crawl не подтверждает воспроизводимую recovery.

## Открытые границы

Полная repeatable Tor restart acceptance не закрыта; точная внешняя причина CONNECT failures неизвестна. Live-worker pause/resume, distributed supervision, process-tree containment и power-loss recovery не доказаны.

Не завершены exhaustive metadata/config alias audit, independent v3 vectors, actual partial-prepare/shutdown ProtocolFactory ownership, gateway IP replacement gate, TLS/HTTP2/auth follow-ups, aggregate header bounds и полная SOCKS/TLS error taxonomy. Generic exception metadata иногда не сохраняет точную transport category; UNKNOWN предпочтительнее выдуманного timeout. Circuit isolation per request, pooling и split timeout tuning отложены без измеренного требования. Не расширять timeouts или включать DIRECT ради PASS.
