// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

import crawlercommons.urlfrontier.CrawlID;

/**
 * <b>Составной ключ очереди.</b>
 *
 * <p>Различает одну очередь в разных заданиях; не несёт права доступа.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class QueueWithinCrawl implements Comparable<QueueWithinCrawl> {

    /**
     * <b>Очередь.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private String queue = "";
    /**
     * <b>Идентификатор задания.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private String crawlid = "";

    /**
     * <b>Получение значения по ключу.</b>
     *
     * @param queue очередь
     * @param crawlid идентификатор задания
     * @return пара идентификатора задания и имени очереди
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static QueueWithinCrawl get(String queue, String crawlid) {
        return new QueueWithinCrawl(queue, CrawlID.normaliseCrawlID(crawlid));
    }

    /**
     * <b>Создание экземпляра QueueWithinCrawl.</b>
     *
     * @param queue очередь
     * @param crawlid идентификатор задания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public QueueWithinCrawl(String queue, String crawlid) {
        super();
        this.queue = queue;
        this.crawlid = crawlid;
    }

    /**
     * <b>Имя очереди.</b>
     *
     * @return имя очереди
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public String getQueue() {
        return queue;
    }

    /**
     * <b>Установка имени очереди.</b>
     *
     * @param queue очередь
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setQueue(String queue) {
        this.queue = queue;
    }

    /**
     * <b>Идентификатор задания в ключе.</b>
     *
     * @return идентификатор задания в ключе
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public String getCrawlid() {
        return crawlid;
    }

    /**
     * <b>Установка идентификатора задания.</b>
     *
     * @param crawlid идентификатор задания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setCrawlid(String crawlid) {
        this.crawlid = crawlid;
    }

    /**
     * <b>Сравнение значений на равенство.</b>
     *
     * @param arg0 сравниваемое значение
     * @return признак равенства
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public boolean equals(Object arg0) {
        if (arg0 instanceof QueueWithinCrawl == false) return false;
        return equals((QueueWithinCrawl) arg0);
    }

    /**
     * <b>Сравнение значений на равенство.</b>
     *
     * @param qwc идентификатор очереди
     * @return признак равенства
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public boolean equals(QueueWithinCrawl qwc) {
        return this.getCrawlid().equals(qwc.getCrawlid()) && this.getQueue().equals(qwc.getQueue());
    }

    /**
     * <b>Сравнение значений на равенство.</b>
     *
     * @param crawlID идентификатор задания
     * @param queueID составной идентификатор очереди
     * @return признак равенства
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public boolean equals(String crawlID, String queueID) {
        return this.getCrawlid().equals(crawlID) && this.getQueue().equals(queueID);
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
        return this.getCrawlid().hashCode() + this.getQueue().hashCode();
    }

    /**
     * <b>Строковое представление значения.</b>
     *
     * @return строковое представление
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public String toString() {
        return this.getCrawlid().replaceAll("_", "%5F")
                + "_"
                + this.getQueue().replaceAll("_", "%5F");
    }

    /**
     * <b>Порядок сравнения записей.</b>
     *
     * @param target целевая запись
     * @return знак сравнения записей
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public int compareTo(QueueWithinCrawl target) {
        int diff = this.crawlid.compareTo(target.crawlid);
        if (diff != 0) return diff;
        return this.queue.compareTo(target.queue);
    }

    /**
     * <b>Разбор нормализованного ключа очереди.</b>
     *
     * @param currentKey текущий ключ
     * @return разобранный составной ключ
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static final QueueWithinCrawl parseAndDeNormalise(final String currentKey) {
        final int pos = currentKey.indexOf('_');
        final String crawlID = currentKey.substring(0, pos).replaceAll("%5F", "_");
        int pos2 = currentKey.indexOf('_', pos + 1);
        // no separator? just normalise whatever is left
        if (pos2 == -1) pos2 = currentKey.length();
        final String queueID = currentKey.substring(pos + 1, pos2).replaceAll("%5F", "_");
        return QueueWithinCrawl.get(queueID, crawlID);
    }
}
