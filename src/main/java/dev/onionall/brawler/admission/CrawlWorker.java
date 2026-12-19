package dev.onionall.brawler.admission;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.util.*;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * <b>Дочерний владелец локального execution lease и deadline.</b>
 *
 * <p>Удерживает archive-lock после завершения CLI. Это локальная защита процессов, а не распределённая блокировка или scheduler.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class CrawlWorker {

    /**
     * <b>Закрытый конструктор CrawlWorker.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private CrawlWorker() {
    }

    /**
     * <b>Запускает ограниченный worker под execution lease.</b>
     *
     * <p>Проверяет handoff, публикует readiness после lock и запуска child; сохраняет cleanup-наблюдение при завершении.
     *
     * @param args аргументы запуска wrapper
     * @throws Exception при ошибке операции или нарушении её контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static void main(String[] args) throws Exception {
        int exit = run(args, WorkerOwnership::publish);
        if (exit != 0) {
            System.exit(exit);
        }
    }

    /**
     * <b>Публикация наблюдения о запущенном дочернем процессе.</b>
     *
     * <p>Не создаёт процесс и не подтверждает его остановку.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @FunctionalInterface
    interface RunningPublication {
        /**
         * <b>Сохраняет наблюдение RUNNING для переданного владения.</b>
         *
         * @param lock блокировка владельца
         * @param value записываемое наблюдение
         * @throws IOException если наблюдение не удалось сохранить
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        void publish(Path lock, Map<String, Object> value) throws IOException;
    }

    /**
     * <b>Исполняет вход wrapper без завершения вызывающей JVM.</b>
     *
     * <p>Фиксирует владение и возвращает exit code локального процесса.
     * Восстановление существующих записей не выполняет.
     *
     * @param args аргументы wrapper
     * @param runningPublication способ публикации RUNNING
     * @return код завершения child или 124 по достижении deadline
     * @throws Exception если запуск, наблюдение или cleanup не завершились
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static int run(String[] args, RunningPublication runningPublication) throws Exception {
        if (args.length < 4) {
            throw new IllegalArgumentException("worker lock, readiness path, deadline and command required");
        }
        Path lockPath = Path.of(args[0]), ready = Path.of(args[1]);
        int seconds = Integer.parseInt(args[2]);
        if (seconds < 1 || seconds > 690 || Files.exists(ready, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid worker deadline/readiness marker");
        }
        boolean fresh;
        FileChannel opened;
        try {
            opened = FileChannel.open(lockPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
            fresh = true;
        } catch (FileAlreadyExistsException e) {
            opened = FileChannel.open(lockPath, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            fresh = false;
        }
        try (FileChannel owner = opened;
            FileLock lock = owner.tryLock()) {
            if (lock == null) {
                throw new IOException("A bounded worker still owns this archive");
            }
            Map<String, Object> ownership = WorkerOwnership.claim(lockPath, fresh,
                System.getenv(WorkerOwnership.HANDOFF));
            ProcessBuilder launcher = new ProcessBuilder(Arrays.copyOfRange(args, 3, args.length)).inheritIO();
            launcher.environment().remove(WorkerOwnership.HANDOFF);
            try (OwnedChild child = new OwnedChild(lockPath, ownership)) {
                Process worker = child.start(launcher, runningPublication, ready);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
                while (worker.isAlive() && System.nanoTime() < until) {
                    child.observe();
                    worker.waitFor(25, TimeUnit.MILLISECONDS);
                }
                return worker.isAlive() ? 124 : worker.exitValue();
            }
        }
    }

    /**
     * <b>Probe never creates legacy files and never equates a released lock with cleanup.</b>
     *
     * @param path путь к данным
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static void requireAvailable(Path path) throws IOException {
        WorkerOwnership.requireAvailable(path);
    }

    /**
     * <b>Владелец дочернего процесса и наблюдённых descendants.</b>
     *
     * <p>Публикует cleanup только по подтверждённым идентичностям; UNKNOWN блокирует повторный запуск.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static final class OwnedChild implements AutoCloseable {

        /**
         * <b>Дочерний процесс.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private Process process;

        /**
         * <b>Резервная остановка при штатном завершении JVM.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final Thread shutdown = new Thread(this::finishOnShutdown, "onionall-worker-stop");

        /**
         * <b>Признак успешной регистрации shutdown hook.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private boolean shutdownRegistered;

        /**
         * <b>Блокировка владельца.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final Path lock;

        /**
         * <b>Передаваемое значение.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final Map<String, Object> value;

        /**
         * <b>Известные дочерние процессы.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final Map<Long, Instant> descendants = new HashMap<>();

        /**
         * <b>Процессы с неподтверждённой идентичностью.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final Set<Long> unidentified = new HashSet<>();

        /**
         * <b>Результат проверки идентичности процессов; признак завершения.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private boolean identities, finished;

        /**
         * <b>Создание экземпляра OwnedChild.</b>
         *
         * @param lock блокировка владельца
         * @param value исходное наблюдение ownership
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        OwnedChild(Path lock, Map<String, Object> value) {
            this.lock = lock;
            this.value = value;
        }

        /**
         * <b>Создаёт child и затем публикует RUNNING.</b>
         *
         * <p>Регистрирует hook до создания процесса. Закрытие scope или hook не
         * могут пройти между созданием процесса и сохранением его идентичности.
         *
         * @param launcher подготовленный локальный запуск
         * @param runningPublication запись работающего процесса
         * @param ready ожидаемый файл готовности
         * @return непосредственно созданный дочерний процесс
         * @throws IOException если запуск или публикация не удались
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        synchronized Process start(ProcessBuilder launcher, RunningPublication runningPublication, Path ready) throws IOException {
            Runtime.getRuntime().addShutdownHook(shutdown);
            shutdownRegistered = true;
            process = launcher.start();
            value.put("child_created", true);
            value.put("child_pid", process.pid());
            value.put("child_start", process.info().startInstant().map(Instant::toString).orElse(null));
            identities = value.get("child_start") != null;
            observe();
            value.put("phase", "RUNNING");
            runningPublication.publish(lock, value);
            // Unique marker is published only after both OS lock and actual child exist.
            Path partial = Files.createTempFile(ready.getParent(), ".ready-", ".tmp");
            try {
                Map<String, Object> readiness = new LinkedHashMap<>();
                readiness.put("owner_pid", ProcessHandle.current().pid());
                readiness.put("worker_pid", process.pid());
                readiness.put("worker_start_instant", value.get("child_start"));
                Files.write(partial, new ObjectMapper().writeValueAsBytes(readiness));
                Files.move(partial, ready, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(partial);
            }
            return process;
        }

        /**
         * <b>Закрывает владение и удаляет зарегистрированный hook.</b>
         *
         * <p>Ошибка cleanup передаётся вызывающему scope как основная или
         * suppressed ошибка; оставшееся непроверенным владение не снимается.
         *
         * @throws IOException если наблюдение cleanup не удалось сохранить
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Override public void close() throws IOException {
            try {
                finish();
            } finally {
                if (shutdownRegistered) {
                    try {
                        Runtime.getRuntime().removeShutdownHook(shutdown);
                    } catch (IllegalStateException shuttingDown) {
                        // The VM is already running hooks; finish() is serialized.
                    }
                }
            }
        }

        /**
         * <b>Выполняет тот же cleanup при остановке JVM.</b>
         *
         * <p>При ошибке не подменяет ownership подтверждением остановки.
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private void finishOnShutdown() {
            try {
                finish();
            } catch (IOException | RuntimeException failure) {
                System.err.println("Worker cleanup proof unavailable; restart remains BLOCKED");
            }
        }

        /**
         * <b>Запоминает идентичности наблюдённых descendants.</b>
         *
         * <p>Отсутствующий start instant сохраняется отдельно и не разрешает сигнал.
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        synchronized void observe() {
            if (!process.isAlive()) {
                return;
            }
            process.descendants().forEach(p -> {
                var start = p.info().startInstant();
                if (start.isEmpty()) {
                    unidentified.add(p.pid());
                } else {
                    descendants.putIfAbsent(p.pid(), start.get());
                }
            });
        }

        /**
         * <b>Проверяет отсутствие подтверждённой остановки процесса.</b>
         *
         * <p>Неопределённая идентичность консервативно считается возможным живым процессом.
         *
         * @param pid идентификатор процесса
         * @param start ожидаемое время запуска
         * @return нужно ли продолжать ожидание
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private boolean alive(long pid, Instant start) {
            return !Boolean.FALSE.equals(WorkerProcessIdentity.alive(pid, start.toString()));
        }

        /**
         * <b>Завершает child и подтверждённые descendants.</b>
         *
         * <p>Проверяет start instant на том же handle; неизвестным PID сигнал не посылается.
         *
         * @param force требуется ли принудительный сигнал
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private void terminate(boolean force) {
            try {
                descendants.forEach((pid, start) -> {
                    ProcessHandle.of(pid).ifPresent(p -> {
                        // Check and act on the SAME Java handle, never look up a PID again after validation.
                        if (p.info().startInstant().filter(start::equals).isPresent() && p.isAlive()) {
                            if (force) {
                                p.destroyForcibly();
                            } else {
                                p.destroy();
                            }
                        }
                    });
                });
            } finally {
                // Process is the object returned by our own ProcessBuilder, never a lookup from metadata.
                if (process.isAlive()) {
                    if (force) {
                        process.destroyForcibly();
                    } else {
                        process.destroy();
                    }
                }
            }
        }

        /**
         * <b>Проверяет оставшиеся неизвестные PID.</b>
         *
         * <p>Только отсутствие PID снимает неопределённость наблюдения.
         *
         * @return есть ли ещё неизвестный живой процесс
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private boolean unverifiedProcessPresent() {
            // Missing identity NEVER permits a signal. Only complete PID absence can
            // discharge this observation; a live reused PID conservatively blocks.
            return unidentified.stream().anyMatch(pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive)
                .orElse(false));
        }

        /**
         * <b>Завершает child и публикует cleanup-наблюдение.</b>
         *
         * <p>Операция синхронизирована и идемпотентна после публикации. При неопределённости сохраняет UNKNOWN; interrupt flag восстанавливается.
         *
         * @throws IOException если финальное наблюдение не удалось сохранить
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private synchronized void finish() throws IOException {
            if (finished || process == null) {
                return;
            }
            boolean interrupted = Thread.interrupted();
            boolean stopped = false;
            try {
                try {
                    observe();
                } finally {
                    terminate(false);
                }
                try {
                    process.waitFor(5, TimeUnit.SECONDS);
                    terminate(true);
                    process.waitFor(5, TimeUnit.SECONDS);
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while ((unverifiedProcessPresent() || descendants.entrySet().stream()
                        .anyMatch(e -> alive(e.getKey(), e.getValue()))) && System.nanoTime() < until) {
                        Thread.sleep(25);
                    }
                    stopped = identities && !unverifiedProcessPresent() && !process.isAlive() && descendants.entrySet()
                        .stream().noneMatch(e -> alive(e.getKey(), e.getValue()));
                } catch (InterruptedException e) {
                    interrupted = true;
                    terminate(true);
                }
                value.put("phase", stopped ? "STOPPED" : "UNKNOWN");
                value.put("cleanup_confirmed", stopped);
                value.put("identities_verified", identities);
                value.put("observed_descendant_count", descendants.size());
                value.put("unidentified_descendant_count", unidentified.size());
                if (!process.isAlive()) {
                    value.put("exit_code", process.exitValue());
                }
                value.put("observed_at", Instant.now().toString());
                WorkerOwnership.publish(lock, value);
                finished = true;
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
