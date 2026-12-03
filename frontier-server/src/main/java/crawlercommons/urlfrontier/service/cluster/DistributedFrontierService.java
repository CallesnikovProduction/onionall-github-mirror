// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.cache.RemovalListener;
import com.google.common.cache.RemovalNotification;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.URLFrontierGrpc;
import crawlercommons.urlfrontier.URLFrontierGrpc.URLFrontierBlockingStub;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage;
import crawlercommons.urlfrontier.Urlfrontier.Empty;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.Local;
import crawlercommons.urlfrontier.Urlfrontier.LogLevelParams;
import crawlercommons.urlfrontier.Urlfrontier.Pagination;
import crawlercommons.urlfrontier.Urlfrontier.QueueList;
import crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams;
import crawlercommons.urlfrontier.Urlfrontier.Stats;
import crawlercommons.urlfrontier.Urlfrontier.StringList;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.service.AbstractFrontierService;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/**
 * <b>Базовый сервис распределённой маршрутизации
 * и координации операций Frontier.</b>
 *
 * <p>Определяет назначение запросов на основании состава
 * кластера, управляет исходящими gRPC-каналами и делегирует
 * асинхронную запись и распределённые административные операции.
 *
 * <p>Не реализует постоянное хранение, обнаружение узлов,
 * миграцию данных и распределённый консенсус.
 * Представляет альтернативный upstream-backend,
 * не являющийся защищённым Admission backend.
 *
 * @author GPT-6.2 Sol
 * @Reviewer Stephan Kolesnikov
 */
