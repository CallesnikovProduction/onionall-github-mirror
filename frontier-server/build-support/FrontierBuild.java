// SPDX-License-Identifier: Apache-2.0
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;

/**
 * <b>Подготавливает, проверяет и упаковывает модифицированный URLFrontier.</b>
 * <p>Автономный JDK-only bootstrap-инструмент: формирует локальную Maven-зависимость
 * из SHA-256-проверенного upstream JAR, запускает conformance-проверки и накладывает
 * скомпилированные service-классы на копию исходного бинарника.
 * Не входит в production JAR как собственный класс, не управляет очередями,
 * хранилищем Frontier или runtime-контейнерами.</p>
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.1 Sol
 */
public class FrontierBuild {

    /**
     * <b>Фиксирует SHA-256 доверенного upstream JAR.</b>
     * <p>Используется для проверки идентичности входного бинарника; не подтверждает его происхождение независимо от доверия к самой константе.</p>
     */
    static final String PIN = "ff1b774bf81343234e6f34878f8b7c9a826371b3e305e96bf0e204895e3562df";

    /**
     * <b>Определяет версию подготовленной Maven-зависимости.</b>
     * <p>Относится к локальному артефакту, а не к версии приложения.</p>
     */
    static final String VERSION = "2.4-ff1b774b-deps1";

    /**
     * <b>Задаёт artifactId подготовленной зависимости.</b>
     * <p>Используется при формировании Maven-путей и POM; не определяет версию upstream.</p>
     */
    static final String ARTIFACT = "urlfrontier-runtime-dependencies";

    /**
     * <b>Определяет префикс заменяемых service-классов.</b>
     * <p>Используется для фильтрации ZIP-записей; не анализирует зависимости между классами.</p>
     */
    static final String SERVICE = "crawlercommons/urlfrontier/service/";

