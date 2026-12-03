// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.function.Consumer;

/**
 * <b>Очередь планирования URL для in-memory реализации Frontier.</b>
 *
 * <p>Хранит запланированные URL в приоритетной куче,
 * завершённые URL — в отдельном множестве.
 *
 * <p>Управляет переходами между состояниями URL, ограничениями
 * обхода, временными резервированиями и метаданными очереди.
 *
 * <p>Составные операции над кучей и резервированиями выполняются
 * под монитором экземпляра очереди. Унаследованные операции
 * PriorityQueue требуют внешней синхронизации.
 *
 * <p>Не обеспечивает постоянное хранение состояния,
 * сетевое получение URL или подтверждение успешности обхода.
 *
 * @author GPT-6.2 Sol
 * @Reviewer Stephan Kolesnikov
 */
public class URLQueue
        extends java.util.PriorityQueue<InternalURL>
        implements crawlercommons.urlfrontier.service.QueueInterface {

    private static final long serialVersionUID = 1787185139558575689L;

    // Service operations lock this queue for compound heap/lease changes; metadata uses the same monitor.

    /**
     * Создаёт пустую очередь планирования.
     */
    URLQueue() {}

    /**
     * Создаёт очередь с первоначальным запланированным URL.
     *
     * @param initial первоначальный элемент очереди
     * @throws NullPointerException если элемент равен null
     */
    public URLQueue(InternalURL initial) {
        this.add(initial);
    }

    /**
     * URL, исключённые из дальнейшего планирования
     * до явного повторного назначения.
     */
    private final HashSet<String> completed = new HashSet<>();

    /**
     * Максимальное количество завершённых URL.
     * Нулевое значение означает отсутствие ограничения.
     */
    private int crawlLimit;

    /**
     * Временная граница блокировки выдачи URL из очереди.
     * Значение -1 обозначает начальное состояние.
     */
    private long blockedUntil = -1;

    /**
     * Настроенная задержка выдачи URL.
     * Значение -1 обозначает отсутствие явно заданной задержки.
     */
    private int delay = -1;

    /**
     * Временная отметка последней выдачи URL из очереди.
     */
    private long lastProduced = 0;

    /**
     * <b>Подсчитывает URL с действующими резервированиями.</b>
     *
     * <p>Проверяет все элементы кучи, поскольку порядок её
     * итерации не соответствует порядку приоритетов.
     *
     * <p>Резервирование считается действующим, если срок
     * его окончания строго больше текущего времени.
     *
     * @param now текущая временная отметка
     * @return количество действующих резервирований
     */
    @Override
    public synchronized int getInProcess(
            long now
    ) {
        // Heap iteration is unordered: every entry can contain an outstanding lease.
        Iterator<InternalURL> iter = this.iterator();
        int inproc = 0;
        while (iter.hasNext()) {
            InternalURL iu = iter.next();
            if (iu.leaseExpiresAt() > now)
                inproc++;
        }
        return inproc;
    }

    /**
     * <b>Проверяет наличие URL в состоянии очереди.</b>
     *
     * <p>Учитывает как запланированные, так и завершённые URL.
     * Идентичность определяется адресом URL.
     *
     * @param iu проверяемый объект
     * @return true, если URL известен очереди;
     *         false для отсутствующего или несовместимого объекта
     */
    @Override
    public synchronized boolean contains(
            Object iu
    ) {
        if (!(iu instanceof InternalURL))
            return false;
        if (completed.contains(((InternalURL) iu).url)) {
            return true;
        }
        return super.contains(iu);
    }

    /**
     * <b>Переводит URL в завершённое состояние.</b>
     *
     * <p>Удаляет соответствующие элементы из кучи планирования
     * и регистрирует URL в множестве завершённых.
     *
     * <p>Повторное завершение того же URL не увеличивает
     * количество завершённых элементов.
     *
     * @param url адрес завершаемого URL
     * @throws NullPointerException если URL равен null
     */
    public synchronized void addToCompleted(
            String url
    ) {
        java.util.Objects.requireNonNull(url, "url");
        super.removeIf(item -> item.url.equals(url));
        completed.add(url);
    }

    /**
     * @return количество уникальных завершённых URL
     */
    @Override
    public synchronized int getCountCompleted() {
        return completed.size();
    }

    /**
     * Устанавливает временную границу блокировки очереди.
     *
     * @param until временная отметка окончания блокировки
     */
    @Override
    public synchronized void setBlockedUntil(
            long until
    ) {
        blockedUntil = until;
    }

    /**
     * @return временная граница блокировки очереди
     */
    @Override
    public synchronized long getBlockedUntil() {
        return blockedUntil;
    }

    /**
     * Устанавливает задержку выдачи URL.
     *
     * @param delayRequestable значение задержки
     */
    @Override
    public synchronized void setDelay(
            int delayRequestable
    ) {
        this.delay = delayRequestable;
    }

    /**
     * @return настроенная задержка выдачи URL
     */
    @Override
    public synchronized int getDelay() {
        return delay;
    }

    /**
     * Обновляет временную отметку последней выдачи URL.
     *
     * @param lastProduced временная отметка выдачи
     */
    @Override
    public synchronized void setLastProduced(
            long lastProduced
    ) {
        this.lastProduced = lastProduced;
    }

    /**
     * @return временная отметка последней выдачи URL
     */
    @Override
    public synchronized long getLastProduced() {
        return lastProduced;
    }

    /**
     * <b>Возвращает количество запланированных URL.</b>
     *
     * <p>Учитывает все элементы кучи, включая отложенные
     * URL и URL с действующими резервированиями.
     *
     * @return размер очереди планирования
     */
    @Override
    public synchronized int countActive() {
        return this.size();
    }

    /**
     * Проверяет принадлежность URL множеству завершённых.
     *
     * @param url проверяемый адрес
     * @return true, если URL зарегистрирован как завершённый
     */
    public synchronized boolean isCompleted(
            String url
    ) {
        return completed.contains(url);
    }

    /**
     * <b>Устанавливает ограничение количества завершённых URL.</b>
     *
     * <p>Нулевое значение отключает ограничение.
     * Изменение лимита не удаляет существующие элементы
     * и не отзывает ранее выданные резервирования.
     *
     * @param crawlLimit неотрицательное значение лимита
     * @throws IllegalArgumentException если лимит отрицательный
     */
    @Override
    public synchronized void setCrawlLimit(
            int crawlLimit
    ) {
        if (crawlLimit < 0)
            throw new IllegalArgumentException("Crawl limit must not be negative");
        this.crawlLimit = crawlLimit;
    }

    /**
     * Проверяет достижение установленного лимита завершения.
     *
     * <p>Действующие резервирования при этой проверке
     * не учитываются.
     *
     * @return true, если установленный лимит достигнут
     */
    @Override
    public synchronized Boolean isLimitReached() {
        return crawlLimit > 0 && getCountCompleted() >= crawlLimit;
    }

    /**
     * <b>Возвращает независимый снимок завершённых URL.</b>
     *
     * <p>Последующие изменения очереди не отражаются
     * в возвращённом множестве.
     *
     * @return неизменяемый снимок завершённых URL
     */
    public synchronized Set<String> getCompleted() {
        return Set.copyOf(completed);
    }

    /**
     * <b>Повторно назначает URL для планирования.</b>
     *
     * <p>Удаляет предыдущий запланированный экземпляр
     * и исключает URL из множества завершённых,
     * после чего помещает новый элемент в кучу.
     *
     * <p>Переход выполняется под единым монитором очереди.
     *
     * @param item новое представление запланированного URL
     */
    synchronized void reschedule(
            InternalURL item
    ) {
        super.remove(item);
        completed.remove(item.url);
        super.add(item);
    }

    /**
     * <b>Вычисляет доступную ёмкость выдачи URL.</b>
     *
     * <p>Учитывает запрошенное количество элементов,
     * действующие резервирования и оставшийся лимит обхода.
     *
     * <p>Не создаёт резервирования и не изменяет состояние очереди.
     * Для согласованного резервирования результат должен
     * использоваться в рамках той же критической секции.
     *
     * @param now текущая временная отметка
     * @param requested запрошенное количество URL
     * @return неотрицательное количество доступных мест
     *         для новых резервирований
     */
    synchronized int capacity(
            long now, int requested
    ) {
        int held = getInProcess(now);
        int available = Math.max(0, requested - held);
        return crawlLimit > 0
            ? (int) Math.min(
                    available,
                    Math.max(
                            0L,
                            (long) crawlLimit - completed.size() - held
                    ))
            : available;
    }

    /**
     * <b>Выполняет обход завершённых URL без создания снимка.</b>
     *
     * <p>Вызывает переданный обработчик под монитором очереди.
     * Обработчик должен быть кратковременным и не изменять
     * множество завершённых URL во время обхода.
     *
     * <p>Предназначен для внутренних операций чтения,
     * включая построение страниц результатов.
     *
     * @param visitor обработчик завершённых URL
     */
    synchronized void visitCompleted(
            Consumer<String> visitor
    ) {
        completed.forEach(visitor);
    }

    /**
     * <b>Восстанавливает сериализованное состояние очереди.</b>
     *
     * <p>После стандартной десериализации проверяет допустимость
     * лимита обхода и наличие множества завершённых URL.
     *
     * <p>Не выполняет полную проверку согласованности
     * всех элементов восстановленной очереди.
     *
     * @param input поток сериализованных данных
     * @throws java.io.IOException при ошибке чтения
     *         или недопустимом состоянии очереди
     * @throws ClassNotFoundException если класс сериализованного
     *         объекта недоступен
     */
    private void readObject(
            java.io.ObjectInputStream input
    ) throws java.io.IOException, ClassNotFoundException {
        input.defaultReadObject();
        if (crawlLimit < 0 || completed == null)
            throw new java.io.InvalidObjectException("Invalid queue state");
    }
}
