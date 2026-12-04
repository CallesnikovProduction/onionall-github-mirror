// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

import crawlercommons.urlfrontier.service.rocksdb.RocksDBService;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.prometheus.client.exporter.HTTPServer;
import io.prometheus.client.hotspot.DefaultExports;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * <b>Управляет запуском и завершением серверной части URLFrontier.</b>
 *
 * <p>Принимает настройки командной строки, создаёт реализацию
 * службы Frontier, регистрирует защищённые gRPC-обработчики
 * и при необходимости запускает сбор метрик Prometheus.</p>
 *
 * <p>Отвечает за жизненный цикл серверных компонентов,
 * но не реализует планирование URL, резервирование заданий,
 * загрузку веб-страниц или постоянное хранение данных.
 * Эти обязанности принадлежат специализированным службам.</p>
 *
 * @author GPT-6.1 Sol
 * @Reviewer: Stephan Kolesnikov
 */
@Command(
        name = "URL Frontier Server",
        mixinStandardHelpOptions = true,
        version = "2.4")
public class URLFrontierServer implements Callable<Integer> {

    /**
     * Журнал событий запуска, работы и остановки сервера.
     */
    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(URLFrontierServer.class);

    /**
     * Порт, на котором сервер принимает gRPC-соединения.
     * По умолчанию используется 7071.
     */
    @Option(
            names = {"-p", "--port"},
            defaultValue = "7071",
            paramLabel = "NUM",
            description = "URL Frontier port (default to 7071)")
    int port;

    /**
     * Имя хоста, передаваемое реализации Frontier
     * для формирования её адреса.
     *
     * <p>Не определяет сетевой интерфейс,
     * на котором gRPC-сервер принимает соединения.</p>
     */
    @Option(
            names = {"-H", "--hostname"},
            required = false,
            defaultValue = "localhost",
            paramLabel = "STRING",
            description = "hostname value to report - defaults to localhost")
    String host;

    /**
     * Путь к необязательному файлу настроек
     * в формате «ключ=значение».
     */
    @Option(
            names = {"-c", "--config"},
            required = false,
            paramLabel = "STRING",
            description = "key value configuration file")
    String config;

    /**
     * Порт HTTP-сервера метрик Prometheus.
     *
     * <p>Неположительное значение отключает
     * запуск отдельного сервера метрик.</p>
     */
    @Option(
            names = {"-s", "--prometheus_server"},
            paramLabel = "NUM",
            description = "Port number to use for Prometheus server")
    int prometheus_server;

    /**
     * Дополнительные параметры конфигурации,
     * переданные через командную строку.
     *
     * <p>Обрабатываются после файла настроек
     * и могут переопределять его значения.</p>
     */
    @Parameters List<String> positional;

    /**
     * Экземпляр gRPC-сервера, принимающего
     * запросы клиентов URLFrontier.
     */
    private Server server;

    /** Guards one start invocation and all resource publication under this monitor. */
    private boolean startingOrRunning;

    /**
     * Созданная реализация службы Frontier.
     *
     * <p>В текущем варианте Onionall Brawler
     * допускается использование RocksDBService.</p>
     */
    private AbstractFrontierService service = null;

    /**
     * Необязательный HTTP-сервер для предоставления
     * метрик Prometheus.
     */
    private HTTPServer prometheus = null;

    /**
     * <b>Запускает URLFrontier как самостоятельное приложение.</b>
     *
     * <p>Создаёт команду Picocli, передаёт ей аргументы
     * запуска и завершает процесс с полученным кодом.</p>
     *
     * @param args аргументы командной строки
     */
    public static void main(String... args) {
        CommandLine cli = new CommandLine(new URLFrontierServer());
        int exitCode = cli.execute(args);
        System.exit(exitCode);
    }

    /**
     * <b>Выполняет команду запуска сервера.</b>
     *
     * <p>Делегирует инициализацию методу {@link #start()}.
     * При штатном завершении возвращает нулевой код,
     * при перехваченном исключении — отрицательный.</p>
     *
     * @return код завершения команды
     */
    @Override public Integer call() {
        try {
            start();
        } catch (Exception e) {
            e.printStackTrace();
            return -1;
        }
        return 0;
    }