public abstract class DistributedFrontierService
        extends AbstractFrontierService {

    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(DistributedFrontierService.class);

    /** Признак использования распределённого режима Frontier. */
    protected boolean clusterMode = false;

    /** Монитор согласования создания и закрытия gRPC-каналов. */
    private final Object channelLifecycle = new Object();

    /**
     * Реестр принадлежащих сервису каналов независимо
     * от их присутствия в кеше.
     */
    private final Set<ManagedChannel> ownedChannels = new HashSet<>();

    /** Признак прекращения создания новых каналов. */
    private boolean channelsClosed;

    /**
     * <b>Создаёт и регистрирует исходящие gRPC-каналы.</b>
     *
     * <p>Согласует создание ресурсов с завершением работы сервиса.
     * Использует транспорт без TLS и не обеспечивает
     * аутентификацию удалённого узла.
     */
    private final CacheLoader<String, ManagedChannel> channelLoader =
            new CacheLoader<>() {
                @Override public ManagedChannel load(
                        String target
                ) {
                    synchronized (channelLifecycle) {
                        if (channelsClosed || isClosing())
                            throw new IllegalStateException("Frontier is closing");

                        ManagedChannel channel = ManagedChannelBuilder
                                .forTarget(target)
                                .usePlaintext()
                                .build();

                        ownedChannels.add(channel);
                        return channel;
                    }
                }
            };

    /**
     * <b>Инициирует закрытие удалённых из кеша каналов.</b>
     *
     * <p>Удаляет завершившиеся каналы из реестра владения.
     * Не ожидает фактического завершения транспорта.
     */
    private final RemovalListener<String, ManagedChannel> channelRemovalListener =
            new RemovalListener<String, ManagedChannel>() {
                @Override
                public void onRemoval(RemovalNotification<String, ManagedChannel> n) {
                    synchronized (channelLifecycle) {

                        assert n.getValue() != null;

                        // TODO(CLUSTER-001): Согласовать жизненный цикл кешируемого
                        //  канала с активными RPC-потоками. Истечение TTL не должно
                        //  принудительно завершать используемый транспорт.
                        n.getValue().shutdownNow();
                        if (n.getValue().isTerminated()) ownedChannels.remove(n.getValue());
                    }
                }
            };

    /**
     * <b>Кеш переиспользуемых gRPC-каналов по адресам узлов.</b>
     *
     * <p>Ограничивает количество кешируемых соединений
     * и инициирует их закрытие при вытеснении.
     * Не представляет состояние доступности узлов.
     */
    private final LoadingCache<String, ManagedChannel> channelCache = CacheBuilder
            .newBuilder()
            .maximumSize(1024)
            .expireAfterAccess(1, TimeUnit.MINUTES)
            .removalListener(channelRemovalListener)
            .build(channelLoader);

    /**
     * <b>Координатор асинхронных операций записи.</b>
     *
     * <p>Управляет потоками запросов, корреляцией подтверждений,
     * отменой и тайм-аутами. Использует предоставленные сервисом
     * маршрутизацию, локальную запись и gRPC-каналы.
     */
    private final ShardWriteCoordinator writes = new ShardWriteCoordinator(
            this::routeForWrite,
            this::putURLItem,
            channelCache::getUnchecked,
            writeExecutorService,
            this::acknowledgementTimeoutMillis,
            () -> {
                channelCache.cleanUp();
                synchronized (channelLifecycle) {
                    ownedChannels.removeIf(ManagedChannel::isTerminated);
                }
            }
    );

    /**
     * <b>Предоставляет клиентский интерфейс удалённого Frontier.</b>
     *
     * <p>Создаёт блокирующий gRPC-stub поверх кешируемого канала.
     * Не выполняет RPC-вызов и не устанавливает его deadline.
     *
     * @param target адрес удалённого узла
     * @return блокирующий gRPC-stub
     */
    private URLFrontierBlockingStub getFrontier(
            String target
    ) {
        return URLFrontierGrpc.newBlockingStub(
                channelCache.getUnchecked(target)
        );
    }

    /**
     * <b>Определяет допустимое время ожидания подтверждения.</b>
     *
     * <p>Задаёт базовый тайм-аут координатора записи.
     * Не ограничивает непосредственно продолжительность
     * операции в постоянном хранилище.
     *
     * @return тайм-аут подтверждения в миллисекундах ({@code 60000})
     */
    long acknowledgementTimeoutMillis() { return 60_000; }

    /**
     * <b>Определяет назначение запроса на запись URL.</b>
     *
     * <p>Нормализует ключ очереди и идентификатор crawl,
     * проверяет состав кластера и вычисляет целевой узел
     * посредством хеширования.
     *
     * <p>Не выполняет запись, передачу запроса
     * или миграцию ранее сохранённых данных.
     *
     * @param value исходный запрос на запись URL
     * @return маршрут с нормализованным запросом
     *         или {@code null}, если ключ определить невозможно
     * @throws IllegalStateException при некорректном составе кластера
     */
    private ShardWriteCoordinator.Route routeForWrite(
            URLItem value
    ) {
        URLInfo info = value.hasDiscovered()
                ? value.getDiscovered().getInfo()
                : value.getKnown().getInfo();

        String key = info.getKey().isEmpty()
                ? provideMissingKey(info.getUrl())
                : info.getKey();

        if (key == null)
            return null;

        String crawl = CrawlID.normaliseCrawlID(info.getCrawlID());
        info = info.toBuilder().setKey(key).setCrawlID(crawl).build();

        URLItem normalized = value.hasDiscovered()
                ? value.toBuilder().setDiscovered(
                        value.getDiscovered().toBuilder().setInfo(info)
                  ).build()
                : value.toBuilder().setKnown(
                        value.getKnown().toBuilder().setInfo(info)
                  ).build();

        java.util.List<String> nodes = getNodes(); // immutable membership generation, captured once
        if (
                nodes == null ||
                        nodes.isEmpty() ||
                        nodes.stream().anyMatch(node -> node == null || node.isBlank()) ||
                        new HashSet<>(nodes).size() != nodes.size() ||
                        !nodes.contains(address)
        ) throw new IllegalStateException("Current Frontier must be present in shard membership");

        int partition = Math.abs(QueueWithinCrawl.get(key, crawl).toString().hashCode() % nodes.size());
        String target = nodes.get(partition);

        return new ShardWriteCoordinator.Route(target.equals(address)
                ? null
                : target, normalized);
    }

    /**
     * <b>Удаляет очередь в локальном или распределённом режиме.</b>
     *
     * <p>Выбирает область выполнения по конфигурации сервиса
     * и признаку локального запроса. Распределённое удаление
     * не является атомарной операцией между узлами.
     *
     * @param request параметры удаляемой очереди
     * @param responseObserver получатель результата или ошибки
     */
    @Override public void deleteQueue(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> responseObserver
    ) {
        if (request.getLocal() || !clusterMode) {
            localDeletion(() -> deleteLocalQueue(
                    QueueWithinCrawl.get(request.getKey(), request.getCrawlID())),
                    responseObserver
            );
            return;
        }
        new ClusterOperations(getNodes(), address, this::getFrontier)
                .deleteQueue(
                        request, responseObserver,
                        () -> deleteLocalQueue(
                                QueueWithinCrawl.get(request.getKey(), request.getCrawlID())
                        )
                );
    }

    /**
     * <b>Выполняет локальное удаление с публикацией RPC-результата.</b>
     *
     * <p>Преобразует отрицательный результат или исключение
     * операции в ошибку gRPC.
     * Не управляет транзакциями постоянного хранилища.
     *
     * @param operation операция локального удаления
     * @param observer получатель результата или ошибки
     */
    private static void localDeletion(
            java.util.function.LongSupplier operation,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer
    ) {
        final long count;
        try {
            count = operation.getAsLong();
            if (count < 0)
                throw new IllegalStateException("Deletion did not complete");
        } catch (RuntimeException failed) {
            observer.onError(io.grpc.Status.UNAVAILABLE
                    .withDescription("Local deletion failed")
                    .asRuntimeException()
            );
            return;
        }

        observer.onNext(crawlercommons.urlfrontier.Urlfrontier.Long
                .newBuilder()
                .setValue(count)
                .build());
        observer.onCompleted();
    }

    /**
     * <b>Выполняет удаление очереди в локальном хранилище.</b>
     *
     * <p>Конкретный механизм удаления определяется наследником.
     * Не распространяет операцию на другие узлы кластера.
     *
     * @param qc идентификатор очереди в пределах crawl
     * @return количество удалённых элементов при успехе;
     *         отрицательное значение обозначает неуспешное удаление
     */
    protected abstract int deleteLocalQueue(
            final QueueWithinCrawl qc
    );

    /**
     * <b>Удаляет данные указанного crawl.</b>
     *
     * <p>Делегирует выполнение локальному или распределённому
     * механизму удаления. Не гарантирует атомарность операции
     * между участниками кластера.
     *
     * @param message параметры удаляемого crawl
     * @param responseObserver получатель результата или ошибки
     */
    @Override public void deleteCrawl(
            crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage message,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long>
                    responseObserver
    ) {
        if (!clusterMode) {
            super.deleteCrawl(message, responseObserver);
            return;
        }

        if (message.getLocal()) {
            localDeletion(
                    () ->
                            deleteLocalCrawl(CrawlID.normaliseCrawlID(message.getValue())),
                    responseObserver
            );
            return;
        }
        new ClusterOperations(getNodes(), address, this::getFrontier)
                .deleteCrawl(
                        message, responseObserver,
                        () -> deleteLocalCrawl(CrawlID.normaliseCrawlID(message.getValue()))
                );
    }

    /**
     * <b>Выполняет удаление crawl из локального хранилища.</b>
     *
     * <p>Делегирует реализацию удаления конкретному наследнику.
     * Не выполняет распределённую координацию.
     *
     * @param crawlID нормализованный идентификатор crawl
     * @return количество удалённых элементов при успехе;
     *         отрицательное значение обозначает неуспешное удаление
     */
    protected abstract long deleteLocalCrawl(String crawlID);

    /**
     * <b>Предоставляет локальную или агрегированную статистику Frontier.</b>
     *
     * <p>Выбирает область сбора статистики и делегирует
     * объединение результатов распределённому компоненту.
     * Не гарантирует единый момент наблюдения всех узлов.
     *
     * @param request параметры запрашиваемой статистики
     * @param responseObserver получатель статистики или ошибки
     */
    @Override public void getStats(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<Stats> responseObserver
    ) {
        if (request.getLocal() || !clusterMode) {
            super.getStats(request, responseObserver);
            return;
        }
        new ClusterOperations(
                getNodes(),
                address,
                this::getFrontier
        ).getStats(
                request, responseObserver, observer ->
                        super.getStats(
                                request.toBuilder().setLocal(true).build(),
                                observer
                        )
        );
    }

    /**
     * <b>Изменяет уровень журналирования Frontier.</b>
     *
     * <p>Применяет настройки локально или распространяет
     * их на участников кластера. Не гарантирует атомарное
     * изменение конфигурации всех узлов.
     *
     * @param request параметры уровня журналирования
     * @param responseObserver получатель подтверждения или ошибки
     */
    @Override public void setLogLevel(
            LogLevelParams request,
            StreamObserver<Empty> responseObserver
    ) {
        if (request.getLocal() || !clusterMode) {
            super.setLogLevel(request, responseObserver);
            return;
        }
        new ClusterOperations(getNodes(), address, this::getFrontier).setLogLevel(
                request, responseObserver, observer ->
                        super.setLogLevel(
                                request.toBuilder().setLocal(true).build(),
                                observer
                        )
        );
    }

    /**
     * <b>Предоставляет список идентификаторов crawl.</b>
     *
     * <p>Получает локальный список или делегирует сбор
     * сведений по участникам кластера.
     * Не гарантирует неизменность данных во время сбора.
     *
     * @param request параметры области поиска
     * @param responseObserver получатель списка или ошибки
     */
    @Override public void listCrawls(
            crawlercommons.urlfrontier.Urlfrontier.Local request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.StringList>
                    responseObserver
    ) {
        if (request.getLocal() || !clusterMode) {
            super.listCrawls(request, responseObserver);
            return;
        }
        new ClusterOperations(getNodes(), address, this::getFrontier).listCrawls(
                request, responseObserver, observer ->
                        super.listCrawls(
                                request.toBuilder().setLocal(true).build(),
                                observer
                        )
        );
    }

    /**
     * <b>Предоставляет страницу списка очередей Frontier.</b>
     *
     * <p>Сохраняет базовую пагинацию для локальных запросов.
     * В распределённом режиме делегирует сбор и формирование
     * общей страницы компоненту {@link ClusterOperations}.
     *
     * @param request параметры пагинации и области поиска
     * @param responseObserver получатель страницы или ошибки
     */
    public void listQueues(
            crawlercommons.urlfrontier.Urlfrontier.Pagination request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.QueueList>
                    responseObserver
    ) {
        if (request.getLocal() || !clusterMode) {
            super.listQueues(request, responseObserver);
            return;
        }
        new ClusterOperations(getNodes(), address, this::getFrontier).listQueues(
                request, responseObserver, observer ->
                        super.listQueues(
                                request.toBuilder()
                                        .setLocal(true)
                                        .setStart(0)
                                        .setSize(ClusterOperations.LIST_LIMIT + 1)
                                        .build(),
                                observer
                        )
        );
    }

    /**
     * <b>Завершает работу распределённого сервиса Frontier.</b>
     *
     * <p>Прекращает создание каналов, останавливает координатор
     * записи и базовый сервис, инициирует закрытие принадлежащих
     * сервису каналов и ограниченно ожидает их завершения.
     *
     * <p>Не гарантирует отмену уже выполненных удалённых операций.
     * Сохраняет статус прерывания вызывающего потока.
     *
     * @throws IOException при ошибке завершения компонентов
     *         или превышении времени ожидания закрытия каналов
     */
    @Override public void close() throws IOException {
        synchronized (channelLifecycle) {
            channelsClosed = true;
        }

        IOException failure = null;
        try {
            writes.close();
        } catch (IOException stopping) {
            failure = stopping;
        }

        try {
            super.close();
        } catch (IOException stopping) {
            if (failure == null)
                failure = stopping;
            else failure.addSuppressed(stopping);
        }

        Set<ManagedChannel> closing;
        synchronized (channelLifecycle) {
            closing = new HashSet<>(ownedChannels);
            for (ManagedChannel channel : closing)
                channel.shutdownNow();
        }

        channelCache.invalidateAll();
        boolean interrupted = false;

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            for (ManagedChannel channel : closing) {
                while (!channel.isTerminated()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        IOException timeout = new IOException("Frontier channel did not terminate");
                        if (failure == null)
                            failure = timeout;
                        else failure.addSuppressed(timeout);
                        break;
                    }
                    try {
                        channel.awaitTermination(remaining, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException cancelled) {
                        interrupted = true;
                    }
                }
                if (channel.isTerminated())
                    synchronized (channelLifecycle) {
                    ownedChannels.remove(channel);
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }

        if (failure != null)
            throw failure;
    }

    /**
     * <b>Открывает поток запросов на запись URL.</b>
     *
     * <p>В локальном режиме использует базовую реализацию.
     * В распределённом режиме передаёт управление координатору
     * асинхронной записи и подтверждений.
     *
     * <p>Не предоставляет гарантию exactly-once и не определяет
     * результат записи при потере подтверждения.
     *
     * @param responseObserver получатель подтверждений записи
     * @return обработчик входящего потока URL
     */
    @Override public StreamObserver<URLItem> putURLs(
            StreamObserver<AckMessage> responseObserver
    ) {
        if (!clusterMode)
            return super.putURLs(responseObserver);

        putURLs_calls.inc();
        return writes.open(responseObserver);
    }

    /**
     * <b>Выполняет запись URL в локальном хранилище.</b>
     *
     * <p>Конкретная семантика записи и её долговечности
     * определяется реализацией наследника.
     * Не выполняет маршрутизацию между узлами.
     *
     * @param item запрос на запись URL
     * @return статус выполнения локальной операции
     */
    protected abstract Status putURLItem(URLItem item);

    /**
     * <b>Инициализирует распределённый сервис Frontier.</b>
     *
     * <p>Передаёт конфигурацию и параметры локального узла
     * базовому сервису. Не гарантирует доступность
     * удалённых участников кластера.
     *
     * @param configuration конфигурация сервиса
     * @param host адрес локального узла
     * @param port порт локального сервиса
     */
    public DistributedFrontierService(
            final Map<String, String> configuration,
            String host,
            int port
    ) {
        super(configuration, host, port);
    }

    /**
     * <b>Создаёт сервис без явно заданной конфигурации.</b>
     *
     * <p>Делегирует инициализацию основному конструктору
     * с пустым набором параметров.
     *
     * @param host адрес локального узла
     * @param port порт локального сервиса
     */
    public DistributedFrontierService(
            String host,
            int port
    ) {
        this(new HashMap<String, String>(), host, port);
    }
}
