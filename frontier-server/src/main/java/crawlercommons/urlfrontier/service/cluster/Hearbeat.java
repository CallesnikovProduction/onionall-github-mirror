// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import java.time.Instant;
import org.slf4j.LoggerFactory;

/**
 * <b>Периодическая проверка соседних узлов.</b>
 *
 * <p>Started by Frontiers instances to send a heartbeat to a backend and as a result to be able to
 * list all the Frontier instances being part of the cluster.
 * Уведомляет слушателя о доступности; не подтверждает состояние очередей.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class Hearbeat extends Thread {

    /**
     * <b>Журнал компонента.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(Hearbeat.class);

    /**
     * <b>Интервал в секундах.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final int delaySec;

    /**
     * <b>Признак закрытия.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private boolean closed = false;

    /**
     * <b>Время последней проверки.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    Instant lastQuery = Instant.EPOCH;

    /**
     * <b>Получатель событий.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    protected HeartbeatListener listener;

    /**
     * <b>Создание экземпляра Hearbeat.</b>
     *
     * @param delay интервал выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    protected Hearbeat(int delay) {
        super("Hearbeat");
        this.delaySec = delay;
    }

    /**
     * <b>Создание экземпляра Hearbeat.</b>
     *
     * @param name имя
     * @param delay интервал выдачи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    protected Hearbeat(String name, int delay) {
        super(name);
        this.delaySec = delay;
    }

    /**
     * <b>Освобождение принадлежащих экземпляру ресурсов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void close() {
        closed = true;
    }

    /**
     * <b>Установка получателя уведомлений.</b>
     *
     * @param listener получатель событий
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void setListener(HeartbeatListener listener) {
        this.listener = listener;
    }

    /**
     * <b>Выполнение цикла проверки узлов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void run() {

        while (!closed) {

            // implement delay between requests
            long msecTowait =
                    delaySec * 1000 - (Instant.now().toEpochMilli() - lastQuery.toEpochMilli());
            if (msecTowait > 0) {
                try {
                    Thread.sleep(msecTowait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                continue;
            }

            lastQuery = Instant.now();

            LOG.debug("Sending heartbeat");

            sendHeartBeat();
        }
    }

    /**
     * <b>Отправка уведомления о доступности узла.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    protected void sendHeartBeat() {}
}