    /**
     * <b>Создаёт, настраивает и запускает службы URLFrontier.</b>
     *
     * <p>Загружает конфигурацию, выбирает реализацию Frontier,
     * создаёт её экземпляр и регистрирует gRPC-службы
     * с проверкой полномочий через AdmissionRpc.</p>
     *
     * <p>При необходимости запускает сервер метрик,
     * регистрирует обработчик завершения процесса
     * и ожидает остановки gRPC-сервера.</p>
     *
     * <p>Не выполняет обработку URL самостоятельно:
     * запросы передаются соответствующим службам.</p>
     *
     * @throws Exception если не удалось создать или запустить
     *                   один из серверных компонентов
     */
    public void start() throws Exception {
        Thread shutdownHook = null;
        Throwable startupFailure = null;
        boolean ownsLifecycle = false;
        try {
            synchronized (this) {
                if (startingOrRunning || server != null || service != null || prometheus != null)
                    throw new IllegalStateException("Frontier server lifecycle is already owned");
                startingOrRunning = true;
                ownsLifecycle = true;
                Map<String, String> configuration = new HashMap<>();
                if (config != null) {
                    List<String> lines = Files.readAllLines(Paths.get(config));
                    for (int i = 0; i < lines.size(); i++) {
                        try {
                            addToConfig(configuration, lines.get(i));
                        } catch (IllegalArgumentException invalid) {
                            throw new IllegalArgumentException("Invalid configuration at line " + (i + 1), invalid);
                        }
                    }
                }
                if (positional != null) {
                    for (int i = 0; i < positional.size(); i++) {
                        try {
                            addToConfig(configuration, positional.get(i));
                        } catch (IllegalArgumentException invalid) {
                            throw new IllegalArgumentException("Invalid configuration argument " + (i + 1), invalid);
                        }
                    }
                }
                String implementation = configuration.getOrDefault("implementation", RocksDBService.class.getName());
                Class<?> implementationClass = Class.forName(implementation);
                if (!RocksDBService.class.isAssignableFrom(implementationClass)) {
                    throw new IllegalArgumentException("Admission candidate requires RocksDBService");
                }
                io.grpc.ServerInterceptor guard =
                        crawlercommons.urlfrontier.service.rocksdb.AdmissionRpc.guard(System.getenv("ONIONALL_ADMISSION_TOKEN"));
                if (prometheus_server > 0) {
                    DefaultExports.initialize();
                    prometheus = new HTTPServer.Builder().withPort(prometheus_server).build();
                }
                try {
                    Constructor<?> constructor = implementationClass.getConstructor(Map.class, String.class, int.class);
                    service = (AbstractFrontierService) constructor.newInstance(configuration, host, port);
                } catch (NoSuchMethodException absent) {
                    if (configuration.keySet().stream().anyMatch(key -> !key.equals("implementation"))) {
                        throw new IllegalArgumentException("Configured implementation requires a Map constructor", absent);
                    }
                    service = (AbstractFrontierService) implementationClass.getConstructor(String.class, int.class).newInstance(host, port);
                }
                // forPort intentionally listens on the deployment interfaces. --hostname is only
                // an advertised identity; canonical Compose supplies the private internal network.
                // Capability authorization complements that isolation and does not provide TLS.
                server = ServerBuilder.forPort(port)
                        .addService(io.grpc.ServerInterceptors.intercept(service, guard))
                        .addService(io.grpc.ServerInterceptors.intercept(
                                crawlercommons.urlfrontier.service.rocksdb.AdmissionRpc.bind((RocksDBService) service), guard))
                        .maxInboundMessageSize(131072).build();
                server.start();
                LOG.info("Started URLFrontierServer [{}] on port {} as {}",
                        service.getClass().getSimpleName(), server.getPort(), service.getAddress());
                shutdownHook = registerShutdownHook();
            }
            blockUntilShutdown();
        } catch (InterruptedException interrupted) {
            startupFailure = interrupted;
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception | Error failed) {
            startupFailure = failed;
            throw failed;
        } finally {
            if (ownsLifecycle) {
                try {
                    stop();
                } catch (RuntimeException cleanupFailure) {
                    if (startupFailure == null) throw cleanupFailure;
                    startupFailure.addSuppressed(cleanupFailure);
                } finally {
                    try {
                        if (shutdownHook != null) {
                            try { Runtime.getRuntime().removeShutdownHook(shutdownHook); }
                            catch (IllegalStateException shutdownInProgress) { /* The hook owns shutdown now. */ }
                        }
                    } finally {
                        synchronized (this) { startingOrRunning = false; }
                    }
                }
            }
        }
    }

