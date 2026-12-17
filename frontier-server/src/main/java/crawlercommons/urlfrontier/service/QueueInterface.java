// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

/**
 * <b>Defines the behaviour of a queue *.</b>
 *
 * <p>Описывает ограничения и счётчики; не хранит тело страницы.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public interface QueueInterface {

    /**
     * <b>Установка срока блокировки.</b>
     *
     * @param until момент истечения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setBlockedUntil(long until);

    /**
     * <b>Срок окончания блокировки.</b>
     *
     * @return срок окончания блокировки
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public long getBlockedUntil();

    /**
     * <b>Изменение интервала выдачи.</b>
     *
     * @param delayRequestable интервал выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setDelay(int delayRequestable);

    /**
     * <b>Интервал между выдачами.</b>
     *
     * @return интервал между выдачами
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public int getDelay();

    /**
     * <b>Обновление времени последней выдачи.</b>
     *
     * @param lastProduced момент последней выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setLastProduced(long lastProduced);

    /**
     * <b>Время последней выдачи.</b>
     *
     * @return время последней выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public long getLastProduced();

    /**
     * <b>Количество незавершённых выдач на указанный момент.</b>
     *
     * @param now момент наблюдения
     * @return количество незавершённых выдач на указанный момент
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public int getInProcess(long now);

    /**
     * <b>Количество завершённых адресов.</b>
     *
     * @return количество завершённых адресов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public int getCountCompleted();

    /**
     * <b>Количество активных адресов.</b>
     *
     * @return количество активных адресов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public int countActive();

    /**
     * <b>Изменение предела очереди.</b>
     *
     * @param crawlLimit ограничение задания
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setCrawlLimit(int crawlLimit);

    /**
     * <b>Проверка достижения предела очереди.</b>
     *
     * @return true, если достигнут установленный предел
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Boolean isLimitReached();
}
