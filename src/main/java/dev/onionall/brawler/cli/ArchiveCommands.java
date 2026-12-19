package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.archive.SearchProvider;
import dev.onionall.brawler.crawl.CrawlService;
import dev.onionall.brawler.tor.TorPolicy;
import dev.onionall.brawler.tor.UriReferences;
import dev.onionall.brawler.research.ResearchWorkflow;
import java.net.URI;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.Callable;
import picocli.CommandLine.*;

/**
 * <b>CLI-команды планов, каталога и запуска crawl.</b>
 *
 * <p>Постоянные данные принадлежат ArchiveStore, запуск и статус принадлежат CrawlService. Команда start может выполнять admission и запускать worker.
 * Связывает параметры CLI с прикладными сервисами; не реализует SQL.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class ArchiveCommands {

    /**
     * <b>Связывает Kotlin research-команды с существующими Java services.</b>
     *
     * <p>Только адаптер компиляционной границы; admission, persistence и scheduling не дублируются.
     *
     * @param root родительская команда
     * @return прикладной обработчик исследовательских команд
     * @author Стефан Колесников
     * @author GPT-6 Astra
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static ResearchCommands.Backend research(Onionall root) {
        return new ResearchCommands.Backend() {
            /**
             * <b>Подготовка плана без запуска.</b>
             *
             * @param url адрес записи
             * @param depth глубина относительно источника
             * @param pages предел числа страниц
             * @return подготовленные параметры плана
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> plan(String url, int depth, int pages) throws Exception {
                return service(root).createPlan(List.of(url), depth, pages, "direct-url");
            }
            /**
             * <b>Загрузка ранее созданного плана.</b>
             *
             * @param id идентификатор задания
             * @return ранее созданный план
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> existing(String id) throws Exception {
                return service(root).plan(id);
            }
            /**
             * <b>Подтверждение выбранного плана.</b>
             *
             * @param id идентификатор задания
             * @return сведения об утверждённом плане
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> approve(String id) throws Exception {
                return service(root).approve(id);
            }
            /**
             * <b>Передача утверждённого задания на запуск.</b>
             *
             * @param id идентификатор задания
             * @param runtime путь к файлу конфигурации
             * @param token путь к файлу полномочий
             * @return сведения о результате запуска
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> start(String id, Path runtime, Path token) throws Exception {
                return service(root).start(id, runtime, token);
            }
            /**
             * <b>Сводка наблюдаемого состояния задания.</b>
             *
             * @param id идентификатор задания
             * @param runtime путь к файлу конфигурации
             * @param token путь к файлу полномочий
             * @return статус задания и доступные наблюдения
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> status(String id, Path runtime, Path token) throws Exception {
                return service(root).status(id, runtime, token);
            }
            /**
             * <b>Перечень сохранённых страниц.</b>
             *
             * @param id идентификатор задания
             * @return ограниченная выборка страниц
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> pages(String id) throws Exception {
                try (var archive = store(root)) { return archive.pages(id, 100); }
            }
            /**
             * <b>Перечень известных связей.</b>
             *
             * @param id идентификатор задания
             * @return известные связи между записями
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> links(String id) throws Exception {
                try (var archive = store(root)) { return archive.links(id, 100); }
            }
            /**
             * <b>Поиск соответствий заданным условиям.</b>
             *
             * @param query поисковый запрос
             * @param id идентификатор задания
             * @param host имя узла
             * @param limit предельное количество элементов
             * @return результаты поиска по заданным условиям
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> search(String query, String id, String host, int limit) throws Exception {
                try (var archive = store(root)) { return archive.search(query, id, host, limit); }
            }
            /**
             * <b>Представление выбранной версии документа.</b>
             *
             * @param pageId идентификатор страницы или документа
             * @return данные документа для выбранного снимка
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> document(String pageId) throws Exception {
                try (var archive = store(root)) { return archive.researchDocument(pageId); }
            }
            /**
             * <b>Вывод результата пользователю.</b>
             *
             * @param value передаваемое значение
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public void print(Map<String, ? extends Object> value) throws Exception {
                root.print(new LinkedHashMap<>(value));
            }
        };
    }

    /**
     * <b>Тонкий Java/Kotlin bridge без собственного scheduler или research domain logic.</b>
     *
     * @param root родительская команда
     * @return интерфейс управления сессиями
     * @author Стефан Колесников
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static ResearchWorkflow sessions(Onionall root) {
        return new ResearchWorkflow(new ResearchWorkflow.Backend() {
            /**
             * <b>Путь к архиву выбранной команды.</b>
             *
             * @return путь к каталогу архива
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Path archiveRoot() { return root.archiveDirectory(); }
            /**
             * <b>Создание локальной записи.</b>
             *
             * @param document версия документа
             * @return данные созданной записи
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> create(Map<String, ? extends Object> document) throws Exception {
                try (var archive = store(root)) { return archive.createResearchSession(document); }
            }
            /**
             * <b>Загрузка указанного значения.</b>
             *
             * @param id идентификатор задания
             * @return загруженное значение для заданного ключа
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> load(String id) throws Exception {
                try (var archive = store(root)) { return archive.researchSession(id); }
            }
            /**
             * <b>Сохранение переданного результата.</b>
             *
             * @param id идентификатор задания
             * @param revision версия состояния
             * @param document версия документа
             * @return сведения о сохранённой записи
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> document) throws Exception {
                try (var archive = store(root)) { return archive.updateResearchSession(id, revision, document); }
            }
            /**
             * <b>Проверка наличия записи.</b>
             *
             * @param id идентификатор задания
             * @return true при наличии указанной записи
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public boolean exists(String id) throws Exception {
                try (var archive = store(root)) { return archive.researchSessionExists(id); }
            }
            /**
             * <b>Подготовка плана без запуска.</b>
             *
             * @param url адрес записи
             * @param depth глубина относительно источника
             * @param pages предел числа страниц
             * @param provider источник результатов
             * @return подготовленные параметры плана
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> plan(String url, int depth, int pages, String provider) throws Exception {
                return service(root).createPlan(List.of(url), depth, pages, provider);
            }
            /**
             * <b>Подтверждение выбранного плана.</b>
             *
             * @param id идентификатор задания
             * @return сведения об утверждённом плане
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> approve(String id) throws Exception { return service(root).approve(id); }
            /**
             * <b>Передача утверждённого задания на запуск.</b>
             *
             * @param id идентификатор задания
             * @param runtime путь к файлу конфигурации
             * @param token путь к файлу полномочий
             * @return сведения о результате запуска
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> start(String id, Path runtime, Path token) throws Exception {
                return service(root).start(id, runtime, token);
            }
            /**
             * <b>Сводка наблюдаемого состояния задания.</b>
             *
             * @param id идентификатор задания
             * @param runtime путь к файлу конфигурации
             * @param token путь к файлу полномочий
             * @return статус задания и доступные наблюдения
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> status(String id, Path runtime, Path token) throws Exception {
                return service(root).status(id, runtime, token);
            }
            /**
             * <b>Перечень сохранённых страниц.</b>
             *
             * @param id идентификатор задания
             * @return ограниченная выборка страниц
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> pages(String id) throws Exception {
                try (var archive = store(root)) { return archive.pages(id, 100); }
            }
            /**
             * <b>Чтение одной страницы.</b>
             *
             * @param id идентификатор задания
             * @return подробности выбранной страницы
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> page(String id) throws Exception {
                try (var archive = store(root)) { return archive.page(id); }
            }
            /**
             * <b>Перечень известных связей.</b>
             *
             * @param id идентификатор задания
             * @return известные связи между записями
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> links(String id) throws Exception {
                try (var archive = store(root)) { return archive.links(id, 100); }
            }
            /**
             * <b>Журнал наблюдений об ошибках.</b>
             *
             * @param id идентификатор задания
             * @return ограниченная выборка ошибок
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> errors(String id) throws Exception { return service(root).errors(id, null, 100); }
            /**
             * <b>Представление выбранной версии документа.</b>
             *
             * @param pageId идентификатор страницы или документа
             * @return данные документа для выбранного снимка
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public Map<String, Object> document(String pageId) throws Exception {
                try (var archive = store(root)) { return archive.researchDocument(pageId); }
            }
            /**
             * <b>Вывод результата пользователю.</b>
             *
             * @param value передаваемое значение
             * @throws Exception при ошибке вызываемой операции
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            public void print(Map<String, ? extends Object> value) throws Exception {
                root.print(new LinkedHashMap<>(value));
            }
        });
    }

    /**
     * <b>Закрытый конструктор ArchiveCommands.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private ArchiveCommands() {
    }

    /**
     * <b>Доступ к архиву команды.</b>
     *
     * @param root родительская команда
     * @return фасад выбранного архива
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static ArchiveStore store(Onionall root) throws IOException {
        return new ArchiveStore(root.archiveDirectory());
    }

    /**
     * <b>Доступ к прикладному сервису заданий.</b>
     *
     * @param root родительская команда
     * @return прикладной сервис для выбранного архива
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static CrawlService service(Onionall root) {
        return new CrawlService(root.archiveDirectory());
    }

    /**
     * <b>Извлекает bounded связи ручного импорта.</b>
     *
     * <p>Удаляет document-controlled base; отклонённые ссылки не становятся admitted.
     *
     * @param html байты HTML
     * @param source источник обнаружения
     * @return список наблюдений связей
     * @throws IOException при ошибке операции или нарушении контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static List<Map<String, Object>> manualLinks(byte[] html, String source) throws IOException {
        URI base = URI.create(source);
        var policy = new TorPolicy(Map.of("tor.mode", "ONLY", "tor.socks.host", "127.0.0.1", "tor.socks.port", 1,
            "tor.allowed.hosts", List.of(Objects.requireNonNull(base.getHost(), "Missing onion host"))));
        String canonical = policy.normalize(source);
        var document = HtmlFiles.parse(html, canonical);
        document.select("base").remove();
        List<Map<String, Object>> links = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (var anchor : document.select("a[href]")) {
            if (links.size() >= 100) {
                break;
            }
            String target = "", disposition = "SCOPE_REJECTED";
            try {
                String raw = anchor.attr("href");
                if (raw.length() > 2048) {
                    throw new IllegalArgumentException("Link too long");
                }
                target = policy.normalize(UriReferences.resolve(canonical, raw).toString());
                disposition = "MANUAL_UNSCHEDULED";
            } catch (Exception ignored) {
                /* A rejected link is never admitted. */
            }
            String identity = target.isEmpty() ? disposition : target;
            if (seen.add(identity)) {
                links.add(Map.of("source_url", canonical, "target_url", target, "disposition", disposition));
            }
        }
        return links;
    }

    /**
     * <b>Группа команд заданий.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "crawl", mixinStandardHelpOptions = true,
        description = "Create, approve and execute bounded plans through a configured durable Frontier.",
        subcommands = { Plan.class, ShowPlan.class, Approve.class, Start.class, Status.class, Errors.class })
    public static final class Crawl implements Callable<Integer> {

        /**
         * <b>Родительская команда.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Onionall root;

        /**
         * <b>Выводит доступные crawl-команды и blocker конфигурации.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws IOException при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws IOException {
            root.print(Map.of("commands", List.of("plan", "show", "approve", "start", "status", "errors"),
                "admission", "BLOCKED", "blocker", CrawlService.ADMISSION_BLOCKER));
            return 0;
        }
    }

    /**
     * <b>Подготовка плана.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "plan", mixinStandardHelpOptions = true,
        description = "Persist a restrictive plan without network requests or admission.")
    public static final class Plan implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Crawl parent;

        /**
         * <b>Исходные адреса.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--seed", description = "Permitted onion seed URL; repeat for multiple seeds.")
        List<String> seeds = new ArrayList<>();

        /**
         * <b>Импортированные данные.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--import", description = "UTF-8 URL list, one URL per line; max32 KiB/100 lines.")
        Path imported;

        /**
         * <b>Область разрешённых адресов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--scope", defaultValue = "same-host")
        String scope;

        /**
         * <b>Глубина относительно источника.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--depth", defaultValue = "2")
        int depth;

        /**
         * <b>Предел числа страниц.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--max-pages", defaultValue = "50")
        int maxPages;

        /**
         * <b>Источник результатов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--provider", defaultValue = "user-provided",
            description = "User-supplied discovery attribution; no provider is contacted.")
        String provider;

        /**
         * <b>Проверяет seeds и сохраняет неподтверждённый план без сетевых запросов.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            if (!"same-host".equals(scope)) {
                throw new IllegalArgumentException("Only explicit same-host scope is supported");
            }
            List<String> all = new ArrayList<>(seeds);
            if (imported != null) {
                if (!Files.isRegularFile(imported, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Import must be a regular URL-list file");
                }
                byte[] bytes;
                try (var input = Files.newInputStream(imported)) {
                    bytes = input.readNBytes(32769);
                }
                if (bytes.length > 32768) {
                    throw new IOException("URL import limited to32 KiB");
                }
                String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                var lines = text.lines().toList();
                if (lines.size() > 100) {
                    throw new IOException("URL import limited to100 lines");
                }
                for (String line : lines) {
                    if (!line.isBlank() && !line.stripLeading().startsWith("#")) {
                        all.add(line.strip());
                    }
                }
            }
            if (all.isEmpty() || all.size() > 100 || all.stream().anyMatch(url -> url.length() > 2048)) {
                throw new IllegalArgumentException("Require1..100 bounded seed URLs");
            }
            parent.root.print(service(parent.root).createPlan(all, depth, maxPages, provider));
            return 0;
        }
    }

    /**
     * <b>Чтение сохранённого плана.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "show", mixinStandardHelpOptions = true, description = "Inspect the stored immutable crawl plan.")
    public static final class ShowPlan implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Crawl parent;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        String id;

        /**
         * <b>Читает сохранённый план через CrawlService.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            parent.root.print(service(parent.root).plan(id));
            return 0;
        }
    }

    /**
     * <b>Подтверждение плана.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "approve", mixinStandardHelpOptions = true,
        description = "Explicitly approve a stored plan. Does not start crawling.")
    public static final class Approve implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Crawl parent;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        String id;

        /**
         * <b>Сохраняет явное approval без запуска worker.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            parent.root.print(service(parent.root).approve(id));
            return 0;
        }
    }

    /**
     * <b>Команда запуска утверждённого задания.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "start", mixinStandardHelpOptions = true,
        description = "Commit approved seeds through durable Frontier admission and run a bounded Storm worker.")
    public static final class Start implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Crawl parent;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--plan", required = true)
        String id;

        /**
         * <b>Путь к файлу конфигурации.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--runtime", description = "Operator-provided local Storm runtime JSON.")
        Path runtime;

        /**
         * <b>Путь к файлу полномочий.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--admission-token-file", description = "Private admission capability file.")
        Path token;

        /**
         * <b>Делегирует admission и bounded worker; без runtime возвращает код 7.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            var result = service(parent.root).start(id, runtime, token);
            parent.root.print(result);
            return runtime == null ? 7 : Boolean.TRUE.equals(result.get("passed")) ? 0 : 6;
        }
    }

    /**
     * <b>Вывод состояния.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "status", mixinStandardHelpOptions = true,
        description = "Read catalog outcomes and optional authoritative Frontier admission; never accesses Tor.")
    public static final class Status implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Crawl parent;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        String id;

        /**
         * <b>Путь к файлу конфигурации.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--runtime")
        Path runtime;

        /**
         * <b>Путь к файлу полномочий.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--admission-token-file")
        Path token;

        /**
         * <b>Читает и сохраняет статус; при runtime запрашивает авторитетный Frontier readback.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            var result = service(parent.root).status(id, runtime, token);
            parent.root.print(result);
            return runtime != null && !Boolean.TRUE.equals(result.get("authoritative_readback_current")) ? 6 : 0;
        }
    }

    /**
     * <b>Просмотр журнала ошибок.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "errors", mixinStandardHelpOptions = true,
        description = "Read bounded failure observations; not a verified fetch-attempt count.")
    public static final class Errors implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Crawl parent;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        String id;

        /**
         * <b>Предельное количество элементов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--limit", defaultValue = "20")
        int limit;

        /**
         * <b>Позиция продолжения.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--cursor")
        String cursor;

        /**
         * <b>Читает bounded историю failure observations.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            parent.root.print(service(parent.root).errors(id, cursor, limit));
            return 0;
        }
    }

    /**
     * <b>Перечисление страниц.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "pages", mixinStandardHelpOptions = true,
        description = "List locally archived snapshots; never opens or renders HTML.")
    public static final class Pages implements Callable<Integer> {

        /**
         * <b>Родительская команда.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Onionall root;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--job")
        String job;

        /**
         * <b>Предельное количество элементов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--limit", defaultValue = "50")
        int limit;

        /**
         * <b>Читает список локальных snapshots.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            try (var archive = store(root)) {
                root.print(archive.pages(job, limit));
            }
            return 0;
        }
    }

    /**
     * <b>Страница результатов.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "page", mixinStandardHelpOptions = true, description = "Inspect archived page metadata.",
        subcommands = { ShowPage.class, ArchiveHistoryCommand.class })
    public static final class Page implements Callable<Integer>, ArchiveHistoryCommand.Backend {

        /**
         * <b>Родительская команда.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Onionall root;

        /**
         * <b>Выводит подкоманды просмотра страницы.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws IOException при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws IOException {
            root.print(Map.of("commands", List.of("show", "history")));
            return 0;
        }

        /**
         * <b>Передаёт чтение истории локальному архиву и печатает ответ.</b>
         *
         * <p>Не выбирает снимок, не исполняет архивное содержимое и не делает сетевых запросов.
         *
         * @param pageId идентификатор страницы или текстового документа
         * @param after идентификатор предыдущей строки истории либо null
         * @param limit размер порции либо null для архивного значения по умолчанию
         * @throws IOException при неверных аргументах или отказе локального архива
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Override
        public void printHistory(String pageId, String after, Integer limit) throws IOException {
            try (var archive = store(root)) {
                root.print(archive.pageHistory(pageId, after, limit));
            }
        }
    }

    /**
     * <b>Вывод одной страницы.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "show", mixinStandardHelpOptions = true,
        description = "Show snapshot metadata, provenance and storage reference; no HTML execution.")
    public static final class ShowPage implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Page parent;

        /**
         * <b>Идентификатор архивной страницы.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        String id;

        /**
         * <b>Точная версия, если не нужна текущая latest.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--snapshot", description = "Verified snapshot ID belonging to this page.")
        String snapshotId;

        /**
         * <b>Читает метаданные страницы, provenance и историю snapshots.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            try (var archive = store(parent.root)) {
                parent.root.print(archive.page(id, snapshotId));
            }
            return 0;
        }
    }

    /**
     * <b>Поиск в локальном каталоге.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "search-local", mixinStandardHelpOptions = true,
        description = "Search URL, titles and extracted text in the local archive only.")
    public static final class SearchLocal implements Callable<Integer> {

        /**
         * <b>Родительская команда.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Onionall root;

        /**
         * <b>Поисковый запрос.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        String query;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--job")
        String job;

        /**
         * <b>Предельное количество элементов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--limit", defaultValue = "50")
        int limit;

        /**
         * <b>Ищет title и extracted_text в H2 без сетевого поиска.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            try (var archive = store(root)) {
                root.print(archive.search(query, job, limit));
            }
            return 0;
        }
    }

    /**
     * <b>Запрос к выбранному поставщику.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "search-provider", mixinStandardHelpOptions = true,
        description = "Prepare an official provider search URL for manual use; no provider HTTP request or scraping.")
    public static final class ProviderSearch implements Callable<Integer> {

        /**
         * <b>Родительская команда.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Onionall root;

        /**
         * <b>Поисковый запрос.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        String query;

        /**
         * <b>Источник результатов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--provider", defaultValue = "ahmia")
        String provider;

        /**
         * <b>Предельное количество элементов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--limit", defaultValue = "20")
        int limit;

        /**
         * <b>Возвращает assisted-ссылку Ahmia без скачивания результатов.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            if (!"ahmia".equals(provider)) {
                throw new IllegalArgumentException("Only assisted Ahmia is supported; no Torch endpoint is configured");
            }
            if (query.isBlank() || query.length() > 256 || limit < 1 || limit > 100) {
                throw new IllegalArgumentException("Require query1..256 characters and limit1..100");
            }
            root.print(new SearchProvider.AssistedAhmia().search(query, limit));
            return 0;
        }
    }

    /**
     * <b>Группа архивных команд.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "archive", mixinStandardHelpOptions = true,
        description = "Import saved HTML or export bounded local metadata.", subcommands = { ImportHtml.class,
        Export.class })
    public static final class Archive implements Callable<Integer> {

        /**
         * <b>Родительская команда.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Onionall root;

        /**
         * <b>Выводит команды импорта и экспорта.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws IOException при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws IOException {
            root.print(Map.of("commands", List.of("import", "export"), "network_requests", 0));
            return 0;
        }
    }

    /**
     * <b>Импорт локального HTML.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "import", mixinStandardHelpOptions = true,
        description = "Archive existing HTML under an approved plan; offline, not proof of a Tor fetch or robots permission.")
    public static final class ImportHtml implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Archive parent;

        /**
         * <b>Файл операции.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        Path file;

        /**
         * <b>Идентификатор плана.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--plan", required = true)
        String plan;

        /**
         * <b>Адрес записи.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--url", required = true)
        String url;

        /**
         * <b>Сохраняет локальный HTML как MANUAL_IMPORT под approved-планом.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("HTML import must be a regular file");
            }
            byte[] body;
            try (var input = Files.newInputStream(file)) {
                body = input.readNBytes(131073);
            }
            if (body.length == 0 || body.length > 131072) {
                throw new IOException("HTML import limited to1..131072 bytes");
            }
            try (var archive = store(parent.root)) {
                var response = new LinkedHashMap<String, Object>(archive.importHtml(plan, url, body,
                    manualLinks(body, url)));
                response.put("import_mode", "MANUAL_IMPORT");
                response.put("transport_verified", false);
                response.put("robots_verified", false);
                response.put("network_requests", 0);
                parent.root.print(response);
            }
            return 0;
        }
    }

    /**
     * <b>Экспорт результатов.</b>
     *
     * <p>Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(name = "export", mixinStandardHelpOptions = true,
        description = "Atomically export bounded snapshot metadata as JSON, refusing overwrite.")
    public static final class Export implements Callable<Integer> {

        /**
         * <b>Группа команд.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        Archive parent;

        /**
         * <b>Идентификатор задания.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--job", required = true)
        String job;

        /**
         * <b>Предельное количество элементов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--limit", defaultValue = "50")
        int limit;

        /**
         * <b>Назначение вывода.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = "--output", required = true)
        Path output;

        /**
         * <b>Атомарно экспортирует bounded метаданные без overwrite.</b>
         *
         * <p>Параметры задаёт Picocli; результат передаётся в Onionall.print.
         *
         * @return код завершения команды
         * @throws Exception при ошибке операции или нарушении контракта
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public Integer call() throws Exception {
            Map<String, Object> summary;
            try (var archive = store(parent.root)) {
                summary = archive.exportSummary(job, limit);
            }
            HtmlFiles.save(new ObjectMapper().writeValueAsBytes(summary), output, false);
            parent.root.print(Map.of("passed", true, "saved", output.toAbsolutePath().toString(),
                "network_requests", 0));
            return 0;
        }
    }
}
