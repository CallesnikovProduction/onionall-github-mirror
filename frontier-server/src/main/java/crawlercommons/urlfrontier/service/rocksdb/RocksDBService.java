// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.GetParams;
import crawlercommons.urlfrontier.Urlfrontier.Stats;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest;
import crawlercommons.urlfrontier.service.AbstractFrontierService;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.slf4j.LoggerFactory;

/**
 * <b>Служба Frontier с постоянным хранением в RocksDB и допуском Admission.</b>
 *
 * <p>Сохраняет внешний контракт исходной реализации Crawler-commons и
 * координирует запись расписания, выдачу URL, удаление очередей и остановку.
 * Восстановление счётчиков передаётся QueueRecovery, кодирование ключей и
 * чтение состояния расписания — UrlIndex.</p>
 *
 * <p>Границы ответственности: служба остаётся владельцем базы, дескрипторов,
 * блокировок и жизненного цикла. AdmissionLedger владеет проверками допуска
 * и общей пакетной записью резервирования; вспомогательные компоненты
 * заимствуют ресурсы и не образуют отдельный планировщик.</p>
 *
 * @author GPT-6.1 Sol
 * @Reviewer Stephan Kolesnikov
 */
public class RocksDBService extends AbstractFrontierService {

    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(RocksDBService.class);

    static {
        RocksDB.loadLibrary();
    }

    /** Открытая база; принадлежит службе и закрывается после остановки Admission. */
    private final RocksDB rocksDB;

    /** Восстановление и сохранение очередей; нативные дескрипторы остаются у службы. */
    private final QueueRecovery queueRecovery;

    /** Ключи и чтение расписания; не владеет нативными ресурсами или блокировками. */
    private final UrlIndex urlIndex;

    /** Общий монитор Admission, записи статусов и закрытия; берётся до монитора URL. */
    final Object admissionLock = new Object();

    /** Запрещает новые операции Admission до ожидания унаследованных пулов. */
    private volatile boolean admissionStopping;

    /** Флаг завершённого освобождения ресурсов; доступ только под admissionLock. */
    private boolean admissionClosed;
    private boolean nativeClosing;

    /** Проверки допуска и постоянное состояние; все вызовы защищены admissionLock. */
    AdmissionLedger admission;

    private final FrontierStorage storage;

    // Использует конфигурацию по умолчанию.
    public RocksDBService(
            String host,
            int port
    ) {
        this(new HashMap<>(), host, port);
    }

