// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Map.Entry;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * <b>Восстановление и сохранение счётчиков очередей Frontier.</b>
 *
 * <p>Заимствует существующие дескрипторы RocksDB и карту очередей. Не открывает и
 * не закрывает базу, не меняет Admission, расписание или формат семейств столбцов.</p>
 * <p>Сканирование выполняется до публикации службы, сохранение — при остановке.
 * Создаваемые RocksIterator закрываются внутри операций. Формат ключей Crawler-commons сохранён; cached
 * counters не являются authority.</p>
 *
 * @author GPT-6.1 Sol
 * @Reviewer Stephan Kolesnikov
 */
final class QueueRecovery {
    private static final Logger LOG = LoggerFactory.getLogger(QueueRecovery.class);

    /** Заимствованная база; закрывается только RocksDBService. */
    private final RocksDB rocksDB;

    /** Заимствованные семейства столбцов: URL, расписание и восьмибайтовые счётчики. */
    private final ColumnFamilyHandle urls, scheduled, metadata;

    /** Общая карта службы; не отдельный источник решений планировщика. */
    private final Map<QueueWithinCrawl, QueueInterface> queues;

    /**
     * Заимствует уже открытые ресурсы службы без передачи владения.
     *
     * @param rocksDB база, закрываемая только RocksDBService
     * @param urls семейство указателей URL
     * @param scheduled семейство записей расписания
     * @param metadata семейство сохранённых счётчиков очередей
     * @param queues исходная общая карта очередей
     */
    QueueRecovery(RocksDB rocksDB, ColumnFamilyHandle urls, ColumnFamilyHandle scheduled,
        ColumnFamilyHandle metadata, Map<QueueWithinCrawl, QueueInterface> queues) {
        this.rocksDB = rocksDB;
        this.urls = urls;
        this.scheduled = scheduled;
        this.metadata = metadata;
        this.queues = queues;
    }

    /**
     * Восстанавливает фактические строки и удаляет устаревший вспомогательный checkpoint.
     *
     * <p>Разрешён до публикации службы. Сохранённые счётчики не читаются как authority.</p>
     */
    void recover() {
        scan(true);
        try {
            discardQueueInfos();
        } catch (RocksDBException failure) {
            throw new IllegalStateException("Cannot discard stale queue counters", failure);
        }
    }

    /**
     * Восстанавливает очереди из постоянных указателей и записей расписания.
     *
     * <p>Вызывается до публикации службы и не вводит собственных блокировок.
     * В режиме проверки сначала считает строки расписания, затем сопоставляет
     * их с указателями URL, включая последнюю очередь. Итераторы принадлежат
     * операции и закрываются до её завершения; DB и CF остаются у службы.</p>
     *
     * @param check legacy argument; integrity validation is always required
     * @throws RuntimeException при несовпадении числа активных URL
     */
    void scan(boolean check) {
        Map<QueueWithinCrawl, QueueInterface> recovered = new java.util.LinkedHashMap<>();
        scanRows(null, recovered);
        synchronized (queues) {
            queues.clear();
            queues.putAll(recovered);
        }
    }

    /** Reconstructs one queue without publishing or resetting its existing lease ownership. */
    QueueMetadata recoverQueue(QueueWithinCrawl queue) {
        Map<QueueWithinCrawl, QueueInterface> recovered = new java.util.LinkedHashMap<>();
        scanRows(queue, recovered);
        return (QueueMetadata) recovered.getOrDefault(queue, new QueueMetadata());
    }

