// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;

/**
 * <b>Представление ключей URL и чтение указателей scheduling.</b>
 *
 * <p>Сохраняет прежний бинарный формат: UTF-8, нормализованная очередь,
 * разделитель и десятизначная дата. Не управляет Admission, квотами и leases.</p>
 * <p>База и handles заимствованы. Наблюдение выполняется под admissionLock и
 * monitor очереди, которые удерживает вызывающий AdmissionState; новых locks нет.</p>
 *
 * @author GPT-6.1 Sol
 * @Reviewer Stephan Kolesnikov
 */
final class UrlIndex {
    /** Заимствованные native ресурсы; только RocksDBService закрывает их. */
    private final RocksDB rocksDB;
    private final ColumnFamilyHandle urls, scheduled, metadata;

    UrlIndex(
        RocksDB rocksDB, ColumnFamilyHandle urls, ColumnFamilyHandle scheduled, ColumnFamilyHandle metadata) {
        this.rocksDB = rocksDB;
        this.urls = urls;
        this.scheduled = scheduled;
        this.metadata = metadata;
    }

    /**
     * Кодирует scheduling key; вызывающий сохраняет прежний admissionLock.
     * @param queue нормализованная очередь
     * @param epoch дата следующей выдачи в секундах
     * @param url URL без дополнительной нормализации
     * @return ключ в прежнем UTF-8 формате
     */
    byte[] schedulingKey(QueueWithinCrawl queue, long epoch, String url) {
        requireQueueIdentity(queue);
        return (queue.toString() + "_"
            + new DecimalFormat(
                "0000000000", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT))
                .format(epoch)
            + "_" + url)
            .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Читает состояние указателя без выдачи URL или изменения leases.
     * @param id crawl ID
     * @param url исходный URL
     * @param now время наблюдения в секундах
     * @param held уже прочитанные leases той же очереди
     * @return прежняя JSON-проекция состояния, без вывода об успехе fetch
     * @throws RocksDBException при ошибке чтения
     */
    com.google.gson.JsonObject observe(String id, String url, long now, java.util.Map<String, Long> held)
        throws RocksDBException {
        QueueWithinCrawl q = QueueWithinCrawl.get(java.net.URI.create(url).getHost(), id);
        byte[] pointer = rocksDB.get(urls, existenceKey(q, url));
        com.google.gson.JsonObject result = new com.google.gson.JsonObject();
        String state = "UNKNOWN";
        result.add("next_due_epoch", com.google.gson.JsonNull.INSTANCE);
        result.add("lease_until_epoch", com.google.gson.JsonNull.INSTANCE);
        if (pointer != null) {
            try {
                item(q, url, pointer);
            } catch (com.google.protobuf.InvalidProtocolBufferException invalid) {
                throw new IllegalStateException("Invalid URL metadata", invalid);
            }
            if (pointer.length == 0)
                state = "UNSCHEDULED";
            else {
                long due = scheduledEpoch(q, pointer);
                result.addProperty("next_due_epoch", due);
                Long until = held.get(url);
                boolean leased = until != null && until > now;
                state = leased ? "HELD" : due > now ? "SCHEDULED_WAIT" : "PENDING";
                if (leased)
                    result.addProperty("lease_until_epoch", until);
            }
        }
        result.addProperty("state", state);
        return result;
    }

    /** Bounded immutable payload page; no native iterator escapes the read operation. */
    static final class DuePage {
        final java.util.List<crawlercommons.urlfrontier.Urlfrontier.URLInfo> rows;
        final byte[] cursor;
        final boolean exhausted;
        DuePage(java.util.List<crawlercommons.urlfrontier.Urlfrontier.URLInfo> rows,
                byte[] cursor, boolean exhausted) {
            this.rows = java.util.Collections.unmodifiableList(rows);
            this.cursor = cursor;
            this.exhausted = exhausted;
        }
    }

