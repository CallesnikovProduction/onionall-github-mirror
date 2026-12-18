// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.Stats;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest;
import crawlercommons.urlfrontier.service.AbstractFrontierService;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import io.grpc.netty.shaded.io.netty.util.internal.StringUtil;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.Statistics;
import org.rocksdb.StatsLevel;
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
 * <p>Рецензент: Stephan Kolesnikov.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class RocksDBService extends AbstractFrontierService {

    /**
     * <b>Журнал компонента.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(RocksDBService.class);


    static {
        RocksDB.loadLibrary();
    }

    /**
     * <b>Открытая база; принадлежит службе и закрывается после остановки Admission.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private RocksDB rocksDB;
    /**
     * <b>Восстановление и сохранение очередей; нативные дескрипторы остаются у службы.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final QueueRecovery queueRecovery;
    /**
     * <b>Ключи и чтение расписания; не владеет нативными ресурсами или блокировками.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final UrlIndex urlIndex;
    /**
     * <b>Общий монитор Admission, записи статусов и закрытия; берётся до монитора URL.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    final Object admissionLock = new Object();
    /**
     * <b>Запрещает новые операции Admission до ожидания унаследованных пулов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private volatile boolean admissionStopping;
    /** Не сохранять недостоверные счётчики; доступ под admissionLock. */
    private boolean admissionProjectionRecoveryRequired;
    /**
     * <b>Флаг завершённого освобождения ресурсов; доступ только под admissionLock.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private boolean admissionClosed; // Доступ только под admissionLock.
    /**
     * <b>Проверки допуска и постоянное состояние; все вызовы защищены admissionLock.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    AdmissionLedger admission;

    // Дескрипторы семейств столбцов в порядке открытия:
    // default, queues, queueInfos, onionallAdmissionV1.
    /**
     * <b>Дескрипторы семейств ключей.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final List<ColumnFamilyHandle> columnFamilyHandleList = new ArrayList<>();

    /**
     * <b>Необязательная нативная статистика; открывается и закрывается вместе со службой.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private Statistics statistics;

    // Использует конфигурацию по умолчанию.
    /**
     * <b>Создание экземпляра RocksDBService.</b>
     *
     * @param host имя узла
     * @param port номер порта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public RocksDBService(String host, int port) {
        this(new HashMap<>(), host, port);
    }

    /**
     * <b>Временные отметки удаления; запись URL проверяет их перед изменением очереди.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final ConcurrentHashMap<QueueWithinCrawl, QueueWithinCrawl> queuesBeingDeleted =
            new ConcurrentHashMap<>();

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
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public RocksDBService(
            final Map<String, String> configuration,
            String host,
            int port
    ) {

        // Настройка унаследованных пулов чтения и записи остаётся в базовом классе.
        super(configuration, host, port);

        // Каталог существующей либо создаваемой базы.
        String path = configuration.getOrDefault("rocksdb.path", "./rocksdb");

        LOG.info("RocksDB data stored in {} ", path);

        if (configuration.containsKey("rocksdb.purge")) {
            throw new IllegalArgumentException("Purge is disabled on the durable admission candidate");
        }

        if (configuration.containsKey("rocksdb.stats")) {
            statistics = new Statistics();
            statistics.setStatsLevel(StatsLevel.ALL);
        }

        boolean checkOnRecovery = configuration.containsKey("rocksdb.recovery.check");

        boolean bloomFilters = configuration.containsKey("rocksdb.bloom.filters");

        try (final ColumnFamilyOptions cfOpts = new ColumnFamilyOptions()) {

            String sMaxBytesForLevelBase = configuration.get("rocksdb.max_bytes_for_level_base");
            if (sMaxBytesForLevelBase != null) {
                cfOpts.setMaxBytesForLevelBase(Long.parseLong(sMaxBytesForLevelBase));
            }

            cfOpts.optimizeUniversalStyleCompaction();

            // Порядок семейств определяет соответствие дескрипторов; первым всегда
            // должно оставаться семейство default.
            final List<ColumnFamilyDescriptor> cfDescriptors =
                    Arrays.asList(
                            new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOpts),
                            new ColumnFamilyDescriptor("queues".getBytes(), cfOpts),
                            new ColumnFamilyDescriptor("queueInfos".getBytes(), cfOpts),
                            new ColumnFamilyDescriptor("onionallAdmissionV1".getBytes(StandardCharsets.UTF_8), cfOpts));

            if (java.nio.file.Files.exists(java.nio.file.Path.of(path, "CURRENT"))) {
                try (org.rocksdb.Options inspectOptions = new org.rocksdb.Options()) {
                    boolean admissionSchema = RocksDB.listColumnFamilies(inspectOptions, path).stream()
                        .anyMatch(bytes -> Arrays.equals(bytes,"onionallAdmissionV1".getBytes(StandardCharsets.UTF_8)));
                    if (!admissionSchema && !"copy-only".equals(configuration.get("admission.migrate")))
                        throw new IllegalArgumentException("Admission schema migration requires explicit copy-only opt-in on a fresh isolated copy; stock2.4 rollback is incompatible");
                } catch (RocksDBException e) { throw new IllegalStateException("Cannot inspect schema",e); }
            }
            long start = System.currentTimeMillis();

            if (bloomFilters) {
                LOG.info("Configuring Bloom filters");
                cfOpts.setTableFormatConfig(
                        new BlockBasedTableConfig().setFilterPolicy(new BloomFilter(10, false)));
            }

            try (final DBOptions options = new DBOptions()) {
                options.setCreateIfMissing(true).setCreateMissingColumnFamilies(true);

                String smaxBackgroundJobs = configuration.get("rocksdb.max_background_jobs");
                if (smaxBackgroundJobs != null) {
                    options.setMaxBackgroundJobs(Integer.parseInt(smaxBackgroundJobs));
                }

                // Значение Options.max_subcompactions по умолчанию — 1.
                String smax_subcompactions = configuration.get("rocksdb.max_subcompactions");
                if (smax_subcompactions != null) {
                    options.setMaxSubcompactions(Integer.parseInt(smax_subcompactions));
                }

                if (statistics != null) {
                    LOG.info("Allowing stats from RocksDB to be displayed when GetStats is called");
                    options.setStatistics(statistics);
                }

                rocksDB = RocksDB.open(options, path, cfDescriptors, columnFamilyHandleList);
            } catch (RocksDBException e) {
                LOG.error("RocksDB exception ", e);
                throw new RuntimeException(e);
            }

            long end = System.currentTimeMillis();

            LOG.info("RocksDB loaded in {} msec", end - start);

            // TODO(INIT-001): При исключении после RocksDB.open освободить уже открытые
            // DB/CF/Statistics и унаследованные пулы; проверить частичную инициализацию
            // на изолированной базе, не меняя текущий порядок штатного закрытия.
            urlIndex = new UrlIndex(rocksDB, columnFamilyHandleList.get(0), columnFamilyHandleList.get(1));
            queueRecovery = new QueueRecovery(rocksDB, columnFamilyHandleList.get(0),
                columnFamilyHandleList.get(1), columnFamilyHandleList.get(2), getQueues());
            admission = new AdmissionLedger(this, rocksDB, columnFamilyHandleList.get(3));
            admission.readOnly = "true".equals(configuration.get("admission.readonly"));
            // Всегда восстанавливаем индексы кандидата из постоянных строк, в том числе после аварии.
            checkOnRecovery = true;
            // Полная проверка соответствия указателей и запланированных записей.
            if (checkOnRecovery) {
                LOG.info("Scanning tables to rebuild queues... (can take a long time)");
                queueRecovery.scan(true);
            } else {
                queueRecovery.recover();
            }

            long end2 = System.currentTimeMillis();

            LOG.info("{} queues discovered in {} msec", getQueues().size(), (end2 - end));
        }
    }

    /**
     * <b>Передача доступных записей одной очереди.</b>
     *
     * <p>Одна строка в полёте. Порядок блокировок: admissionLock, поиск в карте
     * очередей, затем монитор очереди. Точка публикации v1 — reserve до onNext.
     * После попытки внешнего вызова результат доставки неоднозначен: не снимаем
     * hold и не восстанавливаем его поверх статуса, записанного из callback.
     *
     * @param queue очередь
     * @param queueID составной идентификатор очереди
     * @param maxURLsPerQueue предел выдачи на очередь
     * @param secsUntilRequestable интервал в секундах
     * @param now момент наблюдения
     * @param responseObserver получатель ответа RPC
     * @return число переданных записей
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    protected int sendURLsForQueue(
            QueueInterface queue,
            QueueWithinCrawl queueID,
            int maxURLsPerQueue,
            int secsUntilRequestable,
            long now,
            SynchronizedStreamObserver<URLInfo> responseObserver) {
        QueueMetadata metadata = (QueueMetadata) queue;
        UrlIndex.DueRow row = null;
        QueueMetadata.Hold previous = null;
        int sent = 0;
        while (sent < maxURLsPerQueue && responseObserver.canDeliver()) {
            QueueMetadata.Hold hold;
            synchronized (admissionLock) {
                if (!available(queueID, metadata)) break;
                synchronized (metadata) {
                    long issued = Instant.now().getEpochSecond();
                    if (issued < now || metadata.getBlockedUntil() >= issued
                            || metadata.isLimitReached()) break;
                    if (previous == null) {
                        if (!eligible(metadata, now)) break;
                    } else if (!metadata.owns(previous) || metadata.getLastProduced() != previous.issued
                            || previous.until <= issued) {
                        break;
                    }
                    row = urlIndex.nextDue(queueID, row, now);
                    if (row == null) break;
                    String url = row.info.getUrl();
                    if (metadata.isHeld(url, issued)) continue;
                    if (!metadata.hasCapacity(maxURLsPerQueue, issued)) break;
                    hold = metadata.reserve(url, issued, secsUntilRequestable);
                }
            }

            boolean attempted = false;
            try {
                if (!responseObserver.canDeliver()) break;
                if (sent == 0 && !responseObserver.tryTakingToken()) break;
                synchronized (admissionLock) {
                    if (!available(queueID, metadata) || !metadata.owns(hold)
                            || hold.until <= Instant.now().getEpochSecond()) break;
                }
                attempted = true;
                responseObserver.onNext(row.info);
            } finally {
                if (!attempted) {
                    synchronized (admissionLock) {
                        metadata.releaseUnsent(hold);
                    }
                }
            }
            previous = hold;
            sent++;
        }
        return sent;
    }

    /**
     * <b>Проверяется под admissionLock до обращения к native ресурсам и перед выдачей.</b>
     *
     * @param id идентификатор
     * @param queue очередь
     * @return true, если очередь по-прежнему принадлежит активной службе
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private boolean available(QueueWithinCrawl id, QueueMetadata queue) {
        return !admissionStopping && !isClosing() && isActive()
                && !queuesBeingDeleted.containsKey(id) && getQueues().get(id) == queue;
    }

    /**
     * <b>Обработка одной входящей записи.</b>
     *
     * @param value передаваемое значение
     * @return статус обработки входящей записи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    protected Status putURLItem(final URLItem value) {
        if (admissionStopping) return Status.FAIL;
        synchronized (admissionLock) {
            if (admissionStopping) return Status.FAIL;
            if (!admission.permitsLegacy(value)) return Status.FAIL;
            return putLegacyURLItem(value);
        }
    }

    /**
     * <b>Запись адреса через совместимый путь v1.</b>
     *
     * @param value передаваемое значение
     * @return статус записи по совместимому пути
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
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
        if (Qkey.equals("")) {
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

        // Начатое удаление очереди запрещает добавление в неё URL.
        if (queuesBeingDeleted.containsKey(qk)) {
            LOG.info("Not adding {} as its queue {} is being deleted", url, Qkey);
            return Status.SKIPPED;
        }

        // Интернирование сохраняет один монитор для одинакового ключа URL.
        // Все потоки синхронизируются на том же экземпляре String, чтобы
        // одновременные операции не считали один и тот же URL новым.
        // Этот монитор берётся после admissionLock; порядок блокировок сохраняется.
        final String existenceKeyString = (qk.toString() + "_" + url).intern();
        final byte[] existenceKey = existenceKeyString.getBytes(StandardCharsets.UTF_8);

        synchronized (existenceKeyString) {

            // Проверяем существующий указатель внутри границы пакетной записи.
            try (WriteBatch writeBatch = new WriteBatch();
                    WriteOptions writeOps = new WriteOptions()) {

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
                    writeBatch.delete(columnFamilyHandleList.get(1), schedulingKey);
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
                    schedulingKey =
                            urlIndex.schedulingKey(qk, nextFetchDate, url);
                    // Новая запись расписания входит в тот же WriteBatch, что и указатель.
                    if (isClosing()) {
                        return Status.FAIL;
                    }
                    writeBatch.put(
                            columnFamilyHandleList.get(1), schedulingKey, info.toByteArray());

                }

                if (isClosing()) {
                    return Status.FAIL;
                }

                // Указатель URL обновляется в том же пакете.
                writeBatch.put(columnFamilyHandleList.get(0), existenceKey, schedulingKey);

                // Общий WriteBatch сохраняет атомарное соответствие таблицы расписания
                // и указателя URL в семействе default.
                rocksDB.write(writeOps, writeBatch);
                QueueMetadata queueMD=(QueueMetadata)getQueues().computeIfAbsent(qk, k -> new QueueMetadata());
                if (oldSchedulingKey != null && oldSchedulingKey.length != 0) {
                    queueMD.removeFromProcessed(url); queueMD.decrementActive();
                } else if (oldSchedulingKey != null) queueMD.decrementCompleted();
                if (!discovered && nextFetchDate == 0) { queueMD.incrementCompleted(); putURLs_completed_count.inc(); }
                else queueMD.incrementActive();

            } catch (RocksDBException e) {
                LOG.error("RocksDB exception", e);
                return Status.FAIL;
            }
        }

        return Status.OK;
    }

    /**
     * <b>Добавляет URL и его расписание в пакет Admission без самостоятельного commit.</b>
     *
     * <p>Вызывающий AdmissionLedger удерживает admissionLock и включает в тот же
     * WriteBatch резервирование и квоту. Счётчики публикуются только после commit.</p>
     *
     * @param info разрешённый URL с неизменяемой областью обхода
     * @param batch пакет, принадлежащий вызывающей операции Admission
     * @throws RocksDBException при ошибке чтения или подготовки пакетной записи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    void stageAdmission(URLInfo info, WriteBatch batch) throws RocksDBException {
        QueueWithinCrawl q = QueueWithinCrawl.get(info.getKey(), info.getCrawlID());
        byte[] existence = (q.toString()+"_"+info.getUrl()).getBytes(StandardCharsets.UTF_8);
        if (rocksDB.get(existence) != null) throw new IllegalStateException("Legacy URL already exists");
        byte[] scheduling = urlIndex.schedulingKey(q, Instant.now().getEpochSecond(), info.getUrl());
        batch.put(columnFamilyHandleList.get(0), existence, scheduling);
        batch.put(columnFamilyHandleList.get(1), scheduling, info.toByteArray());
    }
    /**
     * <b>Публикует счётчик после успешного commit Admission под admissionLock.</b>
     *
     * @param info сведения об адресе
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    void publishAdmission(URLInfo info) {
        QueueWithinCrawl q=QueueWithinCrawl.get(info.getKey(),info.getCrawlID());
        ((QueueMetadata)getQueues().computeIfAbsent(q,k->new QueueMetadata())).incrementActive();
    }
    /**
     * <b>Останавливает допуск и выдачу до повторного открытия базы.</b>
     *
     * <p>Вызывается под admissionLock после подтверждённой записи без публикации
     * проекции. Не отменяет запись и не очищает выданные удержания.</p>
     */
    void blockStaleAdmissionProjection() {
        admissionProjectionRecoveryRequired = true;
        admissionStopping = true;
        LOG.error("Admission commit persisted without queue projection; issuance disabled until reopen");
    }

    /**
     * <b>Проверка существования задания.</b>
     *
     * @param id идентификатор
     * @return true, если задание найдено
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    boolean crawlExists(String id) {
        return getQueues().keySet().stream().anyMatch(q->q.getCrawlid().equals(CrawlID.normaliseCrawlID(id)));
    }
    /**
     * <b>Обработка команды реестра допуска.</b>
     *
     * @param command операция реестра
     * @return ответ реестра на переданную команду
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public com.google.gson.JsonObject admissionCommand(com.google.gson.JsonObject command) {
        if (admissionStopping) throw new IllegalStateException("Admission service is stopping");
        synchronized(admissionLock) {
            if (admissionStopping) throw new IllegalStateException("Admission service is stopping");
            return admission.command(command);
        }
    }

    /**
     * <b>Читает существующее расписание без выдачи либо изменения резервирования.</b>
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
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    com.google.gson.JsonObject schedulingObservation(String id, String url, long now,
                                                     java.util.Map<String, Long> held) throws RocksDBException {
        return urlIndex.observe(id, url, now, held);
    }

    /**
     * <b>Удаляет указанную очередь через существующий локальный алгоритм.</b>
     *
     * <p>RPC-проверка полномочий остаётся в AdmissionRpc; данный метод
     * сохраняется для совместимости с базовым контрактом Frontier.</p>
     *
     * @param request ключ очереди и идентификатор обхода
     * @param responseObserver получатель числа удалённых URL
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void deleteQueue(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> responseObserver) {
        final QueueWithinCrawl qc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
        int sizeQueue = deleteLocalQueue(qc);
        responseObserver.onNext(
                crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder()
                        .setValue(sizeQueue)
                        .build());
        responseObserver.onCompleted();
    }

    /**
     * <b>Удаляет диапазон очереди и её метаданные, сохраняя прежние границы блокировок.</b>
     *
     * @param qc идентификатор очереди
     * @return прежняя сумма активных и незапланированных URL
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    protected int deleteLocalQueue(QueueWithinCrawl qc) {
        int sizeQueue = 0;

        if (isClosing()) {
            return 0;
        }

        // Отсутствующая очередь не требует удаления.
        if (!getQueues().containsKey(qc)) {
            return sizeQueue;
        }

        // Проверяем существующую отметку удаления очереди.
        // Повторный вызов не должен повторно учитывать её размер.
        if (queuesBeingDeleted.contains(qc)) {
            return sizeQueue;
        }

        // TODO(DELETE-001): Проверка отметки и её установка неатомарны; конкурентное
        // удаление может обнулить getQueues().remove(qc). Нужен отдельный тест
        // удаления/выдачи с повторным открытием базы до изменения синхронизации.
        queuesBeingDeleted.put(qc, qc);

        String prefixed_queue = qc.toString() + "_";

        // Верхняя граница определяется следующей очередью с учётом разделителя.
        QueueWithinCrawl[] array = getQueues().keySet().toArray(new QueueWithinCrawl[0]);
        String[] prefixed_queues = new String[array.length];
        for (int i = 0; i < array.length; i++) {
            prefixed_queues[i] = array[i] + "_";
        }
        Arrays.sort(prefixed_queues);
        byte[] startKey = null;
        byte[] endKey = null;
        for (String p_queue : prefixed_queues) {
            if (startKey != null) {
                endKey = p_queue.getBytes(StandardCharsets.UTF_8);
                break;
            } else if (prefixed_queue.equals(p_queue)) {
                startKey = prefixed_queue.getBytes(StandardCharsets.UTF_8);
            }
        }

        try {
            deleteRanges(startKey, endKey);
        } catch (RocksDBException e) {
            LOG.error(
                    "Exception caught when deleting ranges - {} - {}",
                    new String(startKey),
                    new String(endKey),
                    e);
        }

        QueueInterface q = getQueues().remove(qc);
        sizeQueue += q.countActive();
        sizeQueue += q.getCountCompleted();

        queuesBeingDeleted.remove(qc);
        return sizeQueue;
    }

    /**
     * <b>Статистика по заданному срезу.</b>
     *
     * @param request входящий запрос
     * @param responseObserver получатель ответа RPC
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void getStats(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<Stats> responseObserver) {
        if (statistics != null) {
            LOG.info("RockdSB stats: {}", statistics);
        }
        super.getStats(request, responseObserver);
    }

    /**
     * <b>Запрещает новые Admission-операции и освобождает принадлежащие службе ресурсы.</b>
     *
     * <p>Сначала останавливает унаследованные пулы без admissionLock, затем под
     * этим монитором сохраняет счётчики и закрывает дескрипторы, статистику и базу.
     * Вспомогательные компоненты не выполняют самостоятельное закрытие.</p>
     *
     * @throws IOException согласно контракту базовой службы
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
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

            // Сохраняем вспомогательные счётчики перед освобождением дескрипторов.
            try {
                if (!admissionProjectionRecoveryRequired) queueRecovery.writeQueueInfos();
            } catch (Exception e) {
                LOG.error("writeQueueInfos ", e);
                rocksDB.destroyColumnFamilyHandle(columnFamilyHandleList.get(2));
            }

            for (final ColumnFamilyHandle columnFamilyHandle : columnFamilyHandleList) {
                columnFamilyHandle.close();
            }

            if (statistics != null) {
                statistics.close();
            }

            if (rocksDB != null) {
                try {
                    rocksDB.syncWal();
                    rocksDB.closeE();
                } catch (Exception e) {
                    LOG.error("Closing ", e);
                }
            }
            admissionClosed = true;
        }
    }

    /**
     * <b>Удаление указанного задания из службы.</b>
     *
     * @param crawlID идентификатор задания
     * @param responseObserver получатель ответа RPC
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void deleteCrawl(
            crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage crawlID,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long>
                    responseObserver) {
        long total = deleteLocalCrawl(crawlID.getValue());
        responseObserver.onNext(
                crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(total).build());
        responseObserver.onCompleted();
    }

    /**
     * <b>Удаление локальной части задания.</b>
     *
     * @param crawlID идентификатор задания
     * @return результат удаления локальных очередей задания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    protected long deleteLocalCrawl(String crawlID) {
        long total = 0;

        if (isClosing()) {
            return 0;
        }

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(crawlID);

        final Set<QueueWithinCrawl> toDelete = new HashSet<>();

        synchronized (getQueues()) {

            // Выбираем непрерывный диапазон очередей заданного обхода.
            QueueWithinCrawl[] array = getQueues().keySet().toArray(new QueueWithinCrawl[0]);
            Arrays.sort(array);

            byte[] startKey = null;
            byte[] endKey = null;
            for (QueueWithinCrawl prefixed_queue : array) {
                boolean samePrefix = prefixed_queue.getCrawlid().equals(normalisedCrawlID);
                if (samePrefix) {
                    if (startKey == null) {
                        startKey =
                                (prefixed_queue.getCrawlid().replaceAll("_", "%5F") + "_")
                                        .getBytes(StandardCharsets.UTF_8);
                    }
                    toDelete.add(prefixed_queue);
                } else if (startKey != null) {
                    endKey =
                            (prefixed_queue.getCrawlid().replaceAll("_", "%5F") + "_")
                                    .getBytes(StandardCharsets.UTF_8);
                    break;
                }
            }

            // Для отсутствующего обхода постоянное хранилище не изменяется.
            if (startKey == null) {
                return 0;
            }

            try {
                deleteRanges(startKey, endKey);
            } catch (RocksDBException e) {
                LOG.error(
                        "Exception caught when deleting ranges - {} - {}",
                        new String(startKey),
                        new String(endKey));
            }

            for (QueueWithinCrawl quid : toDelete) {
                if (queuesBeingDeleted.contains(quid)) {
                    continue;
                } else {
                    queuesBeingDeleted.put(quid, quid);
                }

                QueueInterface q = getQueues().remove(quid);
                total += q.countActive();
                total += q.getCountCompleted();

                queuesBeingDeleted.remove(quid);
            }
        }
        return total;
    }

    /**
     * <b>Удаление диапазонов ключей задания.</b>
     *
     * @param prefix префикс
     * @param endKey конечный ключ диапазона
     * @throws RocksDBException при ошибке операции с RocksDB
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private void deleteRanges(final byte[] prefix, byte[] endKey) throws RocksDBException {

        if (isClosing()) {
            return;
        }

        // Отсутствие endKey означает, что за этим обходом нет следующего диапазона.
        boolean includeEndKey = false;

        if (endKey == null) {
            try (RocksIterator iter = rocksDB.newIterator(columnFamilyHandleList.get(0))) {
                iter.seekToLast();
                if (iter.isValid()) {
                    // Последний ключ URL определяет включительную границу хвостового диапазона.
                    endKey = iter.key();
                    includeEndKey = true;
                }
            }
        }

        // Без конечного ключа границу диапазона определить не удалось.
        if (endKey == null) {
            throw new RuntimeException("No endkey found");
        }

        // Удаляем записи расписания и указатели URL, включая уже не запланированные.
        // Текущий алгоритм и границы удаления сохраняются.
        // TODO(DELETE-002): Эти удаления разных CF не входят в один WriteBatch.
        // Проверить отказ между операциями и согласованность последующего
        // восстановления; не менять атомарность в структурном рефакторинге.
        rocksDB.deleteRange(columnFamilyHandleList.get(1), prefix, endKey);
        rocksDB.deleteRange(columnFamilyHandleList.get(0), prefix, endKey);

        if (includeEndKey) {
            rocksDB.deleteRange(columnFamilyHandleList.get(1), endKey, endKey);
            rocksDB.delete(columnFamilyHandleList.get(0), endKey);
        }
    }

    /**
     * <b>Сведения о состоянии одного адреса.</b>
     *
     * @param request входящий запрос
     * @param responseObserver получатель ответа RPC
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void getURLStatus(URLStatusRequest request, StreamObserver<URLItem> responseObserver) {

        String crawlId = request.getCrawlID();
        String key = request.getKey();
        String url = request.getUrl();

        // Если ключ очереди не задан, используем имя хоста URL.
        if (key == null || key.equals("")) {
            LOG.debug("key missing for {}", url);
            key = provideMissingKey(url);
            if (key == null) {
                LOG.error("Malformed URL {}", url);
                responseObserver.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException());
                return;
            }
        }

        final QueueWithinCrawl qk = QueueWithinCrawl.get(key, crawlId);
        final String existenceKeyString = (qk.toString() + "_" + url).intern();
        final byte[] existenceKey = existenceKeyString.getBytes(StandardCharsets.UTF_8);

        byte[] schedulingKey = null;

        boolean found = false;

        URLItem.Builder builder = URLItem.newBuilder();
        KnownURLItem.Builder knownbuilder = KnownURLItem.newBuilder();
        URLInfo info = null;
        long fromEpoch = 0;

        try {
            schedulingKey = rocksDB.get(columnFamilyHandleList.get(0), existenceKey);
            if (schedulingKey != null) {
                final String currentKey = new String(schedulingKey, StandardCharsets.UTF_8);

                if (StringUtil.isNullOrEmpty(currentKey)) {
                    info = URLInfo.newBuilder().setCrawlID(crawlId).setKey(key).setUrl(url).build();

                    found = true;
                } else {
                    final int pos = currentKey.indexOf('_');
                    final int pos2 = currentKey.indexOf('_', pos + 1);
                    final int pos3 = currentKey.indexOf('_', pos2 + 1);

                    fromEpoch = Long.parseLong(currentKey.substring(pos2 + 1, pos3));

                    try {
                        info =
                                URLInfo.parseFrom(
                                        rocksDB.get(columnFamilyHandleList.get(1), schedulingKey));
                    } catch (InvalidProtocolBufferException e) {
                        LOG.error(e.getMessage(), e);
                        // TODO(STATUS-001): После onError выполнение продолжается до
                        // found=true/onNext с info=null. Отдельно проверить повреждённый
                        // protobuf и единственное терминальное событие RPC, затем добавить return.
                        responseObserver.onError(
                                io.grpc.Status.fromThrowable(e).asRuntimeException());
                    }

                    found = true;
                }
            } else {
                // Указатель URL отсутствует в постоянном хранилище.
                found = false;
            }

        } catch (RocksDBException e) {
            LOG.error("Caught unlikely error ", e);
            responseObserver.onError(io.grpc.Status.fromThrowable(e).asRuntimeException());
            return;
        }

        if (found) {
            responseObserver.onNext(buildURLItem(builder, knownbuilder, info, fromEpoch));
            responseObserver.onCompleted();
        } else {
            responseObserver.onError(io.grpc.Status.NOT_FOUND.asRuntimeException());
        }
    }

    /**
     * <b>Итератор по выбранному диапазону адресов.</b>
     *
     * @param qentry запись реестра очередей
     * @param start начало диапазона
     * @param maxURLs верхняя граница числа адресов
     * @return итератор указанного диапазона
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Iterator<URLItem> urlIterator(
            Entry<QueueWithinCrawl, QueueInterface> qentry, long start, long maxURLs) {
        return new RocksDBURLItemIterator(qentry, start, maxURLs);
    }

    /**
     * <b>Последовательный просмотр URL одной очереди в существующем формате.</b>
     *
     * <p>Заимствует базу службы; позиционирование и порядок записей сохраняются.
     * Публичный контракт Iterator не предоставляет операции закрытия.</p>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    class RocksDBURLItemIterator implements Iterator<URLItem> {

        /**
         * <b>Журнал компонента.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final org.slf4j.Logger LOG = LoggerFactory.getLogger(RocksDBURLItemIterator.class);

        /**
         * <b>Верхняя граница числа адресов.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final long maxURLs;
        /**
         * <b>Текущая позиция.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private long pos = 0;
        /**
         * <b>Количество переданных записей.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private long sent = 0;
        /**
         * <b>Построитель сообщения.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private URLItem.Builder builder = URLItem.newBuilder();
        /**
         * <b>Построитель сообщения об известном адресе.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private KnownURLItem.Builder knownBuilder = KnownURLItem.newBuilder();

        /**
         * <b>Составной идентификатор очереди.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final QueueWithinCrawl queueID;
        /**
         * <b>Начало диапазона ключей.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final byte[] prefixKey;
        // TODO(ITERATOR-001): RocksIterator создаётся здесь, но не закрывается.
        // listURLs может прервать обход по лимиту до исчерпания; закрытия только
        // в hasNext недостаточно. Согласовать явного владельца без изменения RPC API.
        /**
         * <b>Итератор RocksDB.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final RocksIterator rocksIterator;
        /**
         * <b>Признак доступности следующей записи.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private boolean hasNext = true;

        /**
         * <b>Создание экземпляра RocksDBURLItemIterator.</b>
         *
         * @param qentry запись реестра очередей
         * @param start начало диапазона
         * @param maxURLs верхняя граница числа адресов
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        public RocksDBURLItemIterator(
                Entry<QueueWithinCrawl, QueueInterface> qentry, long start, long maxURLs) {

            this.queueID = qentry.getKey();
            this.prefixKey = (queueID.toString() + "_").getBytes(StandardCharsets.UTF_8);
            this.maxURLs = maxURLs;
            this.builder = URLItem.newBuilder();
            this.knownBuilder = KnownURLItem.newBuilder();

            this.rocksIterator = rocksDB.newIterator(columnFamilyHandleList.get(0));
            this.rocksIterator.seek(prefixKey);

            if (rocksIterator.isValid() && start == 0L) {
                // Проверяем, что позиционирование осталось в диапазоне нужной очереди.
                final String currentKey = new String(rocksIterator.key(), StandardCharsets.UTF_8);
                final QueueWithinCrawl Qkey = QueueWithinCrawl.parseAndDeNormalise(currentKey);

                if (!queueID.equals(Qkey.getCrawlid(), Qkey.getQueue())) {
                    hasNext = false;
                    return;
                }
            } else {
                // Пропускаем start записей, не выходя за диапазон очереди.
                while (rocksIterator.isValid() && pos < start) {
                    final String currentKey =
                            new String(rocksIterator.key(), StandardCharsets.UTF_8);
                    final QueueWithinCrawl Qkey = QueueWithinCrawl.parseAndDeNormalise(currentKey);

                    if (!queueID.equals(Qkey.getCrawlid(), Qkey.getQueue())) {
                        hasNext = false;
                        break;
                    }
                    rocksIterator.next();
                    pos++;
                }
            }
        }

        /**
         * <b>Проверка наличия следующей записи.</b>
         *
         * @return true, если итератор располагает следующей записью
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Override
        public boolean hasNext() {
            return rocksIterator.isValid() && hasNext && sent < maxURLs;
        }

        /**
         * <b>Операция удаления через итератор.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Override
        public void remove() {
            throw new UnsupportedOperationException();
        }

        /**
         * <b>Получение следующей записи диапазона.</b>
         *
         * @return очередная запись
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Override
        public URLItem next() {

            if (!hasNext()) {
                throw new NoSuchElementException();
            }

            while (rocksIterator.isValid() && sent < maxURLs) {
                String currentKey = new String(rocksIterator.key(), StandardCharsets.UTF_8);
                QueueWithinCrawl Qkey = QueueWithinCrawl.parseAndDeNormalise(currentKey);

                if (!queueID.equals(Qkey.getCrawlid(), Qkey.getQueue())) {
                    hasNext = false;
                    break;
                }

                final String schedulingKey =
                        new String(rocksIterator.value(), StandardCharsets.UTF_8);

                LOG.debug("current key {}, schedulingKey={}", currentKey, schedulingKey);

                byte[] scheduled = null;
                try {
                    scheduled = rocksDB.get(columnFamilyHandleList.get(1), rocksIterator.value());
                } catch (RocksDBException e) {
                    LOG.error(e.getMessage(), e);
                }

                long fromEpoch = 0;
                URLInfo info = null;

                if (!StringUtil.isNullOrEmpty(schedulingKey)) {
                    final int pos1 = schedulingKey.indexOf('_');
                    final int pos2 = schedulingKey.indexOf('_', pos1 + 1);
                    final int pos3 = schedulingKey.indexOf('_', pos2 + 1);

                    fromEpoch = Long.parseLong(schedulingKey.substring(pos2 + 1, pos3));

                    try {
                        info = URLInfo.parseFrom(scheduled);
                    } catch (InvalidProtocolBufferException | NumberFormatException e) {
                        LOG.error(e.getMessage(), e);
                    }
                } else {
                    LOG.debug("no schedule for {}", currentKey);

                    final int pos1 = currentKey.indexOf('_');
                    final int pos2 = currentKey.indexOf('_', pos1 + 1);

                    info =
                            URLInfo.newBuilder()
                                    .setCrawlID(Qkey.getCrawlid())
                                    .setKey(Qkey.getQueue())
                                    .setUrl(currentKey.substring(pos2 + 1))
                                    .build();
                }

                sent++;
                rocksIterator.next();

                // TODO(ITERATOR-002): После next() сначала требуется проверить isValid().
                // Сейчас key() читается и после последней записи; воспроизвести EOF
                // на изолированной базе и сохранить порядок обхода при отдельном исправлении.
                currentKey = new String(rocksIterator.key(), StandardCharsets.UTF_8);
                Qkey = QueueWithinCrawl.parseAndDeNormalise(currentKey);

                if (!queueID.equals(Qkey.getCrawlid(), Qkey.getQueue())) {
                    hasNext = false;
                } else {
                    hasNext = rocksIterator.isValid();
                }

                return buildURLItem(builder, knownBuilder, info, fromEpoch);
            }

            return null; // Недостижимость этой ветки зависит от сохранённых проверок итератора.
        }
    }
}