    private void scanRows(QueueWithinCrawl only, Map<QueueWithinCrawl, QueueInterface> recovered) {
        UrlIndex index = new UrlIndex(rocksDB, urls, scheduled, metadata);
        byte[] prefix = only == null ? null : UrlIndex.queuePrefix(only);
        try (RocksIterator rows = rocksDB.newIterator(scheduled)) {
            if (prefix == null)
                rows.seekToFirst();
            else
                rows.seek(prefix);
            while (rows.isValid()) {
                byte[] key = rows.key();
                if (prefix != null && !UrlIndex.text(key).startsWith(UrlIndex.text(prefix)))
                    break;
                QueueWithinCrawl queue = UrlIndex.queueOf(key);
                String url = UrlIndex.scheduledUrl(queue, key);
                if (!java.util.Arrays.equals(rocksDB.get(urls, index.existenceKey(queue, url)), key))
                    throw new IllegalStateException("Scheduling row has no matching URL pointer");
                UrlIndex.validatePayload(queue, url, rows.value());
                ((QueueMetadata) recovered.computeIfAbsent(queue, ignored -> new QueueMetadata()))
                    .incrementActive();
                rows.next();
            }
            rows.status();
        } catch (RocksDBException | com.google.protobuf.InvalidProtocolBufferException failure) {
            throw new IllegalStateException("Cannot validate scheduling rows", failure);
        }
        try (RocksIterator rows = rocksDB.newIterator(urls)) {
            if (prefix == null)
                rows.seekToFirst();
            else
                rows.seek(prefix);
            while (rows.isValid()) {
                byte[] key = rows.key();
                if (prefix != null && !UrlIndex.text(key).startsWith(UrlIndex.text(prefix)))
                    break;
                QueueWithinCrawl queue = UrlIndex.queueOf(key);
                String url = UrlIndex.existenceUrl(queue, key);
                byte[] pointer = rows.value();
                index.validatePointer(queue, url, pointer);
                QueueMetadata state =
                    (QueueMetadata) recovered.computeIfAbsent(queue, ignored -> new QueueMetadata());
                if (pointer.length == 0)
                    state.incrementCompleted();
                rows.next();
            }
            rows.status();
        } catch (RocksDBException failure) {
            throw new IllegalStateException("Cannot validate URL pointers", failure);
        }
    }

    /**
     * Сохраняет вспомогательные счётчики очередей в прежнем восьмибайтовом формате.
     *
     * <p>Служба вызывает метод при остановке под admissionLock после ожидания
     * унаследованных пулов. Обход карты выполняется под её монитором; порядок
     * блокировок и владение базой не меняются.</p>
     *
     * @throws RocksDBException при ошибке сохранения счётчиков
     */
    void writeQueueInfos() throws RocksDBException {
        long start = System.currentTimeMillis();
        int queuesWritten = 0;
        if (!queues.isEmpty()) {
            ByteBuffer bb = ByteBuffer.allocate(8);
            synchronized (queues) {
                for (Entry<QueueWithinCrawl, QueueInterface> entry : queues.entrySet()) {
                    queuesWritten++;
                    int active, completed;
                    synchronized (entry.getValue()) {
                        active = entry.getValue().countActive();
                        completed = entry.getValue().getCountCompleted();
                    }
                    bb.putInt(active);
                    bb.putInt(completed);
                    rocksDB.put(
                        metadata, entry.getKey().toString().getBytes(StandardCharsets.UTF_8), bb.array());
                    bb.clear();
                }
            }
        }
        long end = System.currentTimeMillis();
        LOG.info("writeQueueInfos stored stats for {} queues in {} msec", queuesWritten, (end - start));
    }

    /**
     * Удаляет устаревший вспомогательный checkpoint после проверки постоянных строк.
     *
     * <p>Допускается только до публикации службы без конкурентных операций.
     * Созданный итератор закрывается локально, карта и дескрипторы заимствованы.</p>
     *
     * @throws RocksDBException при ошибке чтения или удаления диапазона
     */
    private void discardQueueInfos() throws RocksDBException {
        byte[] first = null, last = null;
        try (RocksIterator rows = rocksDB.newIterator(metadata)) {
            rows.seekToFirst();
            while (rows.isValid()) {
                if (first == null)
                    first = rows.key();
                last = rows.key();
                rows.next();
            }
            rows.status();
        }
        if (first != null)
            try (org.rocksdb.WriteBatch batch = new org.rocksdb.WriteBatch();
                org.rocksdb.WriteOptions options = new org.rocksdb.WriteOptions().setSync(true)) {
                batch.deleteRange(metadata, first, last);
                batch.delete(metadata, last);
                rocksDB.write(options, batch);
            }
    }
}
