package dev.onionall.brawler.admission;

import dev.onionall.brawler.archive.ArchiveStore;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import static dev.onionall.brawler.admission.AdmissionClient.fromRuntimeWithCapabilityFile;
import static dev.onionall.brawler.admission.FrontierCapability.token;
import static dev.onionall.brawler.admission.CrawlRuntimePreparer.write;
import static dev.onionall.brawler.admission.runtime.RuntimeDescriptor.*;

/**
 * <b>Координатор локального запуска и наблюдения обхода.</b>
 *
 * <p>Удерживает startup-lock, проверяет approval и делегирует worker;
 * Frontier остаётся владельцем расписания.
 * Runtime задаёт оператор, не удалённые метаданные.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class CrawlExecution {

    /**
     * <b>Получение и сохранение актуального состояния crawl-задания.</b>
     *
     * <p>Объединяет архивные данные, наблюдение локального worker
     * и проверенные сведения Frontier. Формирует итоговый статус,
     * сохраняет его в архиве и возвращает расширенную карту задания.
     *
     * @param archive путь к архиву заданий
     * @param id идентификатор crawl-задания
     * @param runtimeFile путь к runtime-конфигурации или {@code null}
     * @param tokenFile путь к admission capability-токену
     * @return карта задания с итоговым статусом и наблюдениями
     * @throws IOException при ошибках чтения, записи или конфигурации
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static Map<String, Object> status(
        Path archive,
        String id,
        Path runtimeFile,
        Path tokenFile
    ) throws IOException {
        return JobStatusReconciler.reconcileStatus(archive, id, runtimeFile, tokenFile);
    }

    /**
     * <b>Запускает утверждённый план под локальными блокировками.</b>
     *
     * <p>Подготавливает файлы, подтверждает admission, ожидает worker и сохраняет наблюдения. Во время живого worker H2 не открывается штатным путём.
     *
     * @param archive каталог архива
     * @param id идентификатор задания
     * @param runtimeFile runtime-дескриптор оператора
     * @param tokenFile файл capability
     * @return наблюдение выполнения с версионированным статусом
     * @throws Exception при ошибке операции или нарушении её контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static Map<String, Object> start(
        Path archive,
        String id,
        Path runtimeFile,
        Path tokenFile
    ) throws Exception {
        Map<String, Object> plan;
        try (var store = new ArchiveStore(archive)) {
            plan = store.plan(id);
        }

        if (!Boolean.TRUE.equals(plan.get("approved"))) {
            throw new IOException("Explicit plan approval is required before admission");
        }

        Map<String, Object> runtime = descriptor(runtimeFile);

        Path storm = Path.of(text(runtime, "storm_executable")).toAbsolutePath();
        Path jar   = Path.of(text(runtime, "crawler_jar")).toAbsolutePath();

        Path work  = Path.of(text(runtime, "work_directory")).toAbsolutePath().normalize().resolve(id);

        int seconds      = number(runtime, "seconds", 120, 600);
        int httpTimeout  = number(runtime, "http_timeout_ms", 20000, 30000);
        int retryMinutes = number(runtime, "retry_minutes", 120, 120);
        if (
                !Files.isRegularFile(storm) ||
                !Files.isExecutable(storm) ||
                !Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)
        ) {
            throw new IOException("Runtime requires installed Storm executable and full crawler JAR");
        }

        token(tokenFile);

        try (FileChannel owner = FileChannel.open(
                archive.toAbsolutePath().normalize().resolve("crawl-start.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
             FileLock lock = owner.tryLock()
        ) {
            if (lock == null) {
                throw new IOException("This archive already has an active local crawl start");
            }

            Path runtimeWorkerLock = archive
                                        .toAbsolutePath()
                                        .normalize()
                                        .resolve("crawl-worker.lock");
            if (!Files.exists(WorkerOwnership.marker(runtimeWorkerLock), LinkOption.NOFOLLOW_LINKS)) {
                try (var store = new ArchiveStore(archive)) {
                    if (store.hasExecutionHistory()) {
                        throw WorkerOwnership.blocked("legacy execution history lacks archive cleanup proof");
                    }
                }
            }

            try (var preparation = new WorkerOwnership.Preparation(runtimeWorkerLock, id)) {
                Path jobJar = CrawlRuntimePreparer.prepare(
                        plan,
                        runtime,
                        archive,
                        tokenFile,
                        work,
                        jar,
                        httpTimeout,
                        retryMinutes
                );

                // TODO(EXEC-002): Определить безопасное восстановление в WorkerOwnership.Preparation.
                // После hard crash между admission и запуском остаётся PREPARING/LAUNCHING
                // без cleanup proof; повтор блокируется до RPC. Нужен внешний recovery-контракт,
                // доказывающий отсутствие child; удалять ownership или обходить guard нельзя.
                Map<String, Object> session;
                try {
                    session = CrawlAdmissionService.admitWithCapabilityFile(id, plan, runtime, tokenFile);
                } catch (CrawlAdmissionService.AdmissionFailure failure) {
                    var observation = Map.<String, Object>of(
                        "admission", failure.outcome() == CrawlAdmissionService.FailureOutcome.UNKNOWN ? "UNKNOWN" : "BLOCKED",
                        "admission_outcome", failure.outcome().name(),
                        "state", failure.outcome() == CrawlAdmissionService.FailureOutcome.UNKNOWN
                            ? "ADMISSION_UNRESOLVED" : "ADMISSION_BLOCKED",
                        "session_id", id,
                        "runtime", runtimeFile.toAbsolutePath().toString(),
                        "observed_at", Instant.now().toString());
                    try {
                        write(work.resolve("admission-observation.json"), observation);
                        try (var store = new ArchiveStore(archive)) {
                            store.recordAdmission(id, observation);
                        }
                    } catch (IOException persistence) {
                        failure.addSuppressed(persistence);
                    }
                    throw failure;
                }

                // Frontier readback восстанавливает наблюдение; разрешение локального
                // повторного запуска отдельно требует подтверждённого cleanup ownership.
                write(work.resolve("admission-observation.json"), session);
                try (var store = new ArchiveStore(archive)) {
                    store.recordAdmission(id, Map.of(
                            "admission", "COMMITTED",
                            "state", "ADMITTED",
                            "session_id", id,
                            "authoritative_admission", session,
                            "runtime", runtimeFile.toAbsolutePath().toString(),
                            "observed_at", Instant.now().toString()
                    ));
                }

                Map<String, Object> result = WorkerLauncher.run(
                        archive,
                        id,
                        work,
                        storm,
                        jobJar,
                        runtimeWorkerLock,
                        seconds,
                        preparation,
                        session
                );

                try (var rpc = fromRuntimeWithCapabilityFile(runtime, tokenFile)) {
                    Map<String, Object> finalSession = rpc.command(
                            Map.of(
                                    "action", "session",
                                    "session_id", id
                            )
                    );
                    if (finalSession == null || !"SESSION_OPEN".equals(finalSession.get("outcome"))) {
                        throw new IOException("Authoritative session unavailable");
                    }
                    FrontierReadback.verifySession(finalSession, plan);
                    result.put("authoritative_admission", finalSession);
                } catch (IOException e) {
                    result.put("admission_readback_error", "AUTHORITATIVE_READBACK_UNAVAILABLE");
                }
                write(work.resolve("execution.json"), result);
                try (var store = new ArchiveStore(archive)) {
                    store.recordAdmission(id, result);
                }

                // Базовое наблюдение уже сохранено; ошибка reconciliation распространяется.
                // Следующий status заново проверяет Frontier и обновляет каталог.
                // Legacy passed/state описывают worker, а не завершение обхода.
                Map<String, Object> observed = status(archive, id, runtimeFile, tokenFile);
                if (observed.get("job_status") instanceof Map<?, ?> view) {
                    for (var entry : view.entrySet()) {
                        result.put(
                                (String) entry.getKey(),
                                entry.getValue()
                        );
                    }
                    result.put("job_status", view);
                }
                write(work.resolve("execution.json"), result);
                return result;
            }
        }
    }

    /**
     * <b>Проверяет серверную сессию через FrontierReadback.</b>
     *
     * <p>Сохраняет совместимую точку входа; проверка не резервирует URL.
     *
     * @param session идентификатор или наблюдение сессии Frontier
     * @param plan утверждённый план
     * @throws IOException при ошибке операции или нарушении её контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static void verifySession(
            Map<String, Object> session,
            Map<String, Object> plan
    ) throws IOException {
        FrontierReadback.verifySession(session, plan);
    }

    /**
     * <b>Cleanup only a launch-pinned wrapper and its identified, directly observed descendants.</b>
     *
     * @param worker наблюдение о процессе
     * @param identity идентификатор наблюдаемой записи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static void stop(
            Process worker,
            Instant identity
    ) {
        WorkerLauncher.stop(worker, identity);
    }

    /**
     * <b>Закрытый конструктор CrawlExecution.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private CrawlExecution() {
        // No instances
    }
}
