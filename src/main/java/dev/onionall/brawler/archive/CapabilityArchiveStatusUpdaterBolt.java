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
import org.apache.stormcrawler.urlfrontier.CapabilityStatusUpdaterBolt;
import org.jspecify.annotations.NonNull;

/**
 * <b>Архивный status updater для защищённого Frontier.</b>
 *
 * <p>Проверяет версию до capability-aware PutURLs; stock-вариант остаётся отдельным fixture-компонентом.
 * Сверяет версию и сохранённые байты; не гарантирует однократную доставку.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class CapabilityArchiveStatusUpdaterBolt extends CapabilityStatusUpdaterBolt {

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
     * <b>Настраивает архив перед capability-aware updater.</b>
     *
     * <p>Сохраняет существующий порядок проверки root/job и superclass.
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
     * <b>Сохраняет наблюдение перед защищённым PutURLs.</b>
     *
     * <p>Ошибка каталога распространяется до сетевой записи.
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
        if (status == Status.FETCHED) {
            verifyFetched(url, tuple);
        } else {
            try {
                Metadata observation = observationMetadata(status, metadata, tuple);
                boolean cancelled = observation != metadata && "status".equals(tuple.getSourceStreamId())
                    && tuple.getValueByField("metadata") instanceof Metadata original
                    && ArchiveReceipt.isCancellation(original);
                ArchiveStatusUpdaterBolt.recordOutcome(root, job, url, status, observation, nextFetch, cancelled);
            } catch (IOException e) {
                throw new UncheckedIOException("Archive outcome commit failed", e);
            }
        }
        super.store(url, status, metadata, nextFetch, tuple);
    }

    /**
     * <b>Допускает FETCHED только от index после повторной проверки immutable снимка.</b>
     *
     * <p>AbstractStatusUpdaterBolt передаёт отдельно исходный tuple и проекцию
     * metadata.persist. Локальная ссылка не должна попадать в PutURLs. Исключение
     * останавливает отправку до захвата permit; upstream вызывает collector.fail.
     *
     * @param url адрес из статуса
     * @param tuple исходное сообщение index
     * @throws IllegalStateException если происхождение или версия не подтверждены
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private void verifyFetched(String url, Tuple tuple) {
        try {
            if (!"index".equals(tuple.getSourceComponent()) || !"status".equals(tuple.getSourceStreamId())
                    || !(tuple.getValueByField("metadata") instanceof Metadata original)) {
                throw new IllegalArgumentException();
            }
            ArchiveReceipt receipt = ArchiveReceipt.read(original);
            try (var store = new ArchiveStore(root)) {
                store.verifyReceipt(job, url, receipt);
            }
        } catch (IOException | RuntimeException e) {
            // Upstream журналирует исключение. Не включаем пути, URL или исходные поля.
            throw new IllegalStateException("Unverified archive receipt for FETCHED");
        }
    }

    /**
     * <b>Уточняет фазу только для локальной записи ошибки архивного callback.</b>
     *
     * <p>JSoupParser маркирует все ошибки фильтров как content filtering.
     * Не анализирует error.message и не меняет передаваемый в Frontier статус.
     *
     * @param status результат scheduler
     * @param metadata отфильтрованные поля для Frontier
     * @param tuple исходное сообщение обработчика
     * @return метаданные для наблюдения в каталоге
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static Metadata observationMetadata(Status status, Metadata metadata, Tuple tuple) {
        if (status == Status.ERROR && "content filtering".equals(metadata.getFirstValue("error.source"))
                && "parse".equals(tuple.getSourceComponent())
                && tuple.getValueByField("metadata") instanceof Metadata original
                && ArchiveReceipt.isFailure(original)) {
            var observation = new Metadata();
            observation.putAll(metadata);
            observation.setValue("error.source", "archive");
            return observation;
        }
        return metadata;
    }
}
