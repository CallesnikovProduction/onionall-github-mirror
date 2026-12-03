// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.URLFrontierGrpc.URLFrontierBlockingStub;
import crawlercommons.urlfrontier.Urlfrontier.*;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.*;

/**
 * <b>Координатор распределённых административных операций
 * и агрегации результатов Frontier.</b>
 *
 * <p>Выполняет операции по фиксированному составу кластера
 * с единым временным бюджетом. Объединяет статистику,
 * результаты удаления и списки сущностей.
 *
 * <p>Не управляет обнаружением узлов, транспортными ресурсами
 * и постоянным хранением. Не обеспечивает распределённую
 * атомарность, откат изменений и согласованный снимок данных.
 * Не используется защищённым Admission backend.
 *
 * @author GPT-6.2 Sol
 * @Reviewer Stephan Kolesnikov
 */
final class ClusterOperations {

    /** Предельное количество уникальных значений при агрегации списков. */
    static final int LIST_LIMIT = 10000;

    /** Собственная копия наблюдаемого состава кластера. */
    private final List<String> membership;

    /** Адрес локального узла Frontier. */
    private final String address;

    /** Поставщик клиентских интерфейсов удалённых узлов. */
    private final Function<String, URLFrontierBlockingStub> frontiers;

    /** Единый предельный срок выполнения распределённой операции. */
    private final Deadline deadline;

    /** Проверенный неизменяемый список удалённых участников. */
    private List<String> peers;

    /**
     * <b>Создаёт контекст одной распределённой операции.</b>
     *
     * <p>Копирует состав кластера и определяет временной бюджет
     * с учётом deadline вызывающей стороны.
     * Не устанавливает соединения с удалёнными узлами.
     *
     * @param membership наблюдаемый состав кластера
     * @param address адрес локального узла
     * @param frontiers поставщик блокирующих gRPC-stub
     */
    ClusterOperations(
            List<String> membership,
            String address,
            Function<String, URLFrontierBlockingStub> frontiers
    ) {
        this.membership = membership == null
                ? null
                : new ArrayList<>(membership);
        this.address = address;
        this.frontiers = frontiers;

        Deadline own = Deadline.after(5, TimeUnit.SECONDS);
        Deadline caller = Context.current().getDeadline();
        deadline = caller == null
                ? own
                : own.minimum(caller);
    }

    /**
     * <b>Проверяет допустимость продолжения операции.</b>
     *
     * <p>Контролирует отмену и истечение deadline.
     * При первом вызове проверяет состав кластера
     * и формирует упорядоченный список удалённых участников.
     * Не проверяет их фактическую доступность.
     *
     * @throws io.grpc.StatusRuntimeException при отмене,
     *         истечении deadline или некорректном membership
     */
    private void ready() {
        if (Context.current().isCancelled()) {
            if (deadline.isExpired())
                throw Status.DEADLINE_EXCEEDED.asRuntimeException();
            throw Status.CANCELLED.asRuntimeException();
        }

        if (deadline.isExpired())
            throw Status.DEADLINE_EXCEEDED.asRuntimeException();

        if (peers == null) {
            if (membership == null || membership.isEmpty())
                throw Status.FAILED_PRECONDITION.asRuntimeException();
            TreeSet<String> snapshot = new TreeSet<>();
            for (String node : membership) {
                if (node == null || node.isBlank())
                    throw Status.FAILED_PRECONDITION.asRuntimeException();
                if (!snapshot.add(node))
                    throw Status.FAILED_PRECONDITION.asRuntimeException();
            }
            if (!snapshot.remove(address))
                throw Status.FAILED_PRECONDITION.asRuntimeException();
            peers = List.copyOf(snapshot);
        }
    }

