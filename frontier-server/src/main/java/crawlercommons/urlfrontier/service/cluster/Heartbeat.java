// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import java.util.concurrent.TimeUnit;

/**
 * <b>Механизм периодического выполнения heartbeat-операций
 * в выделенном потоке.</b>
 *
 * <p>Управляет интервалами выполнения, повторными попытками
 * после исключений и кооперативной остановкой потока.
 * Конкретный способ публикации присутствия узла определяется
 * наследниками через {@link #sendHeartBeat()}.
 *
 * <p>Не реализует сетевой транспорт, обнаружение участников,
 * проверку их доступности и распределённый консенсус.
 * Запрос остановки не гарантирует немедленного завершения потока.
 *
 * @author GPT-6.2 Sol
 * @Reviewer Stephan Kolesnikov
 */
public class Heartbeat extends Thread {

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(Heartbeat.class);

    /** Минимальный интервал между началами попыток в наносекундах. */
    private final long intervalNanos;

    /** Признак запрошенной остановки потока. */
    private volatile boolean closed = false;

    /**
     * Абсолютное время начала последней попытки.
     * Не используется для расчёта интервалов.
     */
    java.time.Instant lastQuery = java.time.Instant.EPOCH;

    /** Безопасно публикуемая ссылка на получателя сведений о кластере. */
    protected volatile HeartbeatListener listener;

    /**
     * <b>Создаёт heartbeat с именем потока по умолчанию.</b>
     *
     * <p>Инициализирует интервал выполнения без запуска потока.
     *
     * @param delay интервал между попытками в секундах
     * @throws IllegalArgumentException если интервал неположительный
     */
    protected Heartbeat(int delay) {
        super("Heartbeat");
        if (delay <= 0)
            throw new IllegalArgumentException(
                "Heartbeat delay must be positive"
            );
        this.intervalNanos = TimeUnit.SECONDS.toNanos(delay);
    }

    /**
     * <b>Создаёт heartbeat с заданным именем потока.</b>
     *
     * <p>Позволяет идентифицировать экземпляр при диагностике
     * и наблюдении за потоками. Не запускает выполнение.
     *
     * @param name имя потока
     * @param delay интервал между попытками в секундах
     * @throws IllegalArgumentException если интервал неположительный
     */
    protected Heartbeat(
            String name,
            int delay
    ) {
        super(name);
        if (delay <= 0)
            throw new IllegalArgumentException(
                "Heartbeat delay must be positive"
            );
        this.intervalNanos = TimeUnit.SECONDS.toNanos(delay);
    }

    /**
     * <b>Запрашивает кооперативную остановку heartbeat.</b>
     *
     * <p>Устанавливает признак закрытия и прерывает поток.
     * Не ожидает завершения выполняемой операции.
     * Для подтверждения остановки необходимо использовать
     * {@link #join()} и {@link #isAlive()}.
     */
    public void close() {
        closed = true;
        interrupt();
    }

    /**
     * <b>Устанавливает получателя сведений о составе кластера.</b>
     *
     * <p>Обеспечивает межпоточную видимость ссылки.
     * Не гарантирует потокобезопасность самого получателя
     * и не управляет его внутренним состоянием.
     *
     * @param listener получатель сведений или {@code null}
     *                 для сброса ссылки
     */
    public void setListener(
            HeartbeatListener listener
    ) {
        this.listener = listener;
    }

    /**
     * <b>Выполняет периодические heartbeat-операции.</b>
     *
     * <p>Измеряет интервалы монотонными часами, обрабатывает
     * прерывание и повторяет попытки после {@link RuntimeException}.
     * Не гарантирует успешную доставку сигнала или завершение
     * блокирующей операции, игнорирующей прерывание.
     *
     * @throws IllegalStateException при вызове вне собственного потока
     */
    @Override public void run() {
        if (Thread.currentThread() != this)
            throw new IllegalStateException(
                    "Heartbeat must execute on its own started thread"
            );

        long lastAttempt = 0;
        boolean attempted = false;

        while (!closed && !isInterrupted()) {
            if (attempted) {
                long remaining = intervalNanos - (System.nanoTime() - lastAttempt);

                if (remaining > 0) {
                    try {
                        TimeUnit.NANOSECONDS.sleep(remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
            }

            lastAttempt = System.nanoTime();
            attempted = true;
            lastQuery = java.time.Instant.now();

            LOG.debug("Sending heartbeat");

            try {
                sendHeartBeat();
            } catch (RuntimeException failure) {
                LOG.warn(
                        "Heartbeat attempt failed; retrying at the configured interval",
                        failure
                );
            }
        }
    }

    /**
     * <b>Точка расширения для выполнения heartbeat-операции.</b>
     *
     * <p>Наследники определяют способ публикации присутствия
     * узла и взаимодействия с backend.
     * Базовая реализация не выполняет сетевых операций.
     */
    protected void sendHeartBeat() {}
}