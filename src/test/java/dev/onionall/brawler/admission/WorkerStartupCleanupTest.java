package dev.onionall.brawler.admission;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * <b>Проверяет cleanup реальных локальных процессов посреди запуска.</b>
 *
 * <p>Не запускает Storm, Tor или сетевую инфраструктуру.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class WorkerStartupCleanupTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void failedRunningPublicationStopsTheCreatedChildBeforeReturning() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path lock = root.resolve("worker.lock"), ready = root.resolve("ready.json");
        var pid = new AtomicReference<Number>();
        var birth = new AtomicReference<String>();
        IOException original = new IOException("fixture RUNNING publication failure");
        var thrown = assertThrows(IOException.class, () -> CrawlWorker.run(args(root, lock, ready), (path, value) -> {
            assertEquals("RUNNING", value.get("phase"));
            pid.set((Number) value.get("child_pid"));
            birth.set((String) value.get("child_start"));
            assertEquals(Boolean.TRUE, WorkerProcessIdentity.alive(pid.get(), birth.get()));
            throw original;
        }));
        assertSame(original, thrown);
        assertFalse("Readiness must not precede RUNNING publication", Files.exists(ready));
        assertEquals(Boolean.FALSE, WorkerProcessIdentity.alive(pid.get(), birth.get()));
        var stopped = WorkerOwnership.read(lock);
        assertEquals("STOPPED", stopped.get("phase"));
        assertEquals(Boolean.TRUE, stopped.get("cleanup_confirmed"));
        CrawlWorker.requireAvailable(lock);
    }

    @Test public void failedCleanupPublicationKeepsOriginalFailureAndBlocksRestart() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path lock = root.resolve("worker.lock"), ready = root.resolve("ready.json");
        var pid = new AtomicReference<Number>();
        var birth = new AtomicReference<String>();
        IOException original = new IOException("fixture RUNNING publication failure");
        var thrown = assertThrows(IOException.class, () -> CrawlWorker.run(args(root, lock, ready), (path, value) -> {
            pid.set((Number) value.get("child_pid"));
            birth.set((String) value.get("child_start"));
            assertEquals(Boolean.TRUE, WorkerProcessIdentity.alive(pid.get(), birth.get()));
            Path marker = WorkerOwnership.marker(path);
            Files.move(marker, marker.resolveSibling("original-owner-marker.json"));
            Files.createDirectory(marker);
            Files.writeString(marker.resolve("fixture"), "nonempty destination");
            throw original;
        }));
        assertSame(original, thrown);
        assertTrue("Cleanup publication failure must be suppressed, not lost",
            Arrays.stream(thrown.getSuppressed()).anyMatch(IOException.class::isInstance));
        assertFalse(Files.exists(ready));
        assertEquals(Boolean.FALSE, WorkerProcessIdentity.alive(pid.get(), birth.get()));
        assertThrows(IOException.class, () -> CrawlWorker.requireAvailable(lock));
    }

    @Test public void malformedReadinessStopsTheWrapperAndLeavesUnprovedOwnershipBlocked() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path lock = root.resolve("worker.lock"), ready = root.resolve("ready.json");
        Path log = root.resolve("fixture.log"), identity = root.resolve("fixture-process.json");
        var command = CrawlWorkerTest.java(root, BadReadiness.class.getName(), ready.toString(), identity.toString());
        try (var preparation = new WorkerOwnership.Preparation(lock)) {
            assertThrows(JsonProcessingException.class, () -> WorkerLauncher.launch(
                builder(command, log), root, "fixture", root, lock, 10, preparation, Map.of(), ready, log));
        }
        var process = new ObjectMapper().readTree(identity.toFile());
        assertEquals(Boolean.FALSE, WorkerProcessIdentity.alive(process.path("pid").longValue(),
            process.path("birth").asText()));
        assertEquals("LAUNCHING", WorkerOwnership.read(lock).get("phase"));
        assertThrows(IOException.class, () -> CrawlWorker.requireAvailable(lock));
    }

    @Test public void failedExecutionWriteStopsActualWrapperAndItsObservedChild() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path lock = root.resolve("worker.lock"), ready = root.resolve("ready.json");
        Path log = root.resolve("fixture.log");
        Files.createDirectory(root.resolve("execution.json"));
        Files.writeString(root.resolve("execution.json/fixture"), "nonempty destination");
        var command = CrawlWorkerTest.java(root, CrawlWorker.class.getName(), args(root, lock, ready));
        try (var preparation = new WorkerOwnership.Preparation(lock)) {
            assertThrows(IOException.class, () -> WorkerLauncher.launch(
                builder(command, log), root, "fixture", root, lock, 10, preparation, Map.of(), ready, log));
        }
        var observation = new ObjectMapper().readTree(ready.toFile());
        var ownership = WorkerOwnership.read(lock);
        assertEquals(Boolean.FALSE, WorkerProcessIdentity.alive(observation.path("owner_pid").longValue(),
            ownership.get("owner_start")));
        long childPid = observation.path("worker_pid").longValue();
        String childStart = observation.path("worker_start_instant").asText();
        if (Boolean.TRUE.equals(WorkerProcessIdentity.alive(childPid, childStart))) {
            var child = ProcessHandle.of(childPid);
            if (child.isPresent() && Boolean.TRUE.equals(WorkerProcessIdentity.alive(childPid, childStart))) {
                child.orElseThrow().onExit().get(5, TimeUnit.SECONDS);
            }
        }
        assertEquals(Boolean.FALSE, WorkerProcessIdentity.alive(childPid, childStart));
        assertEquals("nonempty destination", Files.readString(root.resolve("execution.json/fixture")));
        assertFalse("A failed pre-wait write must not create an H2 catalog", Files.exists(root.resolve("catalog.mv.db")));
    }

    /**
     * <b>Формирует аргументы wrapper с ограниченным локальным child.</b>
     *
     * @param root каталог временных файлов
     * @param lock локальная блокировка
     * @param ready ожидаемая отметка готовности
     * @return аргументы публичного входа CrawlWorker
     * @throws IOException если файл аргументов не удалось создать
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static String[] args(Path root, Path lock, Path ready) throws IOException {
        var command = new ArrayList<>(List.of(lock.toString(), ready.toString(), "30"));
        command.addAll(CrawlWorkerTest.java(root, CrawlWorkerTest.Fixture.class.getName(), "30000"));
        return command.toArray(String[]::new);
    }

    /**
     * <b>Направляет вывод локального fixture во временный файл.</b>
     *
     * @param command команда fixture
     * @param log путь вывода
     * @return подготовленный ProcessBuilder
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static ProcessBuilder builder(List<String> command, Path log) {
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
    }

    /**
     * <b>Локальный wrapper с испорченным readiness.</b>
     *
     * <p>Фиксирует собственную идентичность для проверки остановки и не создаёт child.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static final class BadReadiness {
        public static void main(String[] args) throws Exception {
            Path ready = Path.of(args[0]);
            var current = ProcessHandle.current();
            new ObjectMapper().writeValue(Path.of(args[1]).toFile(), Map.of(
                "pid", current.pid(), "birth", current.info().startInstant().orElseThrow().toString()));
            Path partial = Files.createTempFile(ready.getParent(), "bad-readiness-", ".tmp");
            Files.writeString(partial, "{");
            Files.move(partial, ready, StandardCopyOption.ATOMIC_MOVE);
            Thread.sleep(30_000);
        }
    }
}
