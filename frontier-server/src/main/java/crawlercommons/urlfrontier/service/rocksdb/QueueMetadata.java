// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.service.QueueInterface;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <b>Счётчики и удержания очереди.</b>
 *
 * <p>Учитывает текущую выдачу в памяти; не восстанавливает удержания v1 после перезапуска.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class QueueMetadata implements QueueInterface {

    /**
     * <b>Создание экземпляра QueueMetadata.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public QueueMetadata() {}

    /**
     * <b>Observation only: unlike getInProcess/isHeld this never removes expired leases.</b>
     *
     * @param now момент наблюдения
     * @return адреса, удерживаемые на момент чтения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public synchronized java.util.Set<String> heldURLsAt(long now) {
        return new java.util.HashSet<>(leaseExpiriesAt(now).keySet());
    }

    /**
     * <b>Снимок сроков активных удержаний.</b>
     *
     * <p>Учитывает только неистёкшие удержания; не очищает карту и не продлевает срок.
     *
     * @param now момент наблюдения
     * @return сроки действующих удержаний по адресу
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public synchronized java.util.Map<String, Long> leaseExpiriesAt(long now) {
        java.util.Map<String, Long> result = new java.util.HashMap<>();
        beingProcessed.forEach((url, hold) -> {
            if (hold.until > now) result.put(url, hold.until);
        });
        return result;
    }

    /**
     * <b>number of URLs that are not scheduled anymore *.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final AtomicInteger completed = new AtomicInteger(0);

    /**
     * <b>number of URLs scheduled in the queue *.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final AtomicInteger active = new AtomicInteger(0);

    /**
     * <b>Предельное количество элементов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private volatile int limit;

    /**
     * <b>Срок блокировки выдачи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private volatile long blockedUntil = -1;

    /**
     * <b>Интервал выдачи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private volatile int delay = -1;

    /**
     * <b>Момент последней выдачи.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private volatile long lastProduced = 0;

    /**
     * <b>Удержания в памяти.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final Map<String, Hold> beingProcessed = new LinkedHashMap<>();

    /**
     * <b>Идентичность объекта различает две выдачи даже при совпадающем сроке.</b>
     *
     * <p>Только локальная запись v1: она не переживает перезапуск и не является
     * доказательством запуска задания или версией результата, полученного по RPC.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static final class Hold {
        /**
         * <b>Адрес записи.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        final String url;
        /**
         * <b>Момент истечения.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        final long until;
        /**
         * <b>Время выдачи.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        final long issued;
        /**
         * <b>Предыдущее значение.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        final long previous;

        /**
         * <b>Создание экземпляра Hold.</b>
         *
         * @param url адрес записи
         * @param until момент истечения
         * @param issued время выдачи
         * @param previous предыдущее значение
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        Hold(String url, long until, long issued, long previous) {
            this.url = url;
            this.until = until;
            this.issued = issued;
            this.previous = previous;
        }
    }

    /**
     * <b>Количество незавершённых выдач на указанный момент.</b>
     *
     * @param now момент наблюдения
     * @return количество незавершённых выдач на указанный момент
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public synchronized int getInProcess(long now) {
        beingProcessed.values().removeIf(hold -> hold.until <= now);
        return beingProcessed.size();
    }

    /**
     * <b>Полный обход истёкших записей нужен лишь при возможном исчерпании лимита.</b>
     *
     * @param maximum верхняя граница
     * @param now момент наблюдения
     * @return true, если остаётся место для выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    synchronized boolean hasCapacity(int maximum, long now) {
        return beingProcessed.size() < maximum || getInProcess(now) < maximum;
    }

    /**
     * <b>Удержание адреса до указанного времени.</b>
     *
     * @param url адрес записи
     * @param timeinSec интервал в секундах
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public synchronized void holdUntil(String url, long timeinSec) {
        beingProcessed.put(url, new Hold(url, timeinSec, lastProduced, lastProduced));
    }

    /**
     * <b>Проверка действующего удержания адреса.</b>
     *
     * @param url адрес записи
     * @param now момент наблюдения
     * @return true при действующем удержании адреса
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public synchronized boolean isHeld(String url, long now) {
        Hold hold = beingProcessed.get(url);
        if (hold == null) return false;
        if (hold.until > now) return true;
        beingProcessed.remove(url);
        return false;
    }

    /**
     * <b>Вызывающий проверяет доступность URL под тем же монитором.</b>
     *
     * @param url адрес записи
     * @param now момент наблюдения
     * @param seconds интервал в секундах
     * @return опубликованное удержание с информацией о прежней выдаче
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    synchronized Hold reserve(String url, long now, int seconds) {
        Hold hold = new Hold(url, Math.addExact(now, seconds), now, lastProduced);
        beingProcessed.put(url, hold);
        lastProduced = now;
        return hold;
    }

    /**
     * <b>Проверка принадлежности текущего удержания.</b>
     *
     * <p>Сравнивает экземпляры удержания, а не только адрес: замена не принадлежит прежнему вызову.
     *
     * @param hold удержание конкретной выдачи
     * @return true, если запись всё ещё соответствует этому экземпляру удержания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    synchronized boolean owns(Hold hold) {
        return beingProcessed.get(hold.url) == hold;
    }

    /**
     * <b>Только до попытки уведомления. Не затрагивает последующий статус или новую выдачу.</b>
     *
     * @param hold удержание конкретной выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    synchronized void releaseUnsent(Hold hold) {
        if (beingProcessed.remove(hold.url, hold) && lastProduced == hold.issued) {
            lastProduced = hold.previous;
        }
    }

    /**
     * <b>Снятие удержания адреса.</b>
     *
     * @param url адрес записи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public synchronized void removeFromProcessed(String url) {
        beingProcessed.remove(url);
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
        return completed.get();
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
     * <b>Уменьшение счётчика активных адресов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void decrementActive() {
        active.decrementAndGet();
    }

    /**
     * <b>Уменьшение счётчика завершённых адресов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void decrementCompleted() { completed.decrementAndGet(); }

    /**
     * <b>Увеличение счётчика активных адресов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void incrementActive() {
        active.incrementAndGet();
    }

    /**
     * <b>Установка числа активных адресов.</b>
     *
     * @param value передаваемое значение
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setActiveCount(int value) {
        active.set(value);
    }

    /**
     * <b>Установка числа завершённых адресов.</b>
     *
     * @param value передаваемое значение
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setCompletedCount(int value) {
        completed.set(value);
    }

    /**
     * <b>Увеличение счётчика завершённых адресов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void incrementCompleted() {
        completed.incrementAndGet();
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
        return active.get();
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
        limit = crawlLimit;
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
        int currentLimit = limit;
        return currentLimit != 0 && getCountCompleted() >= currentLimit;
    }
}
