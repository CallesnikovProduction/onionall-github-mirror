// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import crawlercommons.urlfrontier.service.QueueInterface;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * <b>Состояние очереди в памяти.</b>
 *
 * <p>Разделяет активные и завершённые адреса; не записывает их на диск.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class URLQueue extends PriorityQueue<InternalURL> implements QueueInterface {

    /**
     * <b>Создание экземпляра URLQueue.</b>
     *
     * @param initial начальное значение
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public URLQueue(InternalURL initial) {
        this.add(initial);
    }

    // keep a hash of the completed URLs
    // these won't be refetched
    /**
     * <b>Завершённые записи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private HashSet<String> completed = new HashSet<>();

    /**
     * <b>Предельное количество элементов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private Optional<Integer> limit = Optional.empty();

    /**
     * <b>Срок блокировки выдачи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private long blockedUntil = -1;

    /**
     * <b>Интервал выдачи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private int delay = -1;

    /**
     * <b>Момент последней выдачи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private long lastProduced = 0;

    /**
     * <b>Количество незавершённых выдач на указанный момент.</b>
     *
     * @param now момент наблюдения
     * @return количество незавершённых выдач на указанный момент
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public int getInProcess(long now) {
        // a URL in process has a heldUntil and is at the beginning of a queue
        Iterator<InternalURL> iter = this.iterator();
        int inproc = 0;
        while (iter.hasNext()) {
            InternalURL iu = iter.next();
            if (iu.heldUntil > now) inproc++;
            // can stop if no heldUntil at all
            else if (iu.heldUntil == -1) return inproc;
        }
        return inproc;
    }

    /**
     * <b>Проверка наличия адреса.</b>
     *
     * @param iu обрабатываемая запись
     * @return true, если адрес присутствует в очереди
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public boolean contains(Object iu) {
        // been fetched before?
        if (completed.contains(((InternalURL) iu).url)) {
            return true;
        }
        return super.contains(iu);
    }

    /**
     * <b>Регистрация завершённого адреса.</b>
     *
     * @param url адрес записи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void addToCompleted(String url) {
        completed.add(url);
    }

    /**
     * <b>Количество завершённых адресов.</b>
     *
     * @return количество завершённых адресов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public int getCountCompleted() {
        return completed.size();
    }

    /**
     * <b>Установка срока блокировки.</b>
     *
     * @param until момент истечения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void setBlockedUntil(long until) {
        blockedUntil = until;
    }

    /**
     * <b>Срок окончания блокировки.</b>
     *
     * @return срок окончания блокировки
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public long getBlockedUntil() {
        return blockedUntil;
    }

    /**
     * <b>Изменение интервала выдачи.</b>
     *
     * @param delayRequestable интервал выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void setDelay(int delayRequestable) {
        this.delay = delayRequestable;
    }

    /**
     * <b>Время последней выдачи.</b>
     *
     * @return время последней выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public long getLastProduced() {
        return lastProduced;
    }

    /**
     * <b>Обновление времени последней выдачи.</b>
     *
     * @param lastProduced момент последней выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void setLastProduced(long lastProduced) {
        this.lastProduced = lastProduced;
    }

    /**
     * <b>Интервал между выдачами.</b>
     *
     * @return интервал между выдачами
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public int getDelay() {
        return delay;
    }

    /**
     * <b>Количество активных адресов.</b>
     *
     * @return количество активных адресов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public int countActive() {
        return this.size();
    }

    /**
     * <b>Проверка принадлежности к завершённым адресам.</b>
     *
     * @param url адрес записи
     * @return true, если адрес отмечен как завершённый
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public boolean isCompleted(String url) {
        return completed.contains(url);
    }

    /**
     * <b>Изменение предела очереди.</b>
     *
     * @param crawlLimit ограничение задания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void setCrawlLimit(int crawlLimit) {
        if (crawlLimit == 0) {
            limit = Optional.empty();
        } else {
            limit = Optional.of(crawlLimit);
        }
    }

    /**
     * <b>Проверка достижения предела очереди.</b>
     *
     * @return true, если достигнут установленный предел
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public Boolean isLimitReached() {
        if (limit.isEmpty()) {
            return false;
        }

        return getCountCompleted() >= limit.get();
    }

    /**
     * <b>Завершённые записи очереди.</b>
     *
     * @return The unmodifiable set of completed URLs
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Set<String> getCompleted() {
        return Collections.unmodifiableSet(completed);
    }
}
