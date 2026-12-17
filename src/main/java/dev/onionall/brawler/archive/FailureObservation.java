package dev.onionall.brawler.archive;

/**
 * <b>Структурированное наблюдение ошибки.</b>
 *
 * <p>Не доказывает отдельную сетевую попытку или применение записи Frontier; nullable поля сохраняют неопределённость.
 *
 * @param phase этап обработки
 * @param source источник наблюдения об ошибке
 * @param httpStatus код ответа HTTP
 * @param retryable признак допустимости повтора
 * @param terminal признак терминального исхода
 * @param nextDueEpoch срок следующей выдачи
 * @param transport категория транспортного результата
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public record FailureObservation(
        Phase phase,
        Source source,
        Integer httpStatus,
        Boolean retryable,
        Boolean terminal,
        Long nextDueEpoch,
        Transport transport
) {

    /**
     * <b>Этап возникновения ошибки.</b>
     *
     * <p>Различает варианты в FailureObservation; выбор значения сам по себе не запускает обработку.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public enum Phase {
        /**
         * <b>Получение ответа.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        FETCH,
            /**
             * <b>Проверка правил доступа.</b>
             *
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            ROBOTS,
            /**
             * <b>Этап разбора.</b>
             *
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            PARSE,
            /**
             * <b>Этап архивирования.</b>
             *
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            ARCHIVE,
            /**
             * <b>Недостаточно подтверждённых данных.</b>
             *
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            UNKNOWN
    }

    /**
     * <b>Источник наблюдения.</b>
     *
     * <p>Различает варианты в FailureObservation; выбор значения сам по себе не запускает обработку.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public enum Source {
        /**
         * <b>Намерение передать статус Storm.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        STORM_STATUS_INTENT,
            /**
             * <b>Явная фиксация ошибки каталога.</b>
             *
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            CATALOG_FAILURE_CALL
    }

    /**
     * <b>Граница транспортной операции.</b>
     *
     * <p>Различает варианты в FailureObservation; выбор значения сам по себе не запускает обработку.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public enum Transport {
        /**
         * <b>Неуспешный ответ HTTP.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        HTTP_ERROR,
        /**
         * <b>Успешный ответ HTTP.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        HTTP_OK,
        /**
         * <b>Перенаправление.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        REDIRECT,
        /**
         * <b>Истечение времени запроса.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        REQUEST_TIMEOUT,
        /**
         * <b>Сбой прокси.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        SOCKS_FAILURE,
        /**
         * <b>Закрытый транспорт.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        PROTOCOL_CLOSED,
        /**
         * <b>Отказ по области разрешения.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        SCOPE_REJECTED,
        /**
         * <b>Недоступность указанной службы.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        ONION_UNREACHABLE,
        /**
         * <b>Недостаточно подтверждённых данных.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        UNKNOWN
    }

    /**
     * <b>Создание экземпляра FailureObservation.</b>
     *
     * @param phase этап обработки
     * @param source источник наблюдения об ошибке
     * @param httpStatus код ответа HTTP
     * @param retryable признак допустимости повтора
     * @param terminal признак терминального исхода
     * @param nextDueEpoch срок следующей выдачи
     * @param transport категория транспортного результата
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public FailureObservation {
        if (
                phase == null ||
                source == null ||
                transport == null ||
                httpStatus != null && (
                        httpStatus < 100 || httpStatus > 599
                ) ||
                nextDueEpoch != null && nextDueEpoch < 0 ||
                Boolean.TRUE.equals(terminal) && Boolean.TRUE.equals(retryable)
        ) {
            throw new IllegalArgumentException("Invalid structured failure observation");
        }
    }

    /**
     * <b>Создаёт наблюдение без подтверждённых деталей.</b>
     *
     * <p>Использует источник CATALOG_FAILURE_CALL и nullable признаки.
     *
     * @return неопределённое наблюдение
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static FailureObservation unknown() {
        return new FailureObservation(
                Phase.UNKNOWN,
                Source.CATALOG_FAILURE_CALL,
                null,
                null,
                null,
                null,
                Transport.UNKNOWN
        );
    }
}
