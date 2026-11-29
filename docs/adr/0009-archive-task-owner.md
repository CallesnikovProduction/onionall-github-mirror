# ADR 0009: единственный owner для локальных архивных задач

Статус: ограниченный функциональный срез. Полный service-owned crawl пока не реализован.

## Контекст и решение

CLI и Storm сейчас открывают embedded H2 в разных процессах по очереди. Постоянный
ArchiveStore в daemon несовместим с текущими ArchiveParseFilter и status updater.
Поэтому `owner` принимает только `ARCHIVE_DOCUMENT`: чтение существующей страницы
с проверкой закреплённого snapshot, без admission, fetch, retry или изменения scope.
Frontier остаётся единственным URL scheduler. Прежний crawl-путь не меняется.

`owner --port 0 --token-file FILE serve` запускается отдельным foreground-процессом.
Он держит один ArchiveStore до остановки. Клиенты `submit/status/wait/cancel/result/resume`
подключаются к выведенному loopback-порту с capability из operator-owned файла
(64 hex-символа; на Unix права 600, group/other permissions отклоняются). Windows ACL
и родительский каталог должны контролироваться оператором; автоматическая проверка
Windows ACL пока не реализована, межпользовательская изоляция Windows не заявляется.
Никакого автоматического detached spawn или
переиспользования PID markers. Закрытие клиента и истечение `wait` не отменяют задачу.
Запросы — length-prefixed strict JSON до 16 KiB, общий deadline чтения frame 3 s;
ответы до 128 KiB. `stop` подтверждает только stop_requested; завершение доказывается
выходом процесса и освобождением H2, не одним ACK.
Вход не принимает пути архива, исполняемые команды, произвольные PID, scope и epochs.
Один последовательный renderer, максимум 32 retained tasks, результат до 64 KiB/task.

## Durable contract

Один документ `kind=archive-document-owner-v1` в существующей `research_sessions_v1`
хранит registry и результаты. Он занимает одну из общих 100 research-записей;
новых таблиц и изменений public ArchiveStore signatures нет. Непрозрачный key
до 80 ASCII-символов закрепляет page/snapshot/job/operation-version. Версия плана,
если её нет в исходной проекции, остаётся null. Повтор того же
payload возвращает прежний task ID; конфликт отклоняется. Acceptance коммитится
одним existing revision CAS до ACK. Отдельных task/index commits нет.

```mermaid
stateDiagram-v2
    [*] --> ACCEPTED: commit before ACK
    ACCEPTED --> RUNNING: owner epoch + attempt
    ACCEPTED --> CANCELLED
    RUNNING --> COMPLETED: verified pinned document committed
    RUNNING --> FAILED: read or bound failure
    RUNNING --> CANCELLED: fence result publication
    RUNNING --> PAUSED: owner restart / outcome unknown
    PAUSED --> ACCEPTED: explicit resume of pure readback
    PAUSED --> CANCELLED
```

Owner проверяет registry revision перед CAS, worker callback — epoch/attempt/state
под тем же monitor перед result commit. Отмена не допускает поздней публикации;
чистое локальное/native чтение может закончиться и быть отброшено. Shutdown ждёт
5 s; при живой операции H2 не закрывается из-под неё. Native fault всё ещё может
завершить JVM. После перезапуска ACCEPTED выполняется, RUNNING становится PAUSED,
а не выдуманным успехом. Результат явно `UNTRUSTED_SOURCE_DATA`; completion относится
только к архивной операции, `crawl_completed_verified=false`.

## Границы и откат

Это не migration crawler callbacks и не C200. Для полной интеграции нужны bounded
authenticated worker→owner persistence adapters: approval, snapshot commit и failure
observation до Frontier ACK, с epoch fencing на каждой mutation. Пока обычный CLI
при занятом owner H2 получает busy, а задачи crawl через owner не принимаются.
PID namespace переход не переносит authority: owner не хранит и не сигналит worker
PID. Реальный restart в другой namespace, контейнерный recreate и crash в fetch /
между archive commit и Frontier ACK требуют отдельных наблюдаемых прогонов.

Откат: остановить owner штатным `stop`, дождаться завершения процесса и закрытия H2;
сохранить закрытый каталог вместе с objects, затем вернуть прежнюю сборку. Новые
задачи перед откатом не отправлять. Старые binaries не различают owner registry
и M6 session: не передавать им его служебный ID. Schema v2 и прежние архивные
страницы остаются совместимыми; registry не удалять и ownership не сбрасывать.
