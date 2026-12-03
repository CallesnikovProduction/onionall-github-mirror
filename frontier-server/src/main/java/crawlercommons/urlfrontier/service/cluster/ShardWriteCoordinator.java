// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import crawlercommons.urlfrontier.URLFrontierGrpc;
import crawlercommons.urlfrontier.Urlfrontier.*;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;

/**
 * <b>Координатор асинхронной записи URL
 * и подтверждений между узлами Frontier.</b>
 *
 * <p>Управляет входящими и исходящими gRPC-потоками,
 * корреляцией запросов, ожидающими подтверждениями,
 * тайм-аутами и отменой операций.
 *
 * <p>Изолирует запросы разных клиентов посредством
 * внутренних идентификаторов и ограничивает обработку
 * подтверждений границами конкретного исходящего потока.
 *
 * <p>Не определяет состав кластера, алгоритм маршрутизации
 * и механизм постоянного хранения. Потеря подтверждения
 * не позволяет установить фактический результат записи.
 *
 * @author GPT-6.2 Sol
 * @Reviewer Stephan Kolesnikov
 */
final class ShardWriteCoordinator implements AutoCloseable {
    static final int MAX_PENDING = 1024;

    /*
    * Функциональное внедрение зависимостей
    * вместо создания дополнительных интерфейсов и фабрик.
    *
    * Для внутреннего package-private компонента функциональные интерфейсы
    * позволяют не плодить дополнительные файлы
    * (вроде ShardRoutingProvider, LocalWriteService и ChannelProvider).
    * */

    /** Определение назначения URL */
    private final Function<URLItem, Route> routing;

    /** Выполнение локальной записи */
    private final Function<URLItem, AckMessage.Status> localWrite;

    /** Получение gRPC-канала */
    private final Function<String, ManagedChannel> channels;

    /** Выполнение операций записи */
    private final Executor executor;

    /** Получение допустимого времени ожидания */
    private final LongSupplier timeoutMillis;

    private final ScheduledThreadPoolExecutor deadlines;
    private final ConcurrentMap<String, Shard> shards = new ConcurrentHashMap<>();
    private final Set<Incoming> incoming = ConcurrentHashMap.newKeySet();

    private final Object lifecycle = new Object() {
        @Override public String toString() {
            return "SHARD_WRITE_COORDINATOR_LOCK_OBJECT";
        }
    };

    private boolean closed;
    private volatile Thread deadlineThread;

    /**
     * <b>Инициализирует координатор распределённой записи.</b>
     *
     * <p>Принимает внешние операции маршрутизации, записи
     * и получения каналов. Создаёт собственный планировщик
     * тайм-аутов. Внешняя очистка каналов не происходит.
     *
     * @param routing операция определения назначения URL
     * @param localWrite операция локальной записи
     * @param channels поставщик gRPC-каналов
     * @param executor внешний исполнитель операций записи
     * @param timeoutMillis поставщик тайм-аута в миллисекундах
     */
    ShardWriteCoordinator(
            Function<URLItem, Route> routing,
            Function<URLItem, AckMessage.Status> localWrite,
            Function<String, ManagedChannel> channels,
            Executor executor,
            LongSupplier timeoutMillis
    ) {
        this(routing, localWrite, channels, executor, timeoutMillis, () -> {});
    }