    /**
     * <b>Открывает базу и восстанавливает очереди до публикации службы.</b>
     *
     * <p>Сохраняет порядок семейств столбцов и запрет неявной миграции.
     * Вспомогательные компоненты получают уже открытые дескрипторы.</p>
     *
     * @param configuration параметры хранилища, Admission и унаследованных пулов
     * @param host адрес службы в существующем контракте Frontier
     * @param port порт службы
     * @throws IllegalArgumentException при запрещённой очистке или миграции
     */
    public RocksDBService(
            final Map<String, String> configuration,
            String host,
            int port
    ) {

        // Настройка унаследованных пулов чтения и записи остаётся в базовом классе.
        super(configuration, host, port);

        FrontierStorage opened = null;
        try {
            opened = FrontierStorage.open(configuration);
            storage = opened;
            rocksDB = storage.db;
            urlIndex = new UrlIndex(rocksDB, storage.urls, storage.scheduled, storage.metadata);
            queueRecovery = new QueueRecovery(rocksDB, storage.urls, storage.scheduled,
                    storage.metadata, getQueues());
            admission = new AdmissionLedger(this, rocksDB, storage.ledger);
            admission.readOnly = "true".equals(configuration.get("admission.readonly"));
            queueRecovery.scan(true);
            admission.validateStoredState();
            validateStoredScheduling();
        } catch (RuntimeException | Error failure) {
            if (opened != null) try { opened.close(); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            try { super.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @Override protected Status putURLItem(final URLItem value) {
        if (admissionStopping) return Status.FAIL;

        synchronized (admissionLock) {
            if (admissionStopping) return Status.FAIL;
            if (!admission.permitsLegacy(value)) return Status.FAIL;

            return putLegacyURLItem(value);
        }
    }

    private Status putLegacyURLItem(final URLItem value) {

        if (isClosing()) {
            return Status.FAIL;
        }

        long nextFetchDate;
        boolean discovered = true;
        URLInfo info;

        putURLs_urls_count.inc();

        if (value.hasDiscovered()) {
            putURLs_discovered_count.labels("true").inc();
            info = value.getDiscovered().getInfo();
            nextFetchDate = Instant.now().getEpochSecond();
        } else {
            putURLs_discovered_count.labels("false").inc();
            KnownURLItem known = value.getKnown();
            info = known.getInfo();
            nextFetchDate = known.getRefetchableFromDate();
            discovered = Boolean.FALSE;
        }

        String Qkey = info.getKey();
        final String url = info.getUrl();
        final String crawlID = CrawlID.normaliseCrawlID(info.getCrawlID());

        // Если ключ очереди не задан, используем имя хоста URL.
        if (Qkey.isEmpty()) {
            LOG.debug("key missing for {}", url);
            Qkey = provideMissingKey(url);
            if (Qkey == null) {
                LOG.error("Malformed URL {}", url);
                return Status.SKIPPED;
            }
            // Сохраняем вычисленный ключ и нормализованный идентификатор обхода в URLInfo.
            info = URLInfo.newBuilder(info).setKey(Qkey).setCrawlID(crawlID).build();
        }

        LOG.debug("putURLItem -> {} with key {} in crawl {}", url, Qkey, crawlID);

        // Ограничение длины ключа является частью существующего контракта.
        if (Qkey.length() > 255) {
            LOG.error("Key too long: {}", Qkey);
            return Status.SKIPPED;
        }

        final QueueWithinCrawl qk = QueueWithinCrawl.get(Qkey, crawlID);

        final byte[] existenceKey = urlIndex.existenceKey(qk, url);
        {
            // Проверяем существующий указатель внутри границы пакетной записи.
            try (
                    WriteBatch writeBatch = new WriteBatch();
                    WriteOptions writeOps = new WriteOptions().setSync(true)
            ) {

                if (isClosing()) {
                    return Status.FAIL;
                }
                byte[] schedulingKey = rocksDB.get(existenceKey);
                final byte[] oldSchedulingKey = schedulingKey;

                // Повторное обнаружение известного URL не меняет расписание.
                if (schedulingKey != null && discovered) {
                    putURLs_alreadyknown_count.inc();
                    return Status.SKIPPED;
                }

                // Метаданные очереди публикуются после успешной пакетной записи.

                // Обновление известного URL удаляет прежнюю запись расписания.
                // Её ключ хранится значением в семействе default.
                if (schedulingKey != null) {
                    if (isClosing()) {
                        return Status.FAIL;
                    }
                    writeBatch.delete(storage.scheduled, schedulingKey);
                    // Счётчики изменяются только после успешного rocksDB.write.

                }

                // Обновление с nextFetchDate == 0 означает отсутствие новой даты выдачи.
                // Для остальных записей сохраняется прежний формат ключа расписания.
                if (!discovered && nextFetchDate == 0) {
                    // URL больше не запланирован; пустой указатель сохраняет факт существования.
                    // Пустое значение не является доказательством успешного завершения.
                    schedulingKey = new byte[] {};

                } else {
                    // Новый либо повторно запланированный URL получает ключ с датой.
                    // Кодирование ключа делегировано без изменения постоянного формата.
                    schedulingKey = urlIndex.schedulingKey(qk, nextFetchDate, url);

                    // Новая запись расписания входит в тот же WriteBatch, что и указатель.
                    if (isClosing()) {
                        return Status.FAIL;
                    }

                    writeBatch.put(
                            storage.scheduled,
                            schedulingKey,
                            info.toByteArray()
                    );
                }

                if (isClosing()) {
                    return Status.FAIL;
                }

                // Указатель URL обновляется в том же пакете.
                writeBatch.put(storage.urls, existenceKey, schedulingKey);

                QueueMetadata.SchedulingState previous = oldSchedulingKey == null
                        ? QueueMetadata.SchedulingState.ABSENT : oldSchedulingKey.length == 0
                        ? QueueMetadata.SchedulingState.COMPLETED : QueueMetadata.SchedulingState.ACTIVE;
                boolean completed = !discovered && nextFetchDate == 0;
                QueueMetadata.SchedulingState next = completed ? QueueMetadata.SchedulingState.COMPLETED
                        : QueueMetadata.SchedulingState.ACTIVE;
                synchronized (getQueues()) {
                    QueueMetadata queueMD = (QueueMetadata) getQueues().get(qk);
                    if (queueMD == null) queueMD = new QueueMetadata();
                    synchronized (queueMD) {
                        queueMD.validateTransition(previous, next);
                        rocksDB.write(writeOps, writeBatch);
                        getQueues().putIfAbsent(qk, queueMD);
                        queueMD.transition(url, previous, next);
                    }
                }
                if (completed) putURLs_completed_count.inc();

            } catch (RocksDBException e) {
                LOG.error("RocksDB exception", e);
                return Status.FAIL;
            }
        }

        return Status.OK;
    }

    /** Rejects negative bounds before the shared RPC path can reserve URLs. */
    @Override
    public void getURLs(GetParams request,
            StreamObserver<URLInfo> observer) {
        if (request.getMaxQueues() < 0 || request.getMaxUrlsPerQueue() < 0
                || request.getDelayRequestable() < 0) {
            observer.onError(io.grpc.Status.INVALID_ARGUMENT.withDescription("Negative scheduling bounds")
                    .asRuntimeException());
            return;
        }
        super.getURLs(request, observer);
    }

    private static final int DELIVERY_BATCH_SIZE = 256;

    private static final class ReservedURL {
        final URLInfo info;
        final QueueMetadata.Lease owner;
        ReservedURL(URLInfo info, QueueMetadata.Lease owner) { this.info = info; this.owner = owner; }
    }

    private static final class SchedulingBatch {
        final List<ReservedURL> rows = new ArrayList<>();
        byte[] cursor;
        boolean exhausted;
    }

    @Override protected int sendURLsForQueue(QueueInterface queue, QueueWithinCrawl queueID,
            int maxURLsPerQueue, int secsUntilRequestable, long now,
            SynchronizedStreamObserver<URLInfo> responseObserver) {
        if (maxURLsPerQueue <= 0 || secsUntilRequestable <= 0)
            throw new IllegalArgumentException("Positive scheduling bounds required");
        long until = Math.addExact(now, secsUntilRequestable);
        QueueMetadata metadata = (QueueMetadata) queue;
        Object dispatch;
        synchronized (admissionLock) {
            if (admissionStopping || isClosing()) return 0;
            admission.ensureHealthyProjection(queueID.getCrawlid());
            synchronized (getQueues()) {
                if (getQueues().get(queueID) != queue) return 0;
                dispatch = metadata.beginDispatch();
            }
        }
        if (dispatch == null) return 0;
        long started = System.nanoTime();
        try {
            int sent = 0;
            boolean token = false;
            byte[] cursor = null;
            while (sent < maxURLsPerQueue) {
                long currentNow = Math.addExact(now, TimeUnit.NANOSECONDS
                        .toSeconds(System.nanoTime() - started));
                if (currentNow >= until) return sent;
                SchedulingBatch batch = reserveBatch(metadata, queueID, maxURLsPerQueue,
                        maxURLsPerQueue - sent, currentNow, until, cursor, token);
                if (batch.rows.isEmpty()) return sent;
                int retained = 0;
                try {
                    // Observer monitors and callbacks are never acquired under storage/queue locks.
                    if (!token && !responseObserver.tryTakingToken()) return sent;
                    token = true;
                    for (int i = 0; i < batch.rows.size(); i++) {
                        if (admissionStopping || isClosing()) return sent;
                        ReservedURL row = batch.rows.get(i);
                        long deliveryTime = Math.addExact(now, TimeUnit.NANOSECONDS
                                .toSeconds(System.nanoTime() - started));
                        if (!ownsReservation(metadata, queueID, row, deliveryTime)) {
                            metadata.release(row.info.getUrl(), row.owner);
                            retained = i + 1;
                            continue;
                        }
                        retained = i + 1; // A throwing transport may already have delivered this row.
                        try {
                            if (!responseObserver.tryOnNext(row.info)) {
                                retained = i;
                                return sent;
                            }
                        } catch (RuntimeException | Error ambiguous) {
                            metadata.setLastProduced(deliveryTime);
                            throw ambiguous;
                        }
                        sent++;
                        metadata.setLastProduced(deliveryTime);
                    }
                } finally {
                    // Identity protects a newer reservation, including one created reentrantly by a callback.
                    synchronized (metadata) {
                        for (int i = retained; i < batch.rows.size(); i++) {
                            ReservedURL row = batch.rows.get(i);
                            metadata.release(row.info.getUrl(), row.owner);
                        }
                    }
                }
                if (batch.exhausted) return sent;
                cursor = batch.cursor;
            }
            return sent;
        } finally {
            metadata.endDispatch(dispatch);
        }
    }

    private boolean ownsReservation(QueueMetadata queue, QueueWithinCrawl key, ReservedURL row, long now) {
        synchronized (admissionLock) {
            if (admissionStopping || isClosing()) return false;
            admission.ensureHealthyProjection(key.getCrawlid());
            synchronized (getQueues()) {
                return !admissionStopping && !isClosing() && getQueues().get(key) == queue
                        && queue.ownsLease(row.info.getUrl(), row.owner, now);
            }
        }
    }

    private SchedulingBatch reserveBatch(QueueMetadata queue, QueueWithinCrawl queueID,
            int maximum, int remaining, long now, long until, byte[] after, boolean continuing) {
        SchedulingBatch batch = new SchedulingBatch();
        synchronized (admissionLock) {
            if (admissionStopping || isClosing()) return batch;
            admission.ensureHealthyProjection(queueID.getCrawlid());
            synchronized (getQueues()) {
                if (getQueues().get(queueID) != queue) return batch;
                synchronized (queue) {
                    if (queue.getBlockedUntil() >= now || queue.isLimitReached()) return batch;
                    int delay = queue.getDelay() == -1 ? getDefaultDelayForQueues() : queue.getDelay();
                    if (!continuing && queue.getLastProduced() > now - (long) delay - 1) return batch;
                    int capacity = Math.min(DELIVERY_BATCH_SIZE,
                            Math.min(remaining, Math.max(0, maximum - queue.getInProcess(now))));
                    if (capacity == 0) return batch;
                    UrlIndex.DuePage page = urlIndex.duePage(queueID, queue, capacity, now, after);
                    batch.cursor = page.cursor;
                    batch.exhausted = page.exhausted;
                    for (URLInfo info : page.rows) admission.validateStoredMembership(queueID, info.getUrl());
                    for (URLInfo info : page.rows)
                        batch.rows.add(new ReservedURL(info, queue.reserve(info.getUrl(), until)));
                }
            }
        }
        return batch;
    }

    /** Startup-only cross-check; missing pointers remain observable UNKNOWN, never repaired implicitly. */
    private void validateStoredScheduling() {
        for (QueueWithinCrawl queue : getQueues().keySet()) {
            if (!admission.hasSession(queue.getCrawlid())) continue;
            byte[] prefix = UrlIndex.queuePrefix(queue);
            String prefixText = UrlIndex.text(prefix);
            try (RocksIterator rows = rocksDB.newIterator(storage.urls)) {
                for (rows.seek(prefix); rows.isValid(); rows.next()) {
                    byte[] key = rows.key();
                    if (!UrlIndex.text(key).startsWith(prefixText)) break;
                    admission.validateStoredMembership(queue, UrlIndex.existenceUrl(queue, key));
                }
                rows.status();
            } catch (RocksDBException failure) {
                throw new IllegalStateException("Cannot validate admitted scheduling rows", failure);
            }
        }
    }

    /**
     * Добавляет URL и его расписание в пакет Admission без самостоятельного commit.
     *
     * <p>Вызывающий {@link AdmissionLedger} удерживает admissionLock и включает в тот же
     * WriteBatch резервирование и квоту. Счётчики публикуются только после commit.</p>
     *
     * @param info разрешённый URL с неизменяемой областью обхода
     * @param batch пакет, принадлежащий вызывающей операции Admission
     * @throws RocksDBException при ошибке чтения или подготовки пакетной записи
     */
    void stageAdmission(
            URLInfo info,
            WriteBatch batch
    ) throws RocksDBException {
        QueueWithinCrawl q = QueueWithinCrawl.get(info.getKey(), info.getCrawlID());
        byte[] existence = urlIndex.existenceKey(q, info.getUrl());

        if (rocksDB.get(existence) != null)
            throw new IllegalStateException("Legacy URL already exists");

        byte[] scheduling = urlIndex.schedulingKey(
                q, Instant.now().getEpochSecond(), info.getUrl()
        );
        batch.put(storage.urls, existence, scheduling);
        batch.put(storage.scheduled, scheduling, info.toByteArray());
    }

    /** Публикует счётчик после успешного commit Admission под admissionLock. */
    void publishAdmission(URLInfo info) {
        QueueWithinCrawl q = QueueWithinCrawl.get(info.getKey(), info.getCrawlID());
        ((QueueMetadata) getQueues().computeIfAbsent(
                q,
                k -> new QueueMetadata())
        ).incrementActive();
    }

    /** Rebuilds disposable counters under admissionLock, preserving existing queue policy and leases. */
    void reconcileAdmissionProjection(String id, String host) {
        QueueWithinCrawl key = QueueWithinCrawl.get(host, id);
        QueueMetadata recovered = queueRecovery.recoverQueue(key);
        synchronized (getQueues()) {
            QueueMetadata queue = (QueueMetadata) getQueues().computeIfAbsent(key, ignored -> new QueueMetadata());
            synchronized (queue) {
                queue.setActiveCount(recovered.countActive());
                queue.setCompletedCount(recovered.getCountCompleted());
            }
        }
    }

    boolean crawlExists(String id) {
        synchronized (getQueues()) {
            return getQueues().keySet().stream()
                    .anyMatch(q -> q.getCrawlid().equals(CrawlID.normaliseCrawlID(id)));
        }
    }

    public com.google.gson.JsonObject admissionCommand(com.google.gson.JsonObject command) {
        if (admissionStopping)
            throw new IllegalStateException("Admission service is stopping");

        synchronized (admissionLock) {
            if (admissionStopping)
                throw new IllegalStateException("Admission service is stopping");

            return admission.command(command);
        }
    }

    /**
     * Читает существующее расписание без выдачи либо изменения резервирования.
     *
     * <p>Вызывающий удерживает admissionLock и монитор очереди; UrlIndex не
     * приобретает новые блокировки и не выводит успешность из UNSCHEDULED.</p>
     *
     * @param id идентификатор сессии Admission
     * @param url разрешённый URL сессии
     * @param now время наблюдения в секундах эпохи
     * @param held снимок действующих временных резервирований
     * @return наблюдаемое состояние и известные даты
     * @throws RocksDBException при ошибке чтения базы
     */
    com.google.gson.JsonObject schedulingObservation(
            String id,
            String url,
            long now,
            java.util.Map<String, Long> held
    ) throws RocksDBException {
        return urlIndex.observe(id, url, now, held);
    }

    /**
     * Удаляет указанную очередь через существующий локальный алгоритм.
     *
     * <p>RPC-проверка полномочий остаётся в AdmissionRpc; данный метод
     * сохраняется для совместимости с базовым контрактом Frontier.</p>
     *
     * @param request ключ очереди и идентификатор обхода
     * @param responseObserver получатель числа удалённых URL
     */
    @Override
    public void deleteQueue(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> responseObserver
    ) {
        final long count;
        try {
            count = deleteLocalQueue(QueueWithinCrawl.get(request.getKey(), request.getCrawlID()));
        } catch (RuntimeException failure) {
            responseObserver.onError(io.grpc.Status.INTERNAL.withDescription("Queue deletion failed").asRuntimeException());
            return;
        }
        responseObserver.onNext(crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(count).build());
        responseObserver.onCompleted();
    }

    // Package-only deterministic failure injection; never configured or exposed over RPC.
    Runnable beforeDeleteCommit;

    protected int deleteLocalQueue(QueueWithinCrawl queue) {
        synchronized (admissionLock) {
            requireOpen();
            synchronized (getQueues()) {
                QueueInterface metadata = getQueues().get(queue);
                if (metadata == null) return 0;
                // Admission records remain authoritative; admin mutation must not break them.
                if (admission.hasSession(queue.getCrawlid()))
                    throw new IllegalStateException("Cannot delete an admitted crawl");
                try { urlIndex.delete(queue, null, beforeDeleteCommit); }
                catch (RocksDBException e) { throw new IllegalStateException("Queue deletion failed", e); }
                getQueues().remove(queue);
                synchronized (metadata) { return metadata.countActive() + metadata.getCountCompleted(); }
            }
        }
    }

    /** Captures a synchronous unary result; only delivery invokes the external observer. */
    private static final class UnaryReply<T> implements StreamObserver<T> {
        private T value;
        private Throwable error;
        public void onNext(T value) { this.value = value; }
        public void onError(Throwable error) { this.error = error; }
        public void onCompleted() {}
        void deliver(StreamObserver<T> observer) {
            if (error != null) { observer.onError(error); return; }
            observer.onNext(value);
            observer.onCompleted();
        }
    }

    @Override public void getStats(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<Stats> responseObserver) {
        UnaryReply<Stats> reply = new UnaryReply<>();
        synchronized (admissionLock) {
            try {
                requireOpen();
                if (storage.statistics != null) LOG.info("RocksDB stats: {}", storage.statistics);
                super.getStats(request, reply);
            } catch (RuntimeException failure) {
                reply.onError(io.grpc.Status.UNAVAILABLE.withDescription("Frontier is stopping").asRuntimeException());
            }
        }
        reply.deliver(responseObserver);
    }

    /**
     * Запрещает новые Admission-операции и освобождает принадлежащие службе ресурсы.
     *
     * <p>Сначала останавливает унаследованные пулы без admissionLock, затем под
     * этим монитором сохраняет счётчики и закрывает дескрипторы, статистику и базу.
     * Вспомогательные компоненты не выполняют самостоятельное закрытие.</p>
     *
     * @throws IOException согласно контракту базовой службы
     */
    @Override
    public void close() throws IOException {

        LOG.info("Closing RocksDB");
        // Прямые вызовы Admission не выполняются в унаследованных пулах.
        // Запрещаем новые вызовы до ожидания пулов, не удерживая admissionLock.
        admissionStopping = true;
        super.close();
        synchronized (admissionLock) {
            if (admissionClosed) return;
            // Ранее допущенные операции Admission завершили запись и публикацию
            // до этой точки; последующие Admission-команды к дескрипторам не обращаются.

            IOException failure = null;
            if (!nativeClosing) {
                nativeClosing = true;
                try { queueRecovery.writeQueueInfos(); }
                catch (Exception e) { failure = new IOException("Cannot persist queue counters", e); }
            }
            try { storage.close(); }
            catch (IOException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
            admissionClosed = storage.isClosed();
            if (failure != null) throw failure;
        }
    }

    @Override
    public void deleteCrawl(
            crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage crawlID,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> responseObserver
    ) {
        final long count;
        try {
            count = deleteLocalCrawl(crawlID.getValue());
        } catch (RuntimeException failure) {
            responseObserver.onError(io.grpc.Status.INTERNAL.withDescription("Crawl deletion failed").asRuntimeException());
            return;
        }
        responseObserver.onNext(crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(count).build());
        responseObserver.onCompleted();
    }

    protected long deleteLocalCrawl(String crawl) {
        synchronized (admissionLock) {
            requireOpen();
            String normalized = CrawlID.normaliseCrawlID(crawl);
            if (admission.hasSession(normalized)) throw new IllegalStateException("Cannot delete an admitted crawl");
            synchronized (getQueues()) {
                try { urlIndex.delete(null, normalized, beforeDeleteCommit); }
                catch (RocksDBException e) { throw new IllegalStateException("Crawl deletion failed", e); }
                long count = 0;
                var iterator = getQueues().entrySet().iterator();
                while (iterator.hasNext()) {
                    var entry = iterator.next();
                    if (!entry.getKey().getCrawlid().equals(normalized)) continue;
                    synchronized (entry.getValue()) {
                        count += (long) entry.getValue().countActive() + entry.getValue().getCountCompleted();
                    }
                    iterator.remove();
                }
                return count;
            }
        }
    }

    private void requireOpen() {
        if (admissionStopping || admissionClosed) throw new IllegalStateException("Frontier is stopping");
    }

    @Override
    public void getURLStatus(URLStatusRequest request, StreamObserver<URLItem> responseObserver) {
        UnaryReply<URLItem> reply = new UnaryReply<>();
        synchronized (admissionLock) {
            try {
                requireOpen();
                String key = request.getKey().isEmpty() ? provideMissingKey(request.getUrl()) : request.getKey();
                if (key == null) reply.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException());
                else {
                    URLItem item = urlIndex.read(QueueWithinCrawl.get(key, request.getCrawlID()), request.getUrl());
                    if (item == null) reply.onError(io.grpc.Status.NOT_FOUND.asRuntimeException());
                    else reply.onNext(item);
                }
            } catch (RocksDBException | InvalidProtocolBufferException | RuntimeException failure) {
                reply.onError(io.grpc.Status.INTERNAL.withDescription("URL status unavailable").asRuntimeException());
            }
        }
        reply.deliver(responseObserver);
    }

    /** Weakly consistent queue snapshot; cursor steps own their native resources, delivery owns no locks. */
    @Override public void listURLs(crawlercommons.urlfrontier.Urlfrontier.ListUrlParams request,
                                  StreamObserver<URLItem> observer) {
        if (request.getSize() < 0 || request.getStart() < 0) {
            observer.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException()); return;
        }
        List<Entry<QueueWithinCrawl, QueueInterface>> entries = new ArrayList<>();
        try {
            synchronized (admissionLock) {
                requireOpen();
                synchronized (getQueues()) {
                    for (Entry<QueueWithinCrawl, QueueInterface> entry : getQueues().entrySet()) {
                        if (entry.getKey().getCrawlid().equals(CrawlID.normaliseCrawlID(request.getCrawlID()))
                                && (request.getKey().isEmpty() || entry.getKey().getQueue().equals(request.getKey())))
                            entries.add(new java.util.AbstractMap.SimpleImmutableEntry<>(entry));
                    }
                }
            }
        } catch (RuntimeException failure) {
            observer.onError(io.grpc.Status.INTERNAL.withDescription("URL listing unavailable").asRuntimeException()); return;
        }
        long skip = request.getStart(), sent = 0, maximum = request.getSize() == 0 ? 100 : request.getSize();
        for (Entry<QueueWithinCrawl, QueueInterface> entry : entries) {
            Iterator<URLItem> cursor = urlIterator(entry, 0, Long.MAX_VALUE);
            while (sent < maximum) {
                if (io.grpc.Context.current().isCancelled()) return;
                final URLItem item;
                try {
                    if (!cursor.hasNext()) break;
                    item = cursor.next();
                } catch (RuntimeException failure) {
                    observer.onError(io.grpc.Status.INTERNAL.withDescription("URL listing unavailable").asRuntimeException()); return;
                }
                if (skip > 0) { skip--; continue; }
                observer.onNext(item);
                sent++;
            }
            if (sent >= maximum) break;
        }
        observer.onCompleted();
    }

    @Override public Iterator<URLItem> urlIterator(Entry<QueueWithinCrawl, QueueInterface> entry, long start, long max) {
        Iterator<URLItem> delegate = urlIndex.iterator(entry.getKey(), start, max);
        return new Iterator<>() {
            public boolean hasNext() { synchronized (admissionLock) { requireOpen(); return delegate.hasNext(); } }
            public URLItem next() { synchronized (admissionLock) { requireOpen(); return delegate.next(); } }
        };
    }
}
