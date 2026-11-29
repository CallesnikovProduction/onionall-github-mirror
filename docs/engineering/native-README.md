# Native — Rust content engine и операционные инструменты

## JVM ↔ Rust content boundary

`src/main/kotlin/dev/onionall/brawler/archive/NativeContent.kt` вызывает Rust crate `src/native/content/` через Java 25 FFM. JVM сохраняет Jsoup DOM, charset recovery, DOM/post boundaries, URL/scope policy, provenance, BlobStore и H2. Rust выполняет пакетную text normalization и Markdown rendering для страницы, сообщений, цитат и авторов; старый `ArchiveHtmlMarkdown.kt` удалён.

Единственный C ABI symbol `onionall_content_render_v1`, versioned OCM1/OCT1 little-endian frames, i32 length/capacity. JVM владеет confined arena и отдельными buffers на вызов; Rust освобождает temporary allocations, проверяет overflow/overlap и ловит unwind. Unsafe ограничен двумя ABI blocks (read-only input slice и копирование initialized output); core не использует unsafe. Library binding lazy/synchronized, absolute explicit path из packaged manifest; failure cached, несовместимый/отсутствующий native binary вызывает диагностический отказ. Fatal native crash/OOM остаётся JVM crash, это не process sandbox.

## Bounds и исправления

HTML ≤128 KiB, Markdown depth ≤128, 131 072 UTF-16 units на представление, frame ≤2 MiB. При превышении общего frame batch делится с сохранением порядка/результатов; прежние 256 columns/4096 rows отсечки заменены оценкой actual output budget. Опасный inline code экранируется; самостоятельные fenced code blocks сохраняются. Исправлены CR/list nesting и Markdown link-boundary defects, скрытые nodes исключаются, truncation не ломает surrogate/escape.

Research переиспользует проверенный snapshot/DOM, исключает redundant blob reads/SQL reads. Для `research export` типовой путь сократился с 4 DOM parses/5 blob reads/6 SQL detail reads до 1/2/3. Это оптимизация локального processing, не изменение Frontier или Tor.

## Измерения и доказательства

Дифференциальная проверка 622 случаев против JVM oracle включает Unicode, malformed bytes, charset, tables, nested code, quotes, links и bounds; известные расхождения связаны с intentional escaping и depth truncation. Synthetic Linux JDK25/H2 benchmark, median 5 warm runs: export 100 pages 1869→1104 ms; results 100 pages 1140→1149 ms (ускорения нет). JVM allocation на export 965→551 MB. Высокая вариативность cold runs; не переносить цифры на реальные Tor workloads.

Linux Docker native build/lint/test, ABI mutation fixtures, CLI load/readback и Windows FFM DLL load подтверждены. Более поздняя Windows запись (27.11) сообщает Rust 28/28 по трём crates, fmt и Clippy PASS; OpenPGP path handling исправлен. Никаких гарантий против fatal native fault или hostile library path.

## Операционные crates

- `scripts/recovery/`: локальные bounded recovery/supervision controllers (см. [Tor recovery](tor-recovery-README.md)).
- `scripts/tooling/`: `runtime.rs` реализует canonical `up/status/down/cli`; `candidate.rs` — offline Tor candidate verifier; `process.rs` — bounded wait/reaping owned child processes. Заменены `scripts/runners/runtime.py` и `scripts/security/verify_tor_candidate.py`.

Docker toolchain закрепляет Rust 1.93.0 для сборки. Maven/CLI package сохраняют native library manifest и existing interfaces; Windows DLL/classpath/UTF-8/Git Bash path handling проверены. Python verifier/test harnesses и Tor entrypoint/health/state-init сохранены: полная Python→Rust миграция не проводилась. Runtime Docker CLI reaping не доказывает завершение daemon-side job; concurrent starts требуют координации.