    /**
     * <b>Инициализирует координатор распределённой записи.</b>
     *
     * <p>Принимает внешние операции маршрутизации, записи
     * и получения каналов. Создаёт собственный планировщик
     * тайм-аутов и периодической очистки потоков.
     *
     * @param routing операция определения назначения URL
     * @param localWrite операция локальной записи
     * @param channels поставщик gRPC-каналов
     * @param executor внешний исполнитель операций записи
     * @param timeoutMillis поставщик тайм-аута в миллисекундах
     * @param cleanChannels операция очистки неактивных каналов
     */
    ShardWriteCoordinator(
            Function<URLItem, Route> routing,
            Function<URLItem, AckMessage.Status> localWrite,
            Function<String, ManagedChannel> channels,
            Executor executor,
            LongSupplier timeoutMillis,
            Runnable cleanChannels
    ) {
        this.routing = routing;
        this.localWrite = localWrite;
        this.channels = channels;
        this.executor = executor;
        this.timeoutMillis = timeoutMillis;

        deadlines = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(
                    task, "frontier-shard-ack-deadlines"
            );

            thread.setDaemon(true);
            deadlineThread = thread;
            return thread;
        });

        deadlines.setRemoveOnCancelPolicy(true);
        deadlines.scheduleWithFixedDelay(
                () -> {
                    long cutoff = System.nanoTime() - TimeUnit.MINUTES.toNanos(1);
                    for (Shard shard : shards.values()) {
                        shard.retireIfIdle(cutoff);
                    }
                    cleanChannels.run();
                    },
                10, 10, TimeUnit.SECONDS
        );
    }

    /**
     * <b>Открывает входящий поток запросов на запись URL.</b>
     *
     * <p>Регистрирует владельца ожидающих подтверждений
     * и подключает обработку отмены клиентского вызова.
     * При закрытии координатора или исчерпании лимита
     * завершает создаваемый поток с ошибкой.
     *
     * @param output получатель подтверждений записи
     * @return обработчик входящих запросов
     */
    StreamObserver<URLItem> open(
            StreamObserver<AckMessage> output
    ) {
        Incoming stream = new Incoming(output);
        synchronized (lifecycle) {
            if (closed) {
                stream.fail(Status.UNAVAILABLE.withDescription("Frontier is closing"));
                return stream;
            }

            if (incoming.size() >= MAX_PENDING) {
                stream.fail(Status.RESOURCE_EXHAUSTED);
                return stream;
            }

            incoming.add(stream);
        }

        if (output instanceof ServerCallStreamObserver<?>) {
            ServerCallStreamObserver<?> call = (ServerCallStreamObserver<?>) output;
            call.setOnCancelHandler(() -> stream.fail(Status.CANCELLED));
            if (call.isCancelled())
                stream.fail(Status.CANCELLED);
        }

        return stream;
    }

    /**
     * <b>Получает или создаёт исходящий поток к узлу.</b>
     *
     * <p>Переиспользует незавершённый экземпляр потока
     * для указанного адреса. Не определяет целевой узел
     * и не проверяет его фактическую доступность.
     *
     * @param target адрес удалённого узла
     * @return экземпляр исходящего потока
     * @throws IllegalStateException если координатор закрыт,
     *         достигнут лимит потоков или новый поток завершён
     */
    private Shard shard(
            String target
    ) {
        synchronized (lifecycle) {
            if (closed)
                throw new IllegalStateException("Frontier is closing");

            Shard existing = shards.get(target);

            if (existing != null && !existing.ended.get())
                return existing;
            if (shards.size() >= MAX_PENDING)
                throw new IllegalStateException("Too many active shard streams");

            Shard created = new Shard(target);
            if (created.ended.get())
                throw new IllegalStateException("Shard stream already ended");

            shards.put(target, created);
            if (created.ended.get())
                shards.remove(target, created);

            return created;
        }
    }

    /**
     * <b>Результат маршрутизации запроса на запись URL.</b>
     *
     * <p>Содержит подготовленный запрос и адрес целевого узла.
     * Отсутствие адреса обозначает локальную запись.
     * Не выполняет маршрутизацию или передачу данных.
     */
    static final class Route {
        final String target; // null means this service
        final URLItem item;

        Route(
                String target,
                URLItem item
        ) {
            this.target = target;
            this.item = item;
        }
    }

    /**
     * <b>Состояние запроса, ожидающего подтверждения записи.</b>
     *
     * <p>Связывает запрос с владельцем входящего потока,
     * внутренним идентификатором корреляции, исходным ID
     * клиента и таймером ожидания.
     *
     * <p>Не представляет состояние постоянного хранилища
     * и не подтверждает успешность записи.
     */
    private final class Pending {
        final Incoming owner;
        final String token = UUID.randomUUID().toString(), original;
        volatile Shard shard;
        ScheduledFuture<?> timeout;

        Pending(
                Incoming owner,
                String original
        ) {
            this.owner = owner;
            this.original = original;
        }

        /**
         * <b>Освобождает ресурсы ожидания подтверждения.</b>
         *
         * <p>Отменяет таймер и удаляет регистрацию запроса
         * из исходящего потока. Не отменяет уже начатую запись
         * и не изменяет сохранённые данные.
         */
        void detach() {
            if (timeout != null)
                timeout.cancel(false);

            Shard remote = shard;

            if (remote != null)
                remote.pending.remove(token, this);
        }
    }

    /**
     * <b>Владелец жизненного цикла входящего gRPC-потока.</b>
     *
     * <p>Управляет регистрацией запросов, отправкой подтверждений,
     * отменой и завершением клиентского потока.
     * Сериализует публикацию событий ответа и защищает
     * переход в терминальное состояние.
     *
     * <p>Не владеет удалёнными каналами и не гарантирует
     * отмену уже выполняемых операций записи.
     */
    private final class Incoming implements StreamObserver<URLItem> {

        private final StreamObserver<AckMessage> output;
        private final Map<String, Pending> pending = new HashMap<>();
        private boolean halfClosed, terminal;

        Incoming(StreamObserver<AckMessage> output) {
            this.output = output;
        }

        @Override public void onNext(
                URLItem item
        ) {
            String original = item.getID().isEmpty()
                    ? (
                            item.hasDiscovered()
                                    ? item.getDiscovered().getInfo()
                                    : item.getKnown().getInfo()
                    ).getUrl()
                    : item.getID();

            Pending request;
            Status registrationFailure = null;

            synchronized (this) {
                if (terminal || halfClosed) return;

                if (pending.size() >= MAX_PENDING) {
                    request = null;
                    registrationFailure = Status.RESOURCE_EXHAUSTED;
                } else {
                    request = new Pending(this, original);
                    pending.put(request.token, request);

                    try {
                        long millis = timeoutMillis.getAsLong();
                        io.grpc.Deadline caller = io.grpc.Context.current().getDeadline();
                        if (caller != null)
                            millis = Math.min(
                                    millis,
                                    Math.max(0, caller.timeRemaining(TimeUnit.MILLISECONDS))
                            );

                        request.timeout = deadlines.schedule(() ->
                                fail(Status.DEADLINE_EXCEEDED
                                        .withDescription("Shard acknowledgement deadline exceeded; " +
                                                "write outcome unknown"),
                                        request
                                ),
                                millis,
                                TimeUnit.MILLISECONDS);
                    } catch (RejectedExecutionException stopping) {
                        registrationFailure = Status.UNAVAILABLE;
                    }
                }
            }

            if (registrationFailure != null) {
                fail(registrationFailure); return;
            }

            try {
                Route route = routing.apply(item);
                if (route == null) {
                    acknowledge(request, AckMessage.Status.SKIPPED);
                    return;
                }

                if (route.target == null) {
                    executor.execute(() -> {
                        if (!owns(request)) return;
                        try {
                            acknowledge(request, localWrite.apply(route.item));
                        } catch (RuntimeException failure) {
                            fail(Status.INTERNAL.withDescription("Local URL write failed"));
                        }
                    });
                } else {
                    assert request != null;
                    shard(route.target).send(
                            request,
                            route.item.toBuilder().setID(request.token).build()
                    );
                }
            } catch (RuntimeException failure) {
                assert Status.UNAVAILABLE != null;
                fail(Status.UNAVAILABLE.withDescription("Frontier shard unavailable"));
            }
        }

        synchronized boolean owns(
                Pending request
        ) {
            return !terminal && pending.get(request.token) == request;
        }

        private final java.util.ArrayDeque<Runnable> events =
                new java.util.ArrayDeque<>();

        private boolean emitting;

        void acknowledge(
                Pending request,
                AckMessage.Status status
        ) {
            synchronized (this) {
                if (terminal || !pending.remove(request.token, request))
                    return;

                request.detach();
                events.add(() -> output.onNext(
                        AckMessage.newBuilder()
                                .setID(request.original)
                                .setStatus(status)
                                .build()
                ));
                completeIfDrained();
            }
            drain();
        }

        void fail(
                Status status
        ) {
            fail(status, null);
        }

        private void fail(
                Status status,
                Pending required
        ) {
            synchronized (this) {
                if (terminal ||
                        (required != null &&
                                pending.get(required.token) != required)
                ) return;

                terminal = true;
                for (Pending request : pending.values())
                    request.detach();

                pending.clear();
                incoming.remove(this);
                events.add(() -> output.onError(status.asRuntimeException()));
            }
            drain();
        }

        private void completeIfDrained() {
            if (!terminal && halfClosed && pending.isEmpty()) {
                terminal = true;
                incoming.remove(this);
                events.add(output::onCompleted);
            }
        }

        private void drain() {
            synchronized (this) {
                if (emitting) return;
                emitting = true;
            }

            for (;;) {
                Runnable event;
                synchronized (this) {
                    event = events.poll();
                    if (event == null) {
                        emitting = false;
                        return;
                    }
                }

                try {
                    event.run();
                } catch (RuntimeException disconnected) {
                    synchronized (this) {
                        terminal = true;
                        for (Pending request : pending.values())
                            request.detach();

                        pending.clear();
                        events.clear();
                        incoming.remove(this);
                        emitting = false;
                    }
                    return;
                }
            }
        }

        @Override public void onError(
                Throwable failure
        ) {
            fail(Status.CANCELLED);
        }

        @Override public void onCompleted() {
            if (Thread.currentThread().isInterrupted()) {
                fail(Status.CANCELLED);
                return;
            }

            synchronized (this) {
                halfClosed = true;
                completeIfDrained();
            }
            drain();
        }
    }

    /**
     * <b>Владелец исходящего gRPC-потока к узлу Frontier.</b>
     *
     * <p>Управляет последовательной отправкой запросов,
     * корреляцией полученных подтверждений и завершением
     * конкретного экземпляра потока.
     *
     * <p>Не владеет самим gRPC-каналом, не определяет
     * принадлежность очередей узлам и не гарантирует
     * успешную запись при потере соединения.
     */
    private final class Shard implements StreamObserver<AckMessage> {

        final String target;

        final AtomicBoolean ended = new AtomicBoolean();
        final AtomicBoolean writing = new AtomicBoolean();

        volatile long lastUse = System.nanoTime();
        final ConcurrentMap<String, Pending> pending = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<Runnable> writeQueue = new ConcurrentLinkedQueue<>();
        final StreamObserver<URLItem> output;

        Shard(String target) {
            this.target = target;
            output = URLFrontierGrpc.newStub(channels.apply(target))
                                    .putURLs(this);
        }

        void send(
                Pending request,
                URLItem item
        ) {
            synchronized (this) {
                lastUse = System.nanoTime();
                request.shard = this;
                pending.put(request.token, request);
            }

            if (!request.owner.owns(request)) {
                pending.remove(request.token, request);
                return;
            }

            enqueue(() -> {
                if (ended.get()) {
                    pending.remove(request.token, request);
                    request.owner.fail(Status.UNAVAILABLE.withDescription("Shard stream ended"));
                    return;
                }
                if (!request.owner.owns(request)) {
                    pending.remove(request.token, request);
                    return;
                }
                try {
                    output.onNext(item);
                } catch (RuntimeException failure) {
                    finish(Status.UNAVAILABLE);
                }
            });
        }

        private void enqueue(
                Runnable action
        ) {
            writeQueue.add(action);
            if (!writing.compareAndSet(false, true))
                return;
            try {
                executor.execute(this::drainWrites);
            } catch (RuntimeException rejected) {
                writeQueue.clear();
                writing.set(false);
                finish(Status.UNAVAILABLE);
            }
        }

        private void drainWrites() {
            for (;;) {
                Runnable action;
                while ((action = writeQueue.poll()) != null)
                    action.run();

                writing.set(false);

                if (
                        writeQueue.isEmpty() ||
                        !writing.compareAndSet(false, true)
                ) return;
            }
        }

        @Override public void onNext(
                AckMessage ack
        ) {
            lastUse = System.nanoTime();
            Pending request = pending.remove(ack.getID());
            if (request != null)
                request.owner.acknowledge(request, ack.getStatus());
        }

        @Override public void onError(
                Throwable error
        ) {
            finish(Status.UNAVAILABLE.withDescription(
                    "Shard stream failed; write outcome unknown"
            ));
        }

        @Override public void onCompleted() {
            finish(Status.UNAVAILABLE.withDescription(
                    "Shard stream ended before pending acknowledgements"
            ));
        }

        void finish(
                Status status
        ) {
            if (!ended.compareAndSet(false, true))
                return;

            shards.remove(target, this);
            for (Pending request : pending.values()) {
                if (pending.remove(request.token, request))
                    request.owner.fail(status);
            }
        }

        void retireIfIdle(
                long cutoff
        ) {
            synchronized (this) {
                if (
                        !pending.isEmpty() ||
                                lastUse >= cutoff ||
                                !ended.compareAndSet(false, true)
                ) return;
            }

            shards.remove(target, this);
            enqueue(() -> {
                try {
                    output.onCompleted();
                } catch (RuntimeException disconnected) { /* already closed */ }
            });
        }

        void close() {
            finish(Status.UNAVAILABLE.withDescription("Frontier is closing"));
            enqueue(() -> {
                try {
                    output.onError(Status.CANCELLED.asRuntimeException());
                } catch (RuntimeException disconnected) { /* transport already closed */ }
            });
        }
    }

    /**
     * <b>Запрашивает завершение работы координатора.</b>
     *
     * <p>Прекращает приём новых потоков, завершает ожидание
     * подтверждений и инициирует закрытие исходящих потоков.
     * Останавливает собственный планировщик тайм-аутов.
     *
     * <p>Не закрывает внешний исполнитель и gRPC-каналы.
     * Не гарантирует отмену уже начатых операций записи.
     * При вызове из собственного потока планировщика
     * не ожидает его завершения.
     *
     * @throws IOException если планировщик не завершился
     *         за отведённое время ожидания
     */
    @Override public void close() throws IOException {
        List<Shard> closing;
        synchronized (lifecycle) {
            closed = true;
            closing = new ArrayList<>(shards.values());
            shards.clear();
        }

        for (Incoming stream : incoming)
            stream.fail(Status.UNAVAILABLE.withDescription("Frontier is closing"));
        for (Shard remote : closing)
            remote.close();

        deadlines.shutdownNow();
        if (Thread.currentThread() == deadlineThread)
            return; // this owned callback must unwind before its worker can terminate

        boolean interrupted = false;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);

        try {
            while (!deadlines.isTerminated()) {
                long left = end - System.nanoTime();
                if (left <= 0)
                    throw new IOException("Shard deadline executor did not terminate");

                try {
                    deadlines.awaitTermination(left, TimeUnit.NANOSECONDS);
                } catch (InterruptedException cancelled) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }
}
