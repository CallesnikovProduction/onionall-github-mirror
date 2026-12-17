// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.util.Arrays;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;

/**
 * <b>Представление ключей URL и чтение указателей scheduling.</b>
 *
 * <p>Сохраняет прежний бинарный формат: UTF-8, нормализованная очередь,
 * разделитель и десятизначная дата. Не управляет Admission, квотами и leases.</p>
 * <p>База и handles заимствованы. Наблюдение выполняется под admissionLock и
 * monitor очереди, которые удерживает вызывающая сторона; новых locks нет.</p>
 * <p>Рецензент: Stephan Kolesnikov.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
final class UrlIndex {
    // TODO(IDX-001): DecimalFormat разделяется между экземплярами службы, а
    // admissionLock принадлежит экземпляру. Нужен отдельный multi-instance тест;
    // в этой декомпозиции форматирование и синхронизация сохранены буквально.
    /**
     * <b>Формат ключа индекса.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static final DecimalFormat DF = new DecimalFormat("0000000000");
    /**
     * <b>Заимствованные native ресурсы; только RocksDBService закрывает их.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final RocksDB rocksDB;
    /**
     * <b>Записи адресов; записи расписания.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final ColumnFamilyHandle urls, scheduled;

    /**
     * <b>Создание экземпляра UrlIndex.</b>
     *
     * @param rocksDB локальная база RocksDB
     * @param urls записи адресов
     * @param scheduled записи расписания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    UrlIndex(RocksDB rocksDB, ColumnFamilyHandle urls, ColumnFamilyHandle scheduled) {
        this.rocksDB = rocksDB;
        this.urls = urls;
        this.scheduled = scheduled;
    }

    /**
     * <b>Кодирует scheduling key; вызывающий сохраняет прежний admissionLock.</b>
     *
     * @param queue нормализованная очередь
     * @param epoch дата следующей выдачи в секундах
     * @param url URL без дополнительной нормализации
     * @return ключ в прежнем UTF-8 формате
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    byte[] schedulingKey(QueueWithinCrawl queue, long epoch, String url) {
        return (queue.toString() + "_" + DF.format(epoch) + "_" + url)
            .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * <b>Копия одной строки без заимствованных native ресурсов.</b>
     *
     * <p>Связывает записи с порядком выдачи; не вызывает внешний получатель.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static final class DueRow {
        /**
         * <b>Ключ записи.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final byte[] key;
        /**
         * <b>Сведения об адресе.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        final URLInfo info;

        /**
         * <b>Создание экземпляра DueRow.</b>
         *
         * @param key ключ записи
         * @param info сведения об адресе
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        DueRow(byte[] key, URLInfo info) {
            this.key = key;
            this.info = info;
        }
    }

    /**
     * <b>Поиск следующей доступной строки индекса.</b>
     *
     * <p>Возвращает ближайшую строку строго после курсора. После callback строка
     * курсора могла исчезнуть: seek уже указывает на следующий ключ в этом случае.
     * Порядок прежний: очередь, дата, UTF-8 URL. Пара ключ/указатель проверяется
     * под admissionLock до изменения локального состояния выдачи.
     *
     * @param id идентификатор
     * @param cursor позиция продолжения
     * @param cutoff граница отбора
     * @return следующая подходящая строка или null при исчерпании диапазона
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    DueRow nextDue(QueueWithinCrawl id, DueRow cursor, long cutoff) {
        String prefix = id.toString() + "_";
        try (RocksIterator rows = rocksDB.newIterator(scheduled)) {
            rows.seek(cursor == null ? prefix.getBytes(StandardCharsets.UTF_8) : cursor.key);
            if (cursor != null && rows.isValid() && Arrays.equals(rows.key(), cursor.key)) {
                rows.next();
            }
            if (!rows.isValid()) {
                rows.status();
                return null;
            }
            byte[] key = rows.key();
            String encoded = new String(key, StandardCharsets.UTF_8);
            if (!encoded.startsWith(prefix)) return null;
            int separator = encoded.indexOf('_', prefix.length());
            if (separator < 0) throw new IllegalStateException("Invalid scheduling key");
            if (Long.parseLong(encoded.substring(prefix.length(), separator)) > cutoff) return null;
            URLInfo info = URLInfo.parseFrom(rows.value());
            String url = encoded.substring(separator + 1);
            if (!url.equals(info.getUrl())
                    || !id.equals(CrawlID.normaliseCrawlID(info.getCrawlID()), info.getKey())
                    || !Arrays.equals(key, rocksDB.get(urls, (prefix + url).getBytes(StandardCharsets.UTF_8)))) {
                throw new IllegalStateException("Inconsistent scheduling entry");
            }
            return new DueRow(key, info);
        } catch (RocksDBException | InvalidProtocolBufferException e) {
            throw new IllegalStateException("Cannot read scheduling entry", e);
        }
    }

    /**
     * <b>Читает состояние указателя без выдачи URL или изменения leases.</b>
     *
     * @param id crawl ID
     * @param url исходный URL
     * @param now время наблюдения в секундах
     * @param held уже прочитанные leases той же очереди
     * @return прежняя JSON-проекция состояния, без вывода об успехе fetch
     * @throws RocksDBException при ошибке чтения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    com.google.gson.JsonObject observe(String id, String url, long now,
                                                     java.util.Map<String, Long> held) throws RocksDBException {
        QueueWithinCrawl q = QueueWithinCrawl.get(java.net.URI.create(url).getHost(), id);
        String prefix = q.toString() + "_";
        byte[] pointer = rocksDB.get(urls,
            (prefix + url).getBytes(StandardCharsets.UTF_8));
        com.google.gson.JsonObject result = new com.google.gson.JsonObject();
        String state = "UNKNOWN";
        result.add("next_due_epoch", com.google.gson.JsonNull.INSTANCE);
        result.add("lease_until_epoch", com.google.gson.JsonNull.INSTANCE);
        if (pointer != null && pointer.length == 0) state = "UNSCHEDULED";
        else if (pointer != null && rocksDB.get(scheduled, pointer) != null) {
            String key = new String(pointer, StandardCharsets.UTF_8);
            int separator = key.indexOf('_', prefix.length());
            if (!key.startsWith(prefix) || separator < 0 || !key.substring(separator + 1).equals(url))
                throw new IllegalStateException("Invalid scheduling pointer");
            long due = Long.parseLong(key.substring(prefix.length(), separator));
            result.addProperty("next_due_epoch", due);
            state = held.containsKey(url) ? "HELD" : due > now ? "SCHEDULED_WAIT" : "PENDING";
            if (held.containsKey(url)) result.addProperty("lease_until_epoch", held.get(url));
        }
        result.addProperty("state", state);
        return result;
    }

}