    /**
     * <b>Вычисляет хеш содержимого файла.</b>
     * <p>Читает файл блоками и возвращает шестнадцатеричный digest; не проверяет его против доверенного значения.</p>
     */
    static String sha(
            Path file,
            String algorithm
    ) throws Exception {
        MessageDigest digest = MessageDigest.getInstance(algorithm);
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = input.read(buffer)) != -1;)
                digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * <b>Проверяет обязательное условие сборки.</b>
     * <p>При нарушении выбрасывает IllegalStateException; не выполняет восстановление.</p>
     */
    static void require(
            boolean condition,
            String message
    ) {
        if (!condition) throw new IllegalStateException(message);
    }

    /**
     * <b>Определяет путь к локальному Maven-репозиторию Frontier.</b>
     * <p>Вычисляет путь относительно модуля; не создаёт каталог.</p>
     */
    static Path repo(Path module) {
        return module
                .resolve("../.runtime/frontier-maven-repository")
                .normalize();
    }

    /**
     * <b>Определяет каталог версии Maven-артефакта.</b>
     * <p>Формирует путь по фиксированным координатам; не публикует артефакт.</p>
     */
    static Path artifact(Path module) {
        return repo(module).resolve(
                "dev/onionall/pinned/" +
                        ARTIFACT +
                        "/" +
                        VERSION
        );
    }

    /**
     * <b>Определяет путь к фильтрованному JAR зависимостей.</b>
     * <p>Не создаёт и не проверяет файл.</p>
     */
    static Path dependencies(Path module) {
        return artifact(module).resolve(
                ARTIFACT +
                        "-" +
                        VERSION +
                        ".jar"
        );
    }

    /**
     * <b>Определяет путь к сохранённому оригинальному JAR.</b>
     * <p>Не проверяет наличие или целостность бинарника.</p>
     */
    static Path baseline(Path module) {
        return repo(module).resolve("upstream/urlfrontier-service.jar");
    }

    /**
     * <b>Проверяет наличие и SHA-256 исходного JAR.</b>
     * <p>Сравнивает содержимое с PIN; не проверяет цифровую подпись или безопасность зависимостей.</p>
     */
    static void checkBaseline(Path path) throws Exception {
        require(
                Files.isRegularFile(path),
                "Pinned service JAR missing. Run FrontierBuild.java prepare <JAR> <module> first."
        );
        require(
                PIN.equals(sha(path, "SHA-256")),
                "Baseline service JAR checksum mismatch: " + path
        );
    }

    /**
     * <b>Определяет, исключается ли ZIP-запись из зависимости.</b>
     * <p>Проверяет префикс и расширение класса; не анализирует байткод.</p>
     */
    static boolean replaced(String name) {
        return name.startsWith(SERVICE) && name.endsWith(".class");
    }

    /**
     * <b>Подготавливает локальную Maven-зависимость из проверенного JAR.</b>
     * <p>Сохраняет baseline, фильтрует service-классы, записывает POM и хеши и вызывает verify; не компилирует сервер и не гарантирует атомарность всего набора файлов.</p>
     */
    static void prepare(
            Path input,
            Path module
    ) throws Exception {
        checkBaseline(input); // Check before producing any dependency or copying input.

        Path directory = artifact(module);
        Files.createDirectories(directory);
        Files.createDirectories(baseline(module).getParent());

        if (
                !input
                        .toRealPath()
                        .equals(baseline(module)
                                .toAbsolutePath()
                                .normalize()
                        )
        )
            Files.copy(input, baseline(module), StandardCopyOption.REPLACE_EXISTING);

        Path temporary = Files.createTempFile(directory, "dependencies-", ".jar");

        try (ZipFile source = new ZipFile(input.toFile());
             ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(temporary))) {

            for (ZipEntry entry : Collections.list(source.entries())) {
                if (replaced(entry.getName()))
                    continue;
                ZipEntry copy = new ZipEntry(entry.getName());
                copy.setTimeLocal(java.time.LocalDateTime.of(2026, 11, 3, 0, 0));

                output.putNextEntry(copy);
                if (!entry.isDirectory())
                    try (InputStream data = source.getInputStream(entry)) {
                        data.transferTo(output);
                    }
                output.closeEntry();
            }
        }
        Files.move(temporary, dependencies(module), StandardCopyOption.REPLACE_EXISTING);
        Path pom = directory.resolve(ARTIFACT + "-" + VERSION + ".pom");
        Files.writeString(
                pom,
                "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>" +
                        "<groupId>dev.onionall.pinned</groupId><artifactId>" +
                        ARTIFACT +
                        "</artifactId><version>" +
                        VERSION +
                        "</version><description>Dependencies from SHA256 " +
                        PIN +
                        "; vendored service classes excluded</description></project>\n"
        );
        for (Path file : List.of(dependencies(module), pom)) {
            Files.writeString(
                    Path.of(file + ".sha1"),
                    sha(file, "SHA-1")
            );
            Files.writeString(
                    Path.of(file + ".sha256"),
                    sha(file, "SHA-256")
            );
        }
        verify(module);
        System.out.println("Prepared pinned dependency repository: " + repo(module));
    }

    /**
     * <b>Сверяет подготовленную зависимость с оригинальным JAR.</b>
     * <p>Проверяет содержимое сохранённых записей, их количество и наличие исходников заменяемых классов; не проверяет поведение или компиляцию этих исходников.</p>
     */
    static void verify(Path module) throws Exception {
        checkBaseline(baseline(module));
        // Compare every retained entry with the pinned binary, not just a mutable checksum sidecar.
        try (ZipFile original = new ZipFile(baseline(module).toFile());
             ZipFile filtered = new ZipFile(dependencies(module).toFile())) {
            int retained = 0;
            for (ZipEntry entry : Collections.list(original.entries())) {
                if (replaced(entry.getName())) {
                    String top = entry.getName()
                            .split("\\$", 2)[0]
                            .replaceAll("\\.class$", "") + ".java";
                    // The pinned upstream binary spells Heartbeat as Hearbeat.
                    if (top.equals(SERVICE + "cluster/Hearbeat.java")) {
                        top = SERVICE + "cluster/Heartbeat.java";
                    }
                    require(Files.isRegularFile(
                            module.resolve("src/main/java").resolve(top)),
                            "Unvendored service class: " + entry.getName()
                    );
                    continue;
                }
                retained++;
                ZipEntry copy = filtered.getEntry(entry.getName());
                require(copy != null, "Missing pinned entry: " + entry.getName());
                try (
                        InputStream a = original.getInputStream(entry);
                        InputStream b = filtered.getInputStream(copy)
                ) {
                    require(
                            Arrays.equals(a.readAllBytes(), b.readAllBytes()),
                            "Changed pinned entry: " + entry.getName()
                    );
                }
            }
            require(filtered.size() == retained, "Unexpected entries in filtered dependency JAR");
        }
        // Also verify the dependency Maven actually resolved, if supplied by the caller.
        System.out.println("PINNED_DEPENDENCIES_PASS " + PIN);
    }

    /**
     * <b>Запускает сборочную команду с ограниченным ожиданием.</b>
     * <p>Объединяет stdout и stderr, проверяет exit code и инициирует очистку при тайм-ауте или прерывании; не гарантирует завершение всего дерева процессов.</p>
     */
    static void run(
            List<String> command,
            Path log
    ) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (log == null)
            builder.inheritIO();
        else
            builder.redirectOutput(log.toFile());
        Process process = builder.start();
        try {
            if (!process.waitFor(180, TimeUnit.SECONDS)) {
                terminate(process);
                throw new IllegalStateException("Build subprocess timed out; log: " + log);
            }
            require(process.exitValue() == 0, "Build subprocess exit " + process.exitValue() + "; log: " + log);
        } catch (InterruptedException interrupted) {
            try {
                terminate(process);
            } finally {
                Thread.currentThread().interrupt();
            }
            throw interrupted;
        }
    }

    /**
     * <b>Инициирует принудительное завершение процесса сборки.</b>
     * <p>Посылает запросы завершения наблюдаемым потомкам и прямому процессу, ожидая последний до пяти секунд после сигналов; не подтверждает завершение всех потомков.</p>
     */
    static void terminate(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean interrupted = false;
        try {
            while (process.isAlive()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new IllegalStateException("Build subprocess could not be reaped");
                try {
                    process.waitFor(remaining, TimeUnit.NANOSECONDS);
                } catch (InterruptedException again) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * <b>Формирует путь к инструменту текущей JVM.</b>
     * <p>Использует java.home вместо поиска в PATH; не проверяет наличие исполняемого файла.</p>
     */
    static String jdk(String executable) {
        return Path.of(
                System.getProperty("java.home"),
                "bin",
                executable
        ).toString();
    }

    /**
     * <b>Запускает локальные conformance-проверки Frontier и bootstrap-инструмента.</b>
     * <p>Использует уже скомпилированные классы сервера и тестов, отдельный каталог evidence и текущий JDK; не запускает production runtime и не компилирует основные исходники.</p>
     */
    static void test(Path module) throws Exception {
        Path evidence = Files.createTempDirectory(module.resolve("target"), "maven-conformance-");
        String cp = module.resolve("target/classes") +
                File.pathSeparator +
                module.resolve("target/test-classes")
                + File.pathSeparator +
                dependencies(module);

        for (String name : List.of(
                "AdmissionConformance", "AdmissionMigrationConformance",
                "AdmissionShutdownConformance", "AdmissionRpcConformance",
                "RecoveryCountersConformance", "AdmissionStateConformance",
                "AdmissionAmbiguousRpcConformance"
        )) {
            List<String> command = new ArrayList<>(List.of(
                    jdk("java"),
                    "--enable-native-access=ALL-UNNAMED",
                    "-cp",
                    cp,
                    "crawlercommons.urlfrontier.service.rocksdb." + name,
                    evidence.resolve(name).toString()
            ));

            if (name.equals("AdmissionMigrationConformance"))
                command.add(baseline(module).toString());

            run(command, evidence.resolve(name + ".log"));
            System.out.println(name + " PASS");
        }
        run(List.of(jdk("java"), "-cp", cp,
                "crawlercommons.urlfrontier.service.memory.MemoryConversionConformance"),
                evidence.resolve("memory-conversion.log"));
        System.out.println("MemoryConversionConformance PASS");
        for (String name : List.of(
                "rocksdb.QueueMetadataConformance",
                "rocksdb.StorageLifecycleConformance",
                "rocksdb.SchedulingDeliveryConformance",
                "rocksdb.AdmissionIntegrityConformance",
                "rocksdb.StorageIntegrityConformance",
                "rocksdb.ServerDeliveryConformance",
                "rocksdb.AdmissionRpcDeliveryConformance",
                "rocksdb.AdmissionRpcBoundaryConformance",
                "rocksdb.ServerLifecycleConformance",
                "memory.MemorySchedulingConformance",
                "memory.MemoryStateConformance",
                "cluster.HeartbeatConformance",
                "cluster.ClusterLifecycleConformance",
                "cluster.ShardWriteConformance",
                "cluster.ClusterOperationsConformance",
                "RootServiceConformance",
                "ServerStartupConformance",
                "StreamObserverConformance",
                "ExecutorLifecycleConformance",
                "QueueIdentityConformance",
                "rocksdb.ShardedLifecycleConformance")) {
            Path work = evidence.resolve(name);
            Files.createDirectories(work);
            run(List.of(jdk("java"), "--enable-native-access=ALL-UNNAMED", "-cp", cp,
                    "crawlercommons.urlfrontier.service." + name, work.toString()),
                    evidence.resolve(name + ".log"));
            System.out.println(name + " PASS");
        }
        Path toolingClasses = evidence.resolve("build-tool-classes");
        Files.createDirectories(toolingClasses);
        run(List.of(jdk("javac"), "-d", toolingClasses.toString(),
                module.resolve("build-support/FrontierBuild.java").toString(),
                module.resolve("build-support/FrontierBuildConformance.java").toString()), null);
        run(List.of(jdk("java"), "-cp", toolingClasses.toString(),
                "FrontierBuildConformance", evidence.toString()), null);
        System.out.println("Conformance evidence: " + evidence);
    }

    /**
     * <b>Собирает итоговый серверный JAR наложением локальных классов.</b>
     * <p>Проверяет подготовленную зависимость, копирует baseline и обновляет JAR инструментом JDK; не компилирует классы и не запускает тесты.</p>
     */
    static void assemble(Path module) throws Exception {
        verify(module);
        Path output = module.resolve("target/urlfrontier-admission.jar");
        Files.copy(baseline(module), output, StandardCopyOption.REPLACE_EXISTING);
        run(List.of(jdk("jar"), "--update", "--file", output.toString(), "--date=2026-11-03T00:00:00Z",
                "-C", module.resolve("target/classes").toString(), "."), null);
        System.out.println("Candidate SHA256 " + sha(output, "SHA-256"));
    }

    /**
     * <b>Обрабатывает команды сборочного инструмента.</b>
     * <p>Проверяет число аргументов, нормализует путь модуля и делегирует операции prepare, verify, test или package; не управляет жизненным циклом сервера.</p>
     */
    public static void main(String[] args) throws Exception {
        String usage = "Usage: FrontierBuild.java prepare <pinned-JAR> <module> | verify <module> [resolved-dependency-JAR] | test/package <module>";
        require(args.length > 0, usage);
        switch (args[0]) {
            case "prepare":
                require(args.length == 3, usage);
                break;
            case "verify":
                require(args.length == 2 || args.length == 3, usage);
                break;
            case "test": case "package":
                require(args.length == 2, usage);
                break;
            default:
                throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
        Path module = Path.of(args[args[0].equals("prepare") ? 2 : 1]).toAbsolutePath().normalize();
        switch (args[0]) {
            case "prepare":
                prepare(Path.of(args[1]).toAbsolutePath().normalize(), module);
                break;
            case "verify":
                verify(module);
                if (args.length == 3)
                    require(sha(Path.of(args[2]), "SHA-256").equals(
                            sha(dependencies(module), "SHA-256")),
                            "Resolved Maven dependency differs from prepared JAR"
                    );
                break;
            case "test":
                test(module);
                break;
            case "package":
                assemble(module);
                break;
            default:
                throw new IllegalArgumentException("Unknown command: " + args[0]);
        }
    }
}
