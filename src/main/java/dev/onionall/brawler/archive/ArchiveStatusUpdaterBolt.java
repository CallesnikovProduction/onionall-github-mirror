package dev.onionall.brawler.archive;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import org.apache.storm.task.OutputCollector;
import org.apache.storm.task.TopologyContext;
import org.apache.storm.tuple.Tuple;
import org.apache.stormcrawler.Metadata;
import org.apache.stormcrawler.persistence.Status;
import org.apache.stormcrawler.urlfrontier.StatusUpdaterBolt;
import org.jspecify.annotations.NonNull;

/**
 * <b>Наблюдение scheduler intent перед записью статуса Frontier.</b>
 *
 * <p>Политику nextFetch и maxFetchErrors задаёт superclass. Ошибка каталога распространяется до штатной записи и ACK.
 * Фиксирует локальное наблюдение; не принимает решения о квоте.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class ArchiveStatusUpdaterBolt extends StatusUpdaterBolt {

    /**
     * <b>Путь к архиву.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private Path root;

    /**
     * <b>Задание.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private String job;

    /**
     * <b>Настраивает архивное наблюдение перед upstream updater.</b>
     *
     * <p>Проверяет root/job до подготовки superclass.
     *
     * @param conf конфигурация компонента
     * @param context контекст Storm
     * @param collector collector компонента
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void prepare(
            Map<String, Object> conf,
            TopologyContext context,
            OutputCollector collector
    ) {
        root = ArchiveParseFilter.requiredRoot(conf);
        job = ArchiveParseFilter.requiredJob(conf);
        super.prepare(conf, context, collector);
    }

    /**
     * <b>Сохраняет структурированное наблюдение scheduler intent.</b>
     *
     * <p>Учитывает потенциально устаревшие HTTP metadata и не сохраняет произвольный текст exception.
     *
     * @param root каталог архива
     * @param job идентификатор задания
     * @param url URL страницы
     * @param status статус либо карта статуса
     * @param metadata метаданные crawler
     * @param nextFetch рассчитанная superclass дата следующей попытки
     * @throws IOException при ошибке операции или нарушении контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static void recordOutcome(
        Path root,
        String job,
        String url,
        Status status,
        Metadata metadata,
        Optional<Date> nextFetch
    ) throws IOException {
        recordOutcome(root, job, url, status, metadata, nextFetch, false);
    }

    /**
     * <b>Сохраняет наблюдение, не подменяя статус scheduler.</b>
     * @param root корень архива
     * @param job идентификатор задания
     * @param url адрес документа
     * @param status статус scheduler
     * @param metadata локальная проекция события
     * @param nextFetch известная дата следующей попытки
     * @param archiveCancelled подтверждённая отмена в parser callback
     * @throws IOException при отказе каталога
     */
    static void recordOutcome(Path root, String job, String url, Status status, Metadata metadata,
                              Optional<Date> nextFetch, boolean archiveCancelled) throws IOException {
        if (status != Status.FETCH_ERROR && status != Status.ERROR && status != Status.REDIRECTION) {
            return;
        }
        String cause = metadata.getFirstValue("error.cause");
        String category =
                status == Status.ERROR && archiveCancelled
                    ? "ARCHIVE_CANCELLED"
                    : status == Status.REDIRECTION
                        ? "REDIRECTION"
                        : "robots.txt".equals(cause)
                            ? "ROBOTS_DENIED"
                            : status == Status.ERROR &&
                                "maxFetchErrors".equals(cause)
                                    ? "TERMINAL_MAX_FETCH_ERRORS"
                                    : status == Status.ERROR && nextFetch.isEmpty()
                                        ? "TERMINAL_ERROR"
                                        : status.name();

        Integer http = null;
        String code = metadata.getFirstValue("fetch.statusCode");
        String exception = metadata.getFirstValue("fetch.exception");
        boolean robots = category.equals("ROBOTS_DENIED");
        // Installed SimpleFetcherBolt clears fetch.exception, but can retain the
        // previous HTTP/protocol fields when a new request fails before response.
        if (exception == null && !robots && code != null && code.matches("[1-5][0-9]{2}")) {
            http = Integer.valueOf(code);
        }
        FailureObservation.Transport transport = FailureObservation.Transport.UNKNOWN;
        String candidate = robots ? null : exception != null ? exception :
            metadata.getFirstValue("protocol.tor.category");
        if (candidate != null) {
            try {
                transport = FailureObservation.Transport.valueOf(candidate);
            } catch (IllegalArgumentException ignored) {
                /* Never persist raw exception text. */
            }
        }
        if ("Socket timeout fetching".equals(exception)) {
            transport = FailureObservation.Transport.REQUEST_TIMEOUT;
        }
        String source = metadata.getFirstValue("error.source");
        FailureObservation.Phase phase = category.equals("ROBOTS_DENIED") ? FailureObservation.Phase.ROBOTS :
            status == Status.FETCH_ERROR || category.equals("TERMINAL_MAX_FETCH_ERRORS") ||
            status == Status.REDIRECTION ? FailureObservation.Phase.FETCH : "parser".equals(source) ||
            "parsing".equals(source) ? FailureObservation.Phase.PARSE : "archive".equals(source) ?
            FailureObservation.Phase.ARCHIVE : FailureObservation.Phase.UNKNOWN;
        boolean scheduledFailure = status == Status.FETCH_ERROR || status == Status.ERROR;
        var observation = new FailureObservation(phase, FailureObservation.Source.STORM_STATUS_INTENT, http,
            scheduledFailure ? nextFetch.isPresent() : null, scheduledFailure ?
                nextFetch.isEmpty() : null, nextFetch.map(date -> date.getTime() / 1000).orElse(null),
            transport);
        try (var store = new ArchiveStore(root)) {
            store.recordFailure(job, url, category, observation);
        }
    }

    /**
     * <b>Сохраняет наблюдение перед обычным PutURLs.</b>
     *
     * <p>IOException каталога становится UncheckedIOException до вызова superclass.
     *
     * @param url URL страницы
     * @param status статус либо карта статуса
     * @param metadata метаданные crawler
     * @param nextFetch рассчитанная superclass дата следующей попытки
     * @param tuple исходный tuple
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Override
    public void store(
            @NonNull String url,
            @NonNull Status status,
            @NonNull Metadata metadata,
            @NonNull Optional<Date> nextFetch,
            @NonNull Tuple tuple
    ) {
        try {
            recordOutcome(root, job, url, status, metadata, nextFetch);
        } catch (IOException e) {
            throw new UncheckedIOException("Archive outcome commit failed", e);
        }
        super.store(url, status, metadata, nextFetch, tuple);
    }
}