    /** Caller holds admissionLock and queue monitor. Lease ownership remains with the service. */
    DuePage duePage(QueueWithinCrawl queue, QueueMetadata metadata, int capacity, long now, byte[] after) {
        byte[] prefix = queuePrefix(queue), cursor = after;
        String prefixText = text(prefix);
        java.util.List<crawlercommons.urlfrontier.Urlfrontier.URLInfo> selected = new java.util.ArrayList<>();
        try (org.rocksdb.RocksIterator rows = rocksDB.newIterator(scheduled)) {
            rows.seek(after == null ? prefix : after);
            if (after != null && rows.isValid() && java.util.Arrays.equals(rows.key(), after)) rows.next();
            while (rows.isValid() && selected.size() < capacity) {
                byte[] key = rows.key();
                if (!text(key).startsWith(prefixText)) break;
                cursor = key;
                String url = scheduledUrl(queue, key);
                if (scheduledEpoch(queue, key) <= now && !metadata.isHeld(url, now)) {
                    if (!java.util.Arrays.equals(rocksDB.get(urls, existenceKey(queue, url)), key))
                        throw new IllegalStateException("Scheduling row has no matching URL pointer");
                    selected.add(validatePayload(queue, url, rows.value()));
                }
                rows.next();
            }
            boolean exhausted = !rows.isValid() || !text(rows.key()).startsWith(prefixText);
            rows.status();
            return new DuePage(selected, cursor, exhausted);
        } catch (RocksDBException | com.google.protobuf.InvalidProtocolBufferException failure) {
            throw new IllegalStateException("Cannot scan scheduled URLs", failure);
        }
    }

    byte[] existenceKey(QueueWithinCrawl queue, String url) {
        requireQueueIdentity(queue);
        if (url.isEmpty())
            throw new IllegalArgumentException("Empty URL identity");
        return (queue + "_" + url).getBytes(StandardCharsets.UTF_8);
    }

    static byte[] queuePrefix(QueueWithinCrawl queue) {
        requireQueueIdentity(queue);
        return (queue + "_").getBytes(StandardCharsets.UTF_8);
    }

    static byte[] prefixEnd(byte[] prefix) {
        byte[] end = prefix.clone();
        for (int i = end.length - 1; i >= 0; i--) {
            if ((end[i] & 255) != 255) {
                end[i]++;
                return java.util.Arrays.copyOf(end, i + 1);
            }
        }
        throw new IllegalArgumentException("Prefix has no exclusive upper bound");
    }