    /**
     * <b>Предоставляет клиентский интерфейс удалённого узла.</b>
     *
     * <p>Применяет общий deadline распределённой операции.
     * Не выполняет RPC-вызов и не владеет транспортным каналом.
     *
     * @param node адрес удалённого узла
     * @return блокирующий gRPC-stub с установленным deadline
     */
    private URLFrontierBlockingStub remote(
            String node
    ) {
        ready();
        return frontiers.apply(node).withDeadline(deadline);
    }

    /**
     * <b>Выполняет операцию и публикует её RPC-результат.</b>
     *
     * <p>Проверяет допустимость выполнения до и после операции,
     * преобразует исключения в ошибки gRPC и учитывает
     * возможность частичного применения изменений.
     * Не выполняет автоматический откат или повтор запроса.
     *
     * @param observer получатель результата или ошибки
     * @param mutation признак операции изменения состояния
     * @param operation выполняемая операция
     * @param <T> тип возвращаемого результата
     */
    private <T> void reply(
            StreamObserver<T> observer,
            boolean mutation,
            Supplier<T> operation
    ) {
        T result;
        try {
            ready();
            result = operation.get();
            ready();
        } catch (RuntimeException failed) {
            Status status = Status.fromThrowable(failed);
            if (status.getCode() == Status.Code.UNKNOWN) status = Status.UNAVAILABLE;
            observer.onError(status.withDescription(mutation
                    ? "Cluster operation failed; partial application possible; inspect state before retry"
                    : "Cluster read failed; no complete result available"
                    ).withCause(null).asRuntimeException());
            return;
        }
        // Delivery errors belong to the transport; never issue a second terminal event.
        observer.onNext(result);
        observer.onCompleted();
    }

    /**
     * <b>Адаптирует синхронную локальную RPC-операцию
     * к возвращаемому значению.</b>
     *
     * <p>Перехватывает события {@link StreamObserver} и требует
     * ровно одного ненулевого результата с завершением.
     * Не ожидает асинхронные callback-вызовы.
     *
     * @param invocation синхронная операция с получателем результата
     * @param <T> тип результата
     * @return результат локальной операции
     * @throws io.grpc.StatusRuntimeException при ошибке
     *         операции или нарушении контракта ответа
     */
    private static <T> T local(
            Consumer<StreamObserver<T>> invocation
    ) {
        class Result implements StreamObserver<T> {
            T value;
            RuntimeException failure;
            int count;
            boolean complete;

            public void onNext(T item) {
                value = item; count++;
            }

            public void onError(Throwable error) {
                failure = Status.fromThrowable(error).asRuntimeException();
            }

            public void onCompleted() {
                complete = true;
            }
        }

        Result result = new Result();
        invocation.accept(result);

        if (result.failure != null)
            throw result.failure;
        if (
                !result.complete ||
                result.count != 1 ||
                result.value == null
        ) throw Status.INTERNAL.asRuntimeException();

        return result.value;
    }

    /**
     * <b>Проверяет корректность количественного результата.</b>
     *
     * @param value проверяемое значение
     * @return исходное неотрицательное значение
     * @throws io.grpc.StatusRuntimeException при отрицательном значении
     */
    private static long count(long value) {
        if (value < 0)
            throw Status.UNAVAILABLE.asRuntimeException();
        return value;
    }

