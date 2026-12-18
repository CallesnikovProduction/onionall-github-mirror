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
 * <p>Рецензент: Stephan Kolesnikov.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
@Command(
        name = "URL Frontier Server",
        mixinStandardHelpOptions = true,
        version = "2.4")
public class URLFrontierServer implements Callable<Integer> {

    /**
     * <b>Журнал событий запуска, работы и остановки сервера.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(URLFrontierServer.class);

    /**
     * <b>Порт, на котором сервер принимает gRPC-соединения.</b>
     *
     * <p>По умолчанию используется 7071.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Option(
            names = {"-p", "--port"},
            defaultValue = "7071",
            paramLabel = "NUM",
            description = "URL Frontier port (default to 7071)")
    int port;

    /**
     * <b>Имя узла.</b>
     *
     * <p>Имя хоста, передаваемое реализации Frontier
     * для формирования её адреса.
     *
     * <p>Не определяет сетевой интерфейс,
     * на котором gRPC-сервер принимает соединения.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    // TODO(cli): Устранить конфликт краткого параметра -h
    //  со стандартной справкой Picocli.
    //  Сохранить --hostname и назначить ему свободный
    //  краткий параметр. Добавить проверку --help и -h.
    @Option(
            names = {"-h", "--hostname"},
            required = false,
            defaultValue = "localhost",
            paramLabel = "STRING",
            description = "hostname value to report - defaults to localhost")
    String host;

    /**
     * <b>Конфигурация.</b>
     *
     * <p>Путь к необязательному файлу настроек
     * в формате «ключ=значение».
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Option(
            names = {"-c", "--config"},
            required = false,
            paramLabel = "STRING",
            description = "key value configuration file")
    String config;

    /**
     * <b>Порт HTTP-сервера метрик Prometheus.</b>
     *
     * <p>Неположительное значение отключает
     * запуск отдельного сервера метрик.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Option(
            names = {"-s", "--prometheus_server"},
            paramLabel = "NUM",
            description = "Port number to use for Prometheus server")
    int prometheus_server;

    /**
     * <b>Позиционные аргументы.</b>
     *
     * <p>Дополнительные параметры конфигурации,
     * переданные через командную строку.
     *
     * <p>Обрабатываются после файла настроек
     * и могут переопределять его значения.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Parameters List<String> positional;

    /**
     * <b>Экземпляр сервера.</b>
     *
     * <p>Экземпляр gRPC-сервера, принимающего
     * запросы клиентов URLFrontier.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private volatile Server server;

    /**
     * <b>Созданная реализация службы Frontier.</b>
     *
     * <p>В текущем варианте Onionall Brawler
     * допускается использование RocksDBService.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private AbstractFrontierService service = null;

    /**
     * <b>Параметры сбора метрик.</b>
     *
     * <p>Необязательный HTTP-сервер для предоставления
     * метрик Prometheus.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private HTTPServer prometheus = null;

    /**
     * <b>Запускает URLFrontier как самостоятельное приложение.</b>
     *
     * <p>Создаёт команду Picocli, передаёт ей аргументы
     * запуска и завершает процесс с полученным кодом.</p>
     *
     * @param args аргументы командной строки
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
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
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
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
     * и ожидает остановки gRPC-сервера. При ошибке запуска освобождает
     * уже полученные ресурсы и передаёт исходную причину вызывающему коду.</p>
     *
     * <p>Не выполняет обработку URL самостоятельно:
     * запросы передаются соответствующим службам.</p>
     *
     * @throws Exception если не удалось создать или запустить
     *                   один из серверных компонентов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void start() throws Exception {
        Map<String, String> configuration = readConfiguration();
        String implementationName = configuration.getOrDefault(
                "implementation", RocksDBService.class.getName());
        Class<?> implementation = Class.forName(implementationName);
        if (!AbstractFrontierService.class.isAssignableFrom(implementation)) {
            throw new IllegalArgumentException(
                    "Implementation class " + implementationName
                            + " does not extend AbstractFrontierService");
        }

        boolean listenerStarted = false;
        try {
            if (prometheus_server > 0) {
                DefaultExports.initialize();
                LOG.info("Starting Prometheus server on port {}", prometheus_server);
                prometheus = new HTTPServer.Builder().withPort(prometheus_server).build();
            }

            service = openService(implementation.asSubclass(AbstractFrontierService.class), configuration);
            if (!(service instanceof RocksDBService)) {
                throw new IllegalArgumentException("Admission candidate requires RocksDBService");
            }

            io.grpc.ServerInterceptor guard =
                    crawlercommons.urlfrontier.service.rocksdb.AdmissionRpc.guard(
                            System.getenv("ONIONALL_ADMISSION_TOKEN"));
            // TODO(security): Явно определить интерфейс прослушивания
            //  gRPC-сервера и требования к сетевой изоляции.
            //  Не считать параметр host ограничением доступа.
            //  Проверить отсутствие внешней доступности RPC
            //  при локальном развёртывании.
            server = ServerBuilder.forPort(port)
                    .addService(io.grpc.ServerInterceptors.intercept(service, guard))
                    .addService(io.grpc.ServerInterceptors.intercept(
                            crawlercommons.urlfrontier.service.rocksdb.AdmissionRpc.bind(
                                    (RocksDBService) service),
                            guard))
                    .maxInboundMessageSize(131072)
                    .build();
            server.start();
            listenerStarted = true;
            LOG.info(
                    "Started URLFrontierServer [{}] on port {} as {}",
                    service.getClass().getSimpleName(),
                    server.getPort(),
                    service.getAddress());
            registerShutdownHook();
        } catch (Exception | Error startupFailure) {
            closeFailedStartup(startupFailure, listenerStarted);
            throw startupFailure;
        }

        blockUntilShutdown();
    }

    /**
     * <b>Загружает параметры запуска до открытия серверных ресурсов.</b>
     *
     * <p>Сохраняет приоритет позиционных параметров над файлом. Ошибка чтения
     * передаётся вызывающему коду вместо завершения JVM из этого метода.</p>
     *
     * @return объединённые параметры запуска
     * @throws IOException если файл конфигурации не удалось прочитать
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private Map<String, String> readConfiguration() throws IOException {
        Map<String, String> configuration = new HashMap<>();
        if (config != null) {
            for (String line : Files.readAllLines(Paths.get(config))) {
                line = line.trim();
                if (!line.startsWith("#")) {
                    addToConfig(configuration, line);
                }
            }
        }
        if (positional != null) {
            for (String line : positional) {
                addToConfig(configuration, line);
            }
        }
        return configuration;
    }

    /**
     * <b>Создаёт реализацию Frontier на штатном пути запуска.</b>
     *
     * <p>Если доступны параметры, сначала ищет публичный конструктор с Map.
     * Сохраняет прежний переход к базовому конструктору только при отсутствии
     * конструктора с Map. Сбой самого конструктора не приводит к повторной попытке.</p>
     *
     * @param implementation класс реализации Frontier
     * @param configuration параметры запуска
     * @return созданная служба, которой теперь владеет сервер
     * @throws ReflectiveOperationException если создать службу не удалось
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private AbstractFrontierService openService(
            Class<? extends AbstractFrontierService> implementation,
            Map<String, String> configuration) throws ReflectiveOperationException {
        if (!configuration.isEmpty()) {
            try {
                Constructor<? extends AbstractFrontierService> constructor =
                        implementation.getConstructor(Map.class, String.class, int.class);
                constructor.setAccessible(true);
                return constructor.newInstance(configuration, host, port);
            } catch (NoSuchMethodException missingConstructor) {
                // TODO(config): Проверить допустимость перехода
                //  к конструктору без Map при наличии настроек.
                //  Исключить молчаливую потерю параметров, влияющих
                //  на безопасность, хранение и ограничения Frontier.
                //  Добавить проверку конфигурации при запуске.
                LOG.info(
                        "Implementation {} does not have a constructor taking a Map as argument",
                        implementation.getName());
            }
        }
        return implementation.getDeclaredConstructor(String.class, int.class).newInstance(host, port);
    }

    /**
     * <b>Освобождает ресурсы, полученные до сбоя запуска.</b>
     *
     * <p>Сначала запрещает gRPC-вызовы. Если транспорт не подтвердил остановку,
     * не закрывает хранилище под возможным выполняющимся вызовом. Метрики
     * закрываются независимо. Ошибки освобождения дополняют исходную причину,
     * а не заменяют её. Штатное завершение выполняется отдельно через {@link #stop()}.</p>
     *
     * @param startupFailure исходный сбой запуска
     * @param listenerStarted подтверждение, что запуск gRPC уже завершился успешно
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private void closeFailedStartup(Throwable startupFailure, boolean listenerStarted) {
        boolean listenerStopped = server == null;
        if (server != null) {
            try {
                // Also dispose of a built transport whose attempted bind failed.
                server.shutdownNow();
                listenerStopped = server.awaitTermination(5, TimeUnit.SECONDS);
                if (listenerStopped) {
                    server = null;
                } else {
                    startupFailure.addSuppressed(new IOException(
                            (listenerStarted ? "Started" : "Partially initialized")
                                    + " gRPC listener did not terminate; Frontier service left open"));
                }
            } catch (InterruptedException cleanupFailure) {
                Thread.currentThread().interrupt();
                startupFailure.addSuppressed(cleanupFailure);
            } catch (RuntimeException | Error cleanupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
        }

        if (listenerStopped && service != null) {
            try {
                service.close();
                service = null;
            } catch (IOException | RuntimeException | Error cleanupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
        }

        if (prometheus != null) {
            try {
                prometheus.close();
                prometheus = null;
            } catch (RuntimeException | Error cleanupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
        }
    }

    /**
     * <b>Регистрирует обработчик завершения процесса.</b>
     *
     * <p>Добавляет поток, который при остановке JVM
     * вызывает {@link #stop()} и записывает сведения
     * об ошибках освобождения ресурсов.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private void registerShutdownHook() {
        Runtime.getRuntime()
                .addShutdownHook(new Thread(() -> {
                    try {
                        stop();
                    } catch (Exception e) {
                        LOG.error(
                                "Error when trying to shutdown a lifecycle component: "
                                        + this.getClass().getName(),
                                e);
                    }
                }));
    }

    /**
     * <b>Останавливает серверные компоненты URLFrontier.</b>
     *
     * <p>Останавливает транспорт раньше backend. Если транспорт не подтвердил
     * остановку либо backend не подтвердил завершение задач, сохраняет ссылку
     * для повторного stop и сообщает об ошибке. Метрики закрываются независимо.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public synchronized void stop() {
        try {
            if (!terminateTransport(server)) {
                LOG.error("Frontier listener shutdown unconfirmed; backend left open");
                return;
            }
            server = null;
            if (service != null) {
                LOG.info("Shutting down service {}", service.getClass().getSimpleName());
                service.close();
                service = null;
            }
        } catch (IOException | RuntimeException failure) {
            LOG.error("Frontier shutdown incomplete", failure);
        } finally {
            if (prometheus != null) {
                try {
                    prometheus.close();
                    prometheus = null;
                } catch (RuntimeException failure) {
                    LOG.error("Frontier metrics shutdown incomplete", failure);
                }
            }
        }
    }

    /**
     * <b>Подтверждает прекращение работы gRPC до закрытия хранилища.</b>
     *
     * <p>Даёт до пяти секунд на штатное и до пяти на принудительное завершение.
     * Запрос прерывания не подтверждает прекращение работы обработчика.</p>
     *
     * @param transport принадлежащий серверу listener либо null
     * @return true, если транспорт отсутствует или остановился
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private boolean terminateTransport(Server transport) {
        if (transport == null || transport.isTerminated()) return true;
        try {
            if (!transport.isShutdown()) transport.shutdown();
            if (transport.awaitTermination(5, TimeUnit.SECONDS)) return true;
            transport.shutdownNow();
            return transport.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            try {
                transport.shutdownNow();
            } finally {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    /**
     * <b>Ожидает завершения работы gRPC-сервера.</b>
     *
     * <p>Блокирует вызывающий поток до остановки сервера.
     * Не инициирует остановку самостоятельно.</p>
     *
     * @throws InterruptedException если ожидающий поток прерван
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private void blockUntilShutdown() throws InterruptedException {
        Server active = server;
        if (active != null) {
            active.awaitTermination();
        }
    }

    /**
     * <b>Добавляет строковый параметр в конфигурацию.</b>
     *
     * <p>Удаляет пробелы по краям строки и разделяет её
     * по первому символу '='. Полученные ключ и значение
     * сохраняются в переданной карте настроек.</p>
     *
     * <p>Если разделитель отсутствует, текущая реализация
     * сохраняет ключ со значением null. Пустые строки
     * не изменяют конфигурацию.</p>
     *
     * @param config изменяемая карта настроек
     * @param line строка конфигурации
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static void addToConfig(
            final Map<String, String> config,
            String line
    ) {
        if (line == null || line.isEmpty()) return;

        line = line.trim();

        if (line.isEmpty()) return;

        // = to separate key from value
        int pos = line.indexOf('=');

        // TODO(config): Определить контракт строк конфигурации.
        //  Отклонять пустые ключи и отсутствие обязательного
        //  значения; выдавать понятную ошибку с номером строки.
        //  Добавить тесты для пустых строк, повторяющихся ключей,
        //  отсутствующего '=' и null-значений.
        if (pos == -1) {
            config.put(line, null);
            return;
        }
        String key = line.substring(0, pos).trim();
        String value = line.substring(pos + 1).trim();
        config.put(key, value);
    }
}
