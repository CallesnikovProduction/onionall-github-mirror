package dev.onionall.brawler.admission;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import static dev.onionall.brawler.admission.AdmissionClient.fromRuntime;

/**
 * <b>Допуск начальных URL через авторитетную сессию Frontier.</b>
 *
 * <p>Архив не участвует в резервировании; анонимных повторов нет.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
final class CrawlAdmissionService {

    /**
     * <b>Исход попытки согласования.</b>
     *
     * <p>Различает варианты в CrawlAdmissionService; выбор значения сам по себе не запускает обработку.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    enum FailureOutcome {
        /**
         * <b>Явный отказ.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        REJECTED,
        /**
         * <b>Недостаточно подтверждённых данных.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        UNKNOWN,
        /**
         * <b>Конфликт с сохранённым состоянием.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        CONFLICT,
        /**
         * <b>Нарушение формата ответа.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        PROTOCOL_VIOLATION }

    /**
     * <b>Отказ в согласовании плана.</b>
     *
     * <p>Описывает отказ в CrawlAdmissionService; решение о повторе остаётся за вызывающим кодом.
     * Не инициирует повтор операции автоматически.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static final class AdmissionFailure extends IOException {
        /**
         * <b>Результат операции.</b>
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private final FailureOutcome outcome;

        /**
         * <b>Создание экземпляра AdmissionFailure.</b>
         *
         * @param outcome результат операции
         * @param cause причина сбоя
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        AdmissionFailure(FailureOutcome outcome, IOException cause) {
            super("Admission " + outcome + "; worker launch blocked", cause);
            this.outcome = outcome;
        }

        /**
         * <b>Полученный результат допуска.</b>
         *
         * @return классифицированный исход операции
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        FailureOutcome outcome() { return outcome; }
    }

    /**
     * <b>Закрытый конструктор CrawlAdmissionService.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private CrawlAdmissionService() {
    }

    /**
     * <b>Открывает сессию и проверяет readback каждого seed.</b>
     *
     * <p>Вызывается после проверки явного approval; спецификация сверяется дважды.
     *
     * @param id идентификатор плана и сессии
     * @param plan утверждённый план
     * @param runtime параметры подключения
     * @param capability проверенный capability-токен
     * @return подтверждённая сессия
     * @throws IOException при отказе admission или несовпадении readback
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static Map<String, Object> admit(
        String id,
        Map<String, Object> plan,
        Map<String, Object> runtime,
        String capability
    ) throws IOException {
        validatePlanIdentity(id, plan);
        try (var rpc = fromRuntime(runtime, capability)) {
            return admit(id, plan, rpc);
        }
    }

    /**
     * <b>Согласование плана с использованием файла полномочий.</b>
     *
     * @param id идентификатор
     * @param plan план задания
     * @param runtime описание среды запуска
     * @param capabilityFile файл полномочий
     * @return сверенные с планом сведения о допуске
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static Map<String, Object> admitWithCapabilityFile(String id, Map<String, Object> plan,
        Map<String, Object> runtime, Path capabilityFile) throws IOException {
        validatePlanIdentity(id, plan);
        try (var rpc = AdmissionClient.fromRuntimeWithCapabilityFile(runtime, capabilityFile)) {
            return admit(id, plan, rpc);
        }
    }

    /**
     * <b>Проверка соответствия плана идентификатору задания.</b>
     *
     * @param id идентификатор
     * @param plan план задания
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static void validatePlanIdentity(String id, Map<String, Object> plan) throws IOException {
        if (plan == null || !Boolean.TRUE.equals(plan.get("approved"))) {
            throw new IOException("Explicit plan approval is required before admission");
        }
        if (id == null || !id.equals(plan.get("plan_id"))) {
            throw new IOException("Admission plan identity mismatch");
        }
    }

    /**
     * <b>Согласование плана с реестром допуска.</b>
     *
     * @param id идентификатор
     * @param plan план задания
     * @param rpc граница вызова Frontier
     * @return результат согласования с реестром
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static Map<String, Object> admit(String id, Map<String, Object> plan, AdmissionClient rpc)
        throws IOException {
        var open = new LinkedHashMap<String, Object>();
        open.put("action", "open");
        open.put("session_id", id);
        open.put("origin", plan.get("origin"));
        open.put("seeds", plan.get("seeds"));
        open.put("max_pages", plan.get("max_pages"));
        open.put("max_depth", plan.get("depth"));

        open.put("approved", true);

        var opened = mutate(rpc, open, Map.of("action", "session", "session_id", id), "SESSION_OPEN");
        if (opened == null || !"SESSION_OPEN".equals(opened.get("outcome"))) {
            throw refused(opened, Set.of("APPROVAL_REQUIRED", "SESSION_CONFLICT", "CRAWL_CONFLICT", "ADMISSION_READ_ONLY"));
        }
        verifySession(opened, plan);

        // Частичный commit сохраняется в Frontier; повтор той же сессии
        // возвращает прежние reservations и продолжает admission без rollback.
        for (Object seed : (List<?>) plan.get("seeds")) {
            var reservation = mutate(rpc,
                    Map.of(
                            "action", "reserve",
                            "session_id", id,
                            "url", seed,
                            "source_url", "",
                            "depth", 0
                    ),
                    Map.of("action", "reservation", "session_id", id, "url", seed), "RESERVED"
            );
            if (reservation == null || (!"RESERVED".equals(reservation.get("outcome")) &&
                !"ALREADY_RESERVED".equals(reservation.get("outcome")))) {
                throw refused(reservation, Set.of("SCOPE_REJECTED", "SEED_REJECTED", "SOURCE_REJECTED",
                    "DEPTH_REJECTED", "SESSION_SEALED", "LIMIT_REJECTED", "METADATA_ONLY", "ADMISSION_READ_ONLY",
                    "SESSION_NOT_FOUND"));
            }
            var verified = read(rpc,
                    Map.of(
                            "action", "reservation",
                            "session_id", id,
                            "url", seed
                    )
            );

            if (
                    verified == null ||
                    !"RESERVED".equals(verified.get("outcome")) ||
                    !id.equals(verified.get("session_id")) ||
                    !Objects.equals(seed, verified.get("url")) ||
                    !Integer.valueOf(0).equals(verified.get("depth")) ||
                    !"".equals(verified.get("source_url")) ||
                    !Boolean.TRUE.equals(verified.get("enqueued")) ||
                    !(verified.get("reservation_id") instanceof String reservationId) ||
                    reservationId.isBlank() ||
                    !Objects.equals(
                            reservation.get("reservation_id"),
                            verified.get("reservation_id")
                    )
            ) {
                throw new AdmissionFailure(FailureOutcome.PROTOCOL_VIOLATION, null);
            }
        }
        Map<String, Object> session = read(rpc,
                Map.of(
                        "action", "session",
                        "session_id", id
                )
        );
        if (session == null || !"SESSION_OPEN".equals(session.get("outcome"))) {
            throw new AdmissionFailure(FailureOutcome.PROTOCOL_VIOLATION, null);
        }
        verifySession(session, plan);
        return session;
    }

    /**
     * <b>Сверка параметров сессии с утверждённым планом.</b>
     *
     * @param session сессия допуска
     * @param plan план задания
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static void verifySession(Map<String, Object> session, Map<String, Object> plan) throws IOException {
        try {
            FrontierReadback.verifySession(session, plan);
        } catch (FrontierReadback.SessionConflict conflict) {
            throw new AdmissionFailure(FailureOutcome.CONFLICT, conflict);
        } catch (IOException mismatch) {
            throw new AdmissionFailure(FailureOutcome.PROTOCOL_VIOLATION, mismatch);
        }
    }

    /**
     * <b>Классификация отказа сервера.</b>
     *
     * @param reply ответ
     * @param rejections зафиксированные отказы
     * @return исключение с классификацией отказа
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static AdmissionFailure refused(Map<String, Object> reply, Set<String> rejections) {
        Object outcome = reply == null ? null : reply.get("outcome");
        FailureOutcome failure = Set.of("SESSION_CONFLICT", "CRAWL_CONFLICT").contains(outcome == null ? "" : outcome)
            ? FailureOutcome.CONFLICT : rejections.contains(outcome == null ? "" : outcome)
            ? FailureOutcome.REJECTED : FailureOutcome.PROTOCOL_VIOLATION;
        return new AdmissionFailure(failure, null);
    }

    /**
     * <b>Чтение с проверкой входных данных.</b>
     *
     * @param rpc граница вызова Frontier
     * @param command операция реестра
     * @return данные, полученные из указанного источника
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static Map<String, Object> read(AdmissionClient rpc, Map<String, Object> command) throws IOException {
        try {
            return rpc.command(command);
        } catch (AdmissionClient.RpcFailure failure) {
            throw new AdmissionFailure(failure.kind() == AdmissionClient.FailureKind.TRANSPORT
                ? FailureOutcome.UNKNOWN : FailureOutcome.PROTOCOL_VIOLATION, failure);
        }
    }

    /**
     * <b>Resolve only by a positive authoritative read. A negative read never retries a mutation.</b>
     *
     * @param rpc граница вызова Frontier
     * @param command операция реестра
     * @param readback подтверждённые сведения сервера
     * @param committedOutcome подтверждённый результат записи
     * @return полученный или подтверждённый чтением результат изменения
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static Map<String, Object> mutate(AdmissionClient rpc, Map<String, Object> command,
        Map<String, Object> readback, String committedOutcome) throws IOException {
        try {
            return rpc.command(command);
        } catch (AdmissionClient.RpcFailure original) {
            if (original.kind() != AdmissionClient.FailureKind.TRANSPORT) {
                throw new AdmissionFailure(FailureOutcome.PROTOCOL_VIOLATION, original);
            }
            Map<String, Object> observed;
            try {
                observed = rpc.command(readback);
            } catch (IOException unavailable) {
                var unresolved = new AdmissionFailure(FailureOutcome.UNKNOWN, original);
                unresolved.addSuppressed(unavailable);
                throw unresolved;
            }
            if (committedOutcome.equals(observed.get("outcome"))) {
                return observed;
            }
            if (Set.of("SESSION_NOT_FOUND", "RESERVATION_NOT_FOUND").contains(observed.get("outcome"))) {
                throw new AdmissionFailure(FailureOutcome.UNKNOWN, original);
            }
            throw new AdmissionFailure(FailureOutcome.PROTOCOL_VIOLATION, original);
        }
    }
}