    /**
     * <b>Складывает значения с контролем переполнения.</b>
     *
     * @param a первое слагаемое
     * @param b второе слагаемое
     * @return точная сумма значений
     * @throws io.grpc.StatusRuntimeException при переполнении long
     */
    private static long add(
            long a, long b
    ) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException overflow) {
            throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
        }
    }

    /**
     * <b>Координирует удаление очереди на узлах кластера.</b>
     *
     * <p>Последовательно выполняет локальные операции удаления
     * на удалённых участниках и текущем узле, суммируя результаты.
     * Не гарантирует атомарность удаления между узлами.
     *
     * @param request параметры удаляемой очереди
     * @param observer получатель общего количества удалённых элементов
     * @param localDelete операция удаления на текущем узле
     */
    void deleteQueue(
            QueueWithinCrawlParams request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer,
            LongSupplier localDelete
    ) {
        reply(observer, true, () -> {
            long total = 0;
            QueueWithinCrawlParams localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers)
                total = add(
                        total,
                        count(remote(node).deleteQueue(localRequest).getValue())
                );

            ready();
            total = add(total, count(localDelete.getAsLong()));
            return crawlercommons.urlfrontier.Urlfrontier.Long
                    .newBuilder()
                    .setValue(total)
                    .build();
        });
    }

    /**
     * <b>Координирует удаление crawl на узлах кластера.</b>
     *
     * <p>Объединяет количественные результаты локальных удалений.
     * При ошибке допускается частичное применение операции.
     * Не восстанавливает ранее удалённые данные.
     *
     * @param request параметры удаляемого crawl
     * @param observer получатель общего результата удаления
     * @param localDelete операция удаления на текущем узле
     */
    void deleteCrawl(
            DeleteCrawlMessage request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer,
            LongSupplier localDelete
    ) {
        reply(observer, true, () -> {
            long total = 0;
            DeleteCrawlMessage localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers)
                total = add(
                        total,
                        count(remote(node).deleteCrawl(localRequest).getValue())
                );

            ready();
            total = add(total, count(localDelete.getAsLong()));
            return crawlercommons.urlfrontier.Urlfrontier.Long
                    .newBuilder()
                    .setValue(total)
                    .build();
        });
    }

    /**
     * <b>Распространяет настройки журналирования по кластеру.</b>
     *
     * <p>Последовательно применяет настройки на удалённых
     * участниках и локальном узле. Не гарантирует одновременное
     * изменение конфигурации всех участников.
     *
     * @param request параметры уровня журналирования
     * @param observer получатель подтверждения или ошибки
     * @param localChange операция изменения локальных настроек
     */
    void setLogLevel(
            LogLevelParams request,
            StreamObserver<Empty> observer,
            Consumer<StreamObserver<Empty>> localChange
    ) {
        reply(observer, true, () -> {
            LogLevelParams localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers)
                remote(node).setLogLevel(localRequest);

            ready();
            return local(localChange);
        });
    }

    /**
     * <b>Агрегирует статистику участников кластера.</b>
     *
     * <p>Суммирует количественные показатели с контролем
     * отрицательных значений и арифметического переполнения.
     * При запросе конкретной очереди допускает её отсутствие
     * на отдельных узлах.
     *
     * <p>Не формирует согласованный снимок состояния кластера
     * на единый момент времени.
     *
     * @param request параметры запрашиваемой статистики
     * @param observer получатель агрегированной статистики
     * @param localRead операция получения локальной статистики
     */
    void getStats(
            QueueWithinCrawlParams request,
            StreamObserver<Stats> observer,
            Consumer<StreamObserver<Stats>> localRead
    ) {
        reply(observer, false, () -> {
            List<Stats> rows = new ArrayList<>();
            QueueWithinCrawlParams localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers) {
                try { rows.add(remote(node).getStats(localRequest)); }
                catch (RuntimeException failure) {
                    if (
                            request.getKey().isEmpty() ||
                            Status.fromThrowable(failure).getCode() != Status.Code.NOT_FOUND
                    ) throw failure;
                }
            }

            ready();
            try {
                rows.add(local(localRead));
            } catch (RuntimeException failure) {
                if (
                        request.getKey().isEmpty() ||
                        Status.fromThrowable(failure).getCode() != Status.Code.NOT_FOUND
                ) throw failure;
            }

            if (rows.isEmpty())
                throw Status.NOT_FOUND.asRuntimeException();
            long queues = 0,
                    size = 0,
                    processing = 0;

            Map<String, java.lang.Long> counts = new TreeMap<>();
            for (Stats row : rows) {
                queues = add(queues, count(row.getNumberOfQueues()));
                size = add(size, count(row.getSize()));
                processing = add(processing, count(row.getInProcess()));

                row.getCountsMap().forEach((name, value) ->
                        counts.put(
                                name,
                                add(counts.getOrDefault(name, 0L),
                                        count(value))
                        )
                );
            }

            if (processing > Integer.MAX_VALUE)
                throw Status.RESOURCE_EXHAUSTED.asRuntimeException();

            return Stats
                    .newBuilder()
                    .setCrawlID(CrawlID.normaliseCrawlID(request.getCrawlID()))
                    .setNumberOfQueues(queues)
                    .setSize(size)
                    .setInProcess((int) processing)
                    .putAllCounts(counts)
                    .build();
        });
    }

    /**
     * <b>Объединяет значения с контролем размера коллекции.</b>
     *
     * <p>Добавляет элементы в упорядоченное множество,
     * исключая дубликаты. Проверяет размер входящего списка
     * и итогового множества. Не возвращает усечённый результат.
     *
     * @param values накопленное множество значений
     * @param incoming значения очередного участника
     * @throws io.grpc.StatusRuntimeException при превышении лимита
     */
    private static void collect(
            TreeSet<String> values,
            List<String> incoming
    ) {
        if (incoming.size() > LIST_LIMIT)
            throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
        values.addAll(incoming);
        if (values.size() > LIST_LIMIT)
            throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
    }

    /**
     * <b>Формирует объединённый список идентификаторов crawl.</b>
     *
     * <p>Собирает значения участников кластера, исключает
     * дубликаты и упорядочивает результат в пределах лимита.
     * Не гарантирует неизменность данных во время сбора.
     *
     * @param request параметры запроса списка
     * @param observer получатель объединённого списка
     * @param localRead операция получения локального списка
     */
    void listCrawls(
            Local request,
            StreamObserver<StringList> observer,
            Consumer<StreamObserver<StringList>> localRead
    ) {
        reply(observer, false, () -> {
            TreeSet<String> values = new TreeSet<>();
            Local localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers)
                collect(
                        values,
                        remote(node).listCrawls(localRequest).getValuesList()
                );

            ready();
            collect(values, local(localRead).getValuesList());
            return StringList.newBuilder().addAllValues(values).build();
        });
    }

    /**
     * <b>Формирует глобальную страницу списка очередей.</b>
     *
     * <p>Собирает ограниченный набор значений со всех участников,
     * исключает дубликаты, сортирует и применяет пагинацию
     * к объединённому результату. При нулевом размере страницы
     * использует значение 100.
     *
     * <p>Не возвращает неполную страницу при превышении лимита
     * агрегации и не обеспечивает согласованный снимок данных.
     *
     * @param request параметры глобальной пагинации
     * @param observer получатель страницы или ошибки
     * @param localRead операция получения локального списка очередей
     */
    void listQueues(
            Pagination request,
            StreamObserver<QueueList> observer,
            Consumer<StreamObserver<QueueList>> localRead
    ) {
        reply(observer, false, () -> {
            long start = request.getStart(),
                    size = request.getSize() == 0 ? 100 : request.getSize();

            if (start < 0 || size < 0)
                throw Status.INVALID_ARGUMENT.asRuntimeException();

            Pagination localRequest = request.toBuilder()
                    .setLocal(true)
                    .setStart(0)
                    .setSize(LIST_LIMIT + 1)
                    .build();

            TreeSet<String> values = new TreeSet<>();
            for (String node : peers)
                collect(
                        values,
                        remote(node).listQueues(localRequest).getValuesList()
                );

            ready();
            collect(values, local(localRead).getValuesList());
            return QueueList
                    .newBuilder()
                    .addAllValues(
                            values
                                    .stream()
                                    .skip(start)
                                    .limit(size)
                                    .collect(java.util.stream.Collectors.toList())
                    )
                    .build();
        });
    }
}