    /**
     * <b>Регистрирует обработчик завершения процесса.</b>
     *
     * <p>Добавляет поток, который при остановке JVM
     * вызывает {@link #stop()} и записывает сведения
     * об ошибках освобождения ресурсов.</p>
     */
    private Thread registerShutdownHook() {
        Thread hook = new Thread(() -> {
            try { stop(); }
            catch (RuntimeException failed) { LOG.error("Frontier shutdown failed", failed); }
        }, "frontier-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        return hook;
    }

    /**
     * <b>Останавливает серверные компоненты URLFrontier.</b>
     *
     * <p>Инициирует завершение gRPC-сервера,
     * закрывает службу Frontier при поддержке Closeable
     * и останавливает сервер метрик Prometheus.</p>
     *
     * <p>Сначала прекращает приём RPC и ожидает их завершения. После 30 секунд
     * отменяет оставшиеся вызовы и ждёт ещё до 5 секунд. Незавершённый RPC
     * запрещает закрывать хранилище; вызывающий получает ошибку и может повторить остановку.</p>
     *
     * @throws IllegalStateException если RPC не завершились или служба не закрылась
     */
    public synchronized void stop() {
        boolean interrupted = false;
        try {
            if (server != null) {
                server.shutdown();
                try {
                    if (!server.awaitTermination(30, TimeUnit.SECONDS)) server.shutdownNow();
                } catch (InterruptedException stopInterrupted) {
                    interrupted = true;
                    server.shutdownNow();
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!server.isTerminated()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) throw new IllegalStateException("Active RPCs did not terminate; storage remains open");
                    try { server.awaitTermination(remaining, TimeUnit.NANOSECONDS); }
                    catch (InterruptedException stopInterrupted) { interrupted = true; }
                }
                server = null;
            }
            if (service != null) {
                try { service.close(); }
                catch (IOException failed) { throw new IllegalStateException("Frontier service cleanup failed", failed); }
                service = null;
            }
        } finally {
            try {
                if (prometheus != null) { prometheus.close(); prometheus = null; }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * <b>Ожидает завершения работы gRPC-сервера.</b>
     *
     * <p>Блокирует вызывающий поток до остановки сервера.
     * Не инициирует остановку самостоятельно.</p>
     *
     * @throws InterruptedException если ожидающий поток прерван
     */
    private void blockUntilShutdown() throws InterruptedException {
        final Server running;
        synchronized (this) { running = server; }
        if (running != null) running.awaitTermination();
    }

    /**
     * <b>Добавляет строковый параметр в конфигурацию.</b>
     *
     * <p>Удаляет пробелы по краям строки и разделяет её
     * по первому символу '='. Полученные ключ и значение
     * сохраняются в переданной карте настроек.</p>
     *
     * <p>Пустые строки и комментарии игнорируются. Пустые ключи и значения,
     * а также строки без '=' отклоняются. Повторный ключ переопределяет прежнее
     * значение: аргументы командной строки имеют приоритет над файлом.</p>
     *
     * @param config изменяемая карта настроек
     * @param line строка конфигурации
     */
    private static void addToConfig(
            final Map<String, String> config,
            String line
    ) {
        if (line == null || line.isEmpty()) return;

        line = line.trim();

        if (line.isEmpty()) return;

        if (line.startsWith("#")) return;
        int pos = line.indexOf('=');
        if (pos < 1 || line.substring(0, pos).trim().isEmpty() || line.substring(pos + 1).trim().isEmpty()) {
            throw new IllegalArgumentException("Require nonempty key=value configuration");
        }
        config.put(line.substring(0, pos).trim(), line.substring(pos + 1).trim());
    }
}
