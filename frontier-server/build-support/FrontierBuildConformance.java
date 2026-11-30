// SPDX-License-Identifier: Apache-2.0
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>Проверяет контракты сборочного инструмента FrontierBuild.</b>
 *
 * <p>Автономный conformance-тест, проверяющий валидацию
 * аргументов, обработку кодов завершения, прерывание
 * управляющего потока и остановку непосредственного
 * дочернего процесса JVM.</p>
 *
 * <p>Использует только средства JDK. Не проверяет серверный
 * API, RocksDB, Admission или работу crawler.</p>
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.1 Sol
 */
public final class FrontierBuildConformance {

    /**
     * <b>Проверяет обязательный тестовый инвариант.</b>
     *
     * <p>Выбрасывает AssertionError при ложном условии
     * независимо от флага JVM -ea. Не выполняет сборочные
     * операции и не обрабатывает возникшую ошибку.</p>
     *
     * @param condition проверяемое условие
     * @param message описание нарушения
     */
    private static void check(
            boolean condition,
            String message
    ) {
        if (!condition) throw new AssertionError(message);
    }

    /**
     * <b>Проверяет отклонение некорректных аргументов FrontierBuild.</b>
     *
     * <p>Передаёт точке входа неполные и избыточные наборы
     * аргументов, пустой массив и неизвестную команду.
     * Проверяет типы исключений и префиксы сообщений.</p>
     *
     * <p>Не проверяет успешные сборочные операции
     * или состояние файловой системы после отказа.</p>
     *
     * @throws Exception при неожиданной ошибке проверяемого инструмента
     */
    private static void invalidArguments() throws Exception {
        for (String[] args : List.of(
                new String[0], new String[]{"prepare", "input.jar" },
                new String[]{ "prepare", "input.jar", "module", "extra" },
                new String[]{ "verify" }, new String[]{ "verify", "module", "jar", "extra" },
                new String[]{ "test" }, new String[]{ "test", "module", "extra" },
                new String[]{ "package" }, new String[]{ "package", "module", "extra" })) {
            try {
                FrontierBuild.main(args);
                throw new AssertionError("Accepted invalid arguments: " + Arrays.toString(args));
            } catch (IllegalStateException expected) {
                check(
                        expected.getMessage().startsWith("Usage:"),
                        "Expected usage, not build side effects"
                );
            }
        }
        try {
            FrontierBuild.main(new String[]{ "unknown" });
            throw new AssertionError("Accepted unknown command");
        } catch (IllegalArgumentException expected) {
            check(
                    expected.getMessage().startsWith("Unknown command:"),
                    "Expected unknown command failure"
            );
        }
    }

    /**
     * <b>Формирует команду запуска дочерней тестовой JVM.</b>
     *
     * <p>Использует текущий JDK, classpath управляющего
     * процесса и полное имя вложенного класса Child.
     * Дополняет команду аргументами выбранного сценария.</p>
     *
     * <p>Не создаёт процесс и не управляет его жизненным циклом.</p>
     *
     * @param args аргументы дочерней программы
     * @return список аргументов команды запуска
     */
    private static List<String> child(String... args) {
        var command = new ArrayList<>(List.of(
                FrontierBuild.jdk("java"),
                "-cp",
                System.getProperty("java.class.path"),
                Child.class.getName()
        ));

        command.addAll(List.of(args));
        return command;
    }

    /**
     * <b>Проверяет остановку дочерней JVM при прерывании
     * управляющего потока.</b>
     *
     * <p>Запускает длительно работающий процесс через
     * FrontierBuild.run(), ожидает публикации его PID,
     * прерывает управляющий поток и проверяет завершение
     * обоих участников с сохранением interrupt status.</p>
     *
     * <p>Использует ограниченные интервалы ожидания и
     * аварийную очистку тестового процесса. Не доказывает
     * завершение всех descendants, безопасность при
     * повторном использовании PID или отсутствие zombie.</p>
     *
     * @param work изолированный каталог тестового сценария
     * @throws Exception при ошибке запуска, ожидания или чтения PID
     */
    private static void interruptedChild(Path work) throws Exception {
        Path ready = work.resolve("child.pid");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread launcher = new Thread(() -> {
            try {
                FrontierBuild.run(child(ready.toString()), work.resolve("child.log"));
                failure.set(new AssertionError("Interrupted run returned normally"));
            } catch (InterruptedException expected) {
                if (!Thread.currentThread().isInterrupted())
                    failure.set(new AssertionError("Lost interrupt status"));
            } catch (Throwable unexpected) {
                failure.set(unexpected);
            }
        });

        launcher.start();
        ProcessHandle child = null;

        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(ready) && System.nanoTime() < deadline)
                Thread.sleep(10);

