# Crawl execution — запуск, worker и состояние задания

## Product pipeline

`CrawlService` — прикладной seam для plan/approve/status/run; production execution делегирует `CrawlExecution`, а `CrawlTopology` строит единственный generated graph.

```mermaid
flowchart LR
    CLI --> Service[CrawlService]
    Service --> Execution[CrawlExecution]
    Execution --> Admission[CrawlAdmissionService]
    Admission --> Frontier[(Frontier)]
    Execution --> Worker[WorkerLauncher / CrawlWorker]
    Worker --> Spout[CapabilitySpout]
    Spout --> Partition[URLPartitionerBolt]
    Partition --> Fetch[SimpleFetcherBolt / TorProtocol]
    Fetch --> Parse[JSoupParserBolt]
    Parse --> Index[StdOutIndexer]
    Fetch --> Status[CapabilityArchiveStatusUpdaterBolt]
    Parse --> Status
    Index --> Status
    Status --> Frontier
```

`CrawlRuntimePreparer` / `CrawlResources` подготавливают job-specific resources/JAR; classpath-only filters получают действительные resources. Generated topology включает `DurableDiscoveryFilter` перед `ArchiveParseFilter`, scoped Tor-only transport и capability clients. Исторический Flux — отдельный baseline; feed, sitemap, Tika и persistent search index не являются частью этой топологии.

`CrawlAdmissionService` открывает immutable approved session, резервирует seed и сверяет committed IDs до запуска. `DurableDiscoveryFilter` резервирует обнаруженные ссылки с проверкой parent/scope/depth/budget; не выдаёт legacy outlinks в обход admission. Archive commits и status observations предшествуют соответствующим downstream операциям; Frontier scheduling не дублируется.

## Worker lifecycle

`WorkerOwnership` владеет archive-wide OS lock и additive `crawl-worker.lock.owner-v1.json`. PREPARING/LAUNCHING intent записывается до side effects; handoff привязан к run UUID, PID/start instant, local scope и ticket. Marker публикуется через forced temp/atomic move; STOPPED разрешён только при доказанной остановке наблюдаемых процессов. Live child, повреждённые, legacy или foreign markers блокируют start до RPC/resource rewrite, включая другой plan/work-directory.

`WorkerProcessIdentity` (Kotlin) — независимая проверка PID/start/scope с nullable liveness; используется Ownership, Observation, Launcher и OwnedChild. `WorkerObservation` читает journal и представляет состояние, не владеет signaling. Извлечение identity устранило цикл Ownership ↔ Observation, прежние публичные forwarding signatures сохранены.

Force-kill wrapper может освободить OS lock, оставив дочерний JVM живым. Guard предотвращает повторный запуск, но не является OS process containment. Linux full Storm crash diagnostic подтвердил неизменность resources/quota и BLOCKED restart; после TTL child остался zombie, Java liveness не подтвердила cleanup. Полный crash acceptance FAIL, автоматический reaping/whole-tree stop и migration legacy ownership не реализованы. Не удалять marker ради resume.

## Job state и completion

`JobStatus`, `JobStatusView`, `crawl.JobStatusService` объединяют живые наблюдения с авторитетным Frontier readback. CLI `crawl start/status` возвращает versioned job state, completion, basis, worker, scheduler/counts и next_attempt_at; legacy execution fields сохранены отдельно. Catalog approval не равен admission; без runtime — BLOCKED/exit 7, configured unavailable — UNKNOWN/exit 6.

- RUNNING требует живого owned process и наблюдения сервера; stopped + pending/held/future scheduled → PAUSED / INCOMPLETE. UNKNOWN liveness/readback не доказывает остановку; exit code не доказывает completion или unrecoverable job failure.
- COMPLETE/PARTIAL требуют доказанных terminal outcomes и исчерпания scheduled work. Реальный v1 не предоставляет outcome provenance, поэтому UNSCHEDULED не является успехом. Cached counts не используются как актуальные; audit ограничен 32 transitions с явной truncation.
- Resume — bounded manual, только с учётом next_attempt_at; запуск раньше due может не выполнить работу. Нет cancel/abandon API, retry-all или background production supervisor.

## Открытый archive-fault контракт

Реальная characterization installed JSoupParserBolt: успешный archive commit предшествует emission/ACK; при повреждённом blob — ERROR + ACK, fail0, нет default document/snapshot. Это подтверждённый mismatch, а не успешный fault acceptance. Согласован parent FAIL + bounded existing scheduler retry для archive fault, но реализация не подтверждена. Если observation storage недоступно, Frontier write запрещён; lease остаётся, terminal/attempt outcome неизвестен. Full generated graph archive-write-before-ACK gate остаётся NOT RUN.

## Доказательства

Controlled packaged CLI/Storm/Frontier и canonical Docker fixtures подтверждают approval, reservation, retry 503→200, redirect, archive/graph, persisted state и quota replay после restart; не доказывают completed crawl. Refactor identity: 21 targeted tests PASS, повторный full verify 469 selected, 11 skips; первое падение `CapabilityReliabilityTest` не исправлялось (возможная timing instability). Полный Linux/Tor rerun этого изменения отсутствует.
