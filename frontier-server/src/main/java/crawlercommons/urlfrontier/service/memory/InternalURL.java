// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.io.Serializable;
import java.time.Instant;

/**
 * <b>Внутренняя запись адреса.</b>
 *
 * <p>simpler than the objects from gRPC + sortable and have equals based on URL only. The metadata key
 * values are compressed into a single byte array.
 * Хранит представление для очереди в памяти; не записывает его в RocksDB.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
class InternalURL implements Comparable<InternalURL>, Serializable {

    /**
     * <b>Назначенное время обработки.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public long nextFetchDate;
    /**
     * <b>Адрес записи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public String url;
    /**
     * <b>Сериализованное представление.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public byte[] serialised;
    /**
     * <b>Идентификатор задания.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public String crawlID;

    // this is set when the URL is sent for processing
    // so that a subsequent call to getURLs does not send it again
    /**
     * <b>Срок удержания.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public long heldUntil = -1;

    /**
     * <b>Закрытый конструктор InternalURL.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private InternalURL() {}

    /*
     * Returns the key if any, whether it is a discovered URL or not and an internal
     * object to represent it
     **/
    /**
     * <b>Построение внутренней записи из сообщения.</b>
     *
     * @param i позиция элемента
     * @return внутренняя запись адреса
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static Object[] from(URLItem i) {
        InternalURL iu = new InternalURL();
        URLInfo info;
        Boolean disco = Boolean.TRUE;
        if (i.hasDiscovered()) {
            info = i.getDiscovered().getInfo();
            iu.nextFetchDate = Instant.now().getEpochSecond();
        } else {
            KnownURLItem known = i.getKnown();
            info = known.getInfo();
            iu.nextFetchDate = known.getRefetchableFromDate();
            disco = Boolean.FALSE;
        }
        // keep the whole original serialization into memory
        iu.serialised = info.toByteArray();
        iu.url = info.getUrl();
        iu.crawlID = info.getCrawlID();
        return new Object[] {info.getKey(), disco, iu};
    }

    /**
     * <b>Порядок сравнения записей.</b>
     *
     * @param arg0 сравниваемое значение
     * @return знак сравнения записей
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public int compareTo(InternalURL arg0) {
        int comp = Long.compare(nextFetchDate, arg0.nextFetchDate);
        if (comp == 0) {
            return url.compareTo(arg0.url);
        }
        return comp;
    }

    /**
     * <b>Сравнение значений на равенство.</b>
     *
     * @param obj сравниваемое значение
     * @return признак равенства
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public boolean equals(Object obj) {
        return url.equals(((InternalURL) obj).url);
    }

    /**
     * <b>Установка срока удержания.</b>
     *
     * @param t причина завершения потока
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    void setHeldUntil(long t) {
        heldUntil = t;
    }

    /**
     * <b>Хеш для размещения значения в коллекции.</b>
     *
     * @return хеш значения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public int hashCode() {
        return url.hashCode();
    }

    /**
     * <b>Преобразование записи в сообщение URLInfo.</b>
     *
     * @param prefixed_key ключ с префиксом задания
     * @return сообщение для получателя
     * @throws InvalidProtocolBufferException при отказе операции
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public URLInfo toURLInfo(QueueWithinCrawl prefixed_key) throws InvalidProtocolBufferException {
        URLInfo unfrozen = URLInfo.parseFrom(serialised);
        return URLInfo.newBuilder()
                .setKey(prefixed_key.getQueue())
                .setCrawlID(prefixed_key.getCrawlid())
                .setUrl(url)
                .putAllMetadata(unfrozen.getMetadataMap())
                .build();
    }
}