            check(
                    Files.exists(ready),
                    "Owned child did not start"
            );
            child = ProcessHandle.of(Long.parseLong(Files.readString(ready))).orElseThrow();
            launcher.interrupt();
            launcher.join(10000);

            check(
                    !launcher.isAlive(),
                    "Interrupted launcher did not terminate within bound"
            );
            check(
                    failure.get() == null,
                    "Unexpected launcher result: " + failure.get()
            );
            check(
                    !child.isAlive(),
                    "Interrupted run left its owned child alive"
            );
        } finally {
            launcher.interrupt();
            if (child != null && child.isAlive())
                child.destroyForcibly();
            launcher.join(10000);
        }
    }

    /**
     * <b>Выполняет conformance-проверки сборочного инструмента.</b>
     *
     * <p>Создаёт отдельный рабочий каталог, проверяет аргументы,
     * успешное и неуспешное завершение дочерней JVM,
     * а также обработку interruption. Публикует маркер
     * успешной проверки только после прохождения всех сценариев.</p>
     *
     * <p>Не запускает Frontier Server, не открывает базы
     * данных и не удаляет сохранённые тестовые артефакты.</p>
     *
     * @param args аргументы запуска; первый элемент содержит
     *             путь к родительскому каталогу тестовых артефактов
     * @throws Exception при ошибке выполнения тестового сценария
     */
    public static void main(String[] args) throws Exception {
        Path target = Path.of(args[0]);
        Files.createDirectories(target);
        Path work = Files.createTempDirectory(target, "build-tool-conformance-");
        invalidArguments();
        FrontierBuild.run(child("success"), work.resolve("success.log"));
        try {
            FrontierBuild.run(child("failure"), work.resolve("failure.log"));
            throw new AssertionError("Ignored nonzero child exit");
        } catch (IllegalStateException expected) {
            check(
                    expected.getMessage().startsWith("Build subprocess exit 7;"),
                    "Lost child exit code"
            );
        }
        interruptedChild(work);
        System.out.println("BUILD_TOOL_CONFORMANCE_PASS " + work);
    }

    /**
     * <b>Предоставляет контролируемый дочерний процесс для conformance-тестов.</b>
     *
     * <p>Запускается в отдельной JVM и воспроизводит нормальное,
     * неуспешное или длительное выполнение в зависимости
     * от переданного аргумента.</p>
     *
     * <p>Не выполняет реальные сборочные операции, не создаёт
     * собственные дочерние процессы и не оценивает результаты тестов.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.1 Sol
     */
    public static final class Child {

        /**
         * <b>Воспроизводит заданный сценарий поведения дочерней JVM.</b>
         *
         * <p>Завершает процесс с кодом 0 или 7 либо публикует
         * текущий PID через атомарное перемещение файла
         * и переходит в длительное ожидание.</p>
         *
         * <p>Публикация PID служит сигналом готовности.
         * Управление остановкой процесса и проверка её
         * результата принадлежат внешнему тесту.</p>
         *
         * @param args первый элемент содержит имя сценария
         *             или путь к файлу публикации PID
         * @throws Exception при ошибке файловой операции или прерывании
         */
        public static void main(String[] args) throws Exception {
            if (args[0].equals("success")) return;
            if (args[0].equals("failure")) System.exit(7);

            Path ready = Path.of(args[0]);
            Path pending = ready.resolveSibling(ready.getFileName() + ".pending");

            Files.writeString(
                    pending,
                    Long.toString(ProcessHandle.current().pid())
            );
            Files.move(
                    pending,
                    ready,
                    StandardCopyOption.ATOMIC_MOVE
            );
            Thread.sleep(60000);
        }
    }
}