    static long scheduledEpoch(QueueWithinCrawl queue, byte[] key) {
        String value = text(key), prefix = queue + "_";
        int separator = value.indexOf('_', prefix.length());
        if (!value.startsWith(prefix) || separator < 0)
            throw new IllegalStateException("Invalid scheduling key");
        String date = value.substring(prefix.length(), separator);
        long epoch;
        try {
            epoch = Long.parseLong(date);
        } catch (NumberFormatException invalid) {
            throw new IllegalStateException("Invalid scheduling date", invalid);
        }
        String canonical =
            new DecimalFormat("0000000000", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT))
                .format(epoch);
        if (!date.equals(canonical))
            throw new IllegalStateException("Noncanonical scheduling date");
        return epoch;
    }

    static String scheduledUrl(QueueWithinCrawl queue, byte[] key) {
        String value = text(key), prefix = queue + "_";
        scheduledEpoch(queue, key);
        return value.substring(value.indexOf('_', prefix.length()) + 1);
    }

    crawlercommons.urlfrontier.Urlfrontier.URLItem read(QueueWithinCrawl queue, String url)
        throws RocksDBException, com.google.protobuf.InvalidProtocolBufferException {
        byte[] pointer = rocksDB.get(urls, existenceKey(queue, url));
        return pointer == null ? null : item(queue, url, pointer);
    }

    private crawlercommons.urlfrontier.Urlfrontier.URLItem item(QueueWithinCrawl queue, String url,
        byte[] pointer) throws RocksDBException, com.google.protobuf.InvalidProtocolBufferException {
        var info = crawlercommons.urlfrontier.Urlfrontier.URLInfo.newBuilder()
                       .setCrawlID(queue.getCrawlid())
                       .setKey(queue.getQueue())
                       .setUrl(url)
                       .build();
        long due = 0;
        if (pointer.length != 0) {
            due = scheduledEpoch(queue, pointer);
            if (!scheduledUrl(queue, pointer).equals(url))
                throw new IllegalStateException("Invalid scheduling pointer URL");
            byte[] value = rocksDB.get(scheduled, pointer);
            if (value == null)
                throw new IllegalStateException("Missing scheduling row");
            info = validatePayload(queue, url, value);
        }
        return crawlercommons.urlfrontier.Urlfrontier.URLItem.newBuilder()
            .setKnown(crawlercommons.urlfrontier.Urlfrontier.KnownURLItem.newBuilder()
                    .setInfo(info)
                    .setRefetchableFromDate(due))
            .build();
    }

    static String text(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new IllegalStateException("Invalid UTF-8 storage key", invalid);
        }
    }

    private static void requireQueueIdentity(QueueWithinCrawl queue) {
        QueueWithinCrawl decoded;
        try {
            decoded = QueueWithinCrawl.parseAndDeNormalise(queue.toString() + "_");
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid queue identity", invalid);
        }
        if (!queue.equals(decoded))
            throw new IllegalArgumentException("Ambiguous legacy queue encoding");
    }

    static QueueWithinCrawl queueOf(byte[] key) {
        String encoded = text(key);
        try {
            QueueWithinCrawl queue = QueueWithinCrawl.parseAndDeNormalise(encoded);
            if (!encoded.startsWith(text(queuePrefix(queue))))
                throw new IllegalStateException("Invalid queue prefix");
            return queue;
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            throw new IllegalStateException("Invalid stored queue identity", invalid);
        }
    }

    static String existenceUrl(QueueWithinCrawl queue, byte[] key) {
        String value = text(key), prefix = text(queuePrefix(queue));
        if (!value.startsWith(prefix) || value.length() == prefix.length())
            throw new IllegalStateException("Invalid existence key");
        return value.substring(prefix.length());
    }

    static crawlercommons.urlfrontier.Urlfrontier.URLInfo validatePayload(QueueWithinCrawl queue, String url,
        byte[] bytes) throws com.google.protobuf.InvalidProtocolBufferException {
        var info = crawlercommons.urlfrontier.Urlfrontier.URLInfo.parseFrom(bytes);
        if (!url.equals(info.getUrl()) || !queue.getQueue().equals(info.getKey())
            || !queue.getCrawlid().equals(
                crawlercommons.urlfrontier.CrawlID.normaliseCrawlID(info.getCrawlID())))
            throw new IllegalStateException("Stored URLInfo identity disagrees with storage key");
        return info;
    }

    void validatePointer(QueueWithinCrawl queue, String url, byte[] pointer) throws RocksDBException {
        try {
            item(queue, url, pointer);
        } catch (com.google.protobuf.InvalidProtocolBufferException invalid) {
            throw new IllegalStateException("Invalid stored URL metadata", invalid);
        }
    }

    void delete(QueueWithinCrawl queue, String crawl, Runnable beforeCommit) throws RocksDBException {
        byte[] prefix = queue == null ? (crawl.replace("_", "%5F") + "_").getBytes(StandardCharsets.UTF_8)
                                      : queuePrefix(queue);
        byte[] end = prefixEnd(prefix);
        try (var batch = new org.rocksdb.WriteBatch();
            var options = new org.rocksdb.WriteOptions().setSync(true)) {
            batch.deleteRange(urls, prefix, end);
            batch.deleteRange(scheduled, prefix, end);
            if (queue == null)
                batch.deleteRange(metadata, prefix, end);
            else
                batch.delete(metadata, queue.toString().getBytes(StandardCharsets.UTF_8));
            if (beforeCommit != null)
                beforeCommit.run();
            rocksDB.write(options, batch);
        }
    }

    /**
     * Each cursor step owns and closes its native iterator. Abandoning a Java iterator owns no native state.
     * The caller serializes steps with the owning service's lifecycle/mutation lock.
     */
    java.util.Iterator<crawlercommons.urlfrontier.Urlfrontier.URLItem> iterator(
        QueueWithinCrawl queue, long start, long max) {
        if (start < 0 || max < 0)
            throw new IllegalArgumentException("Negative pagination");
        return new java.util.Iterator<>() {
            final byte[] prefix = queuePrefix(queue);
            byte[] last;
            long remainingSkip = start, sent;
            crawlercommons.urlfrontier.Urlfrontier.URLItem next;
            boolean exhausted;
            public boolean hasNext() {
                if (next != null)
                    return true;
                if (exhausted || sent >= max)
                    return false;
                try (var it = rocksDB.newIterator(urls)) {
                    it.seek(last == null ? prefix : last);
                    if (last != null && it.isValid() && java.util.Arrays.equals(last, it.key()))
                        it.next();
                    while (it.isValid()) {
                        byte[] key = it.key();
                        String value = text(key), expected = queue + "_";
                        if (!value.startsWith(expected))
                            break;
                        if (remainingSkip > 0) {
                            remainingSkip--;
                            it.next();
                            continue;
                        }
                        next = item(queue, value.substring(expected.length()), it.value());
                        last = key;
                        return true;
                    }
                    it.status();
                    exhausted = true;
                    return false;
                } catch (RocksDBException | com.google.protobuf.InvalidProtocolBufferException e) {
                    exhausted = true;
                    throw new IllegalStateException("Cannot read URL index", e);
                }
            }
            public crawlercommons.urlfrontier.Urlfrontier.URLItem next() {
                if (!hasNext())
                    throw new java.util.NoSuchElementException();
                var result = next;
                next = null;
                sent++;
                return result;
            }
        };
    }
}
