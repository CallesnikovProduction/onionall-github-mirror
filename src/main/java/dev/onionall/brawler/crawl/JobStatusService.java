package dev.onionall.brawler.crawl;

import dev.onionall.brawler.admission.CrawlExecution;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * <b>Получение и сохранение состояния crawl-заданий.</b>
 *
 * <p>Совместимый вход в {@link CrawlExecution#status}.
 * Объединяет архивные данные, наблюдения локального worker
 * и подтверждённые сведения Frontier. Проверяет согласованность
 * admission-состояния, формирует итоговый статус и сохраняет
 * результаты наблюдений в архиве.
 * Делегирует сверку наблюдений; не дублирует алгоритм оценки.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class JobStatusService {

    /**
     * <b>Получение актуального состояния crawl-задания.</b>
     *
     * <p>Загружает данные задания из архива, собирает наблюдения
     * worker и Frontier, формирует итоговый статус и сохраняет
     * результаты проверки вместе с историей переходов.
     *
     * @param archive путь к архиву заданий
     * @param id идентификатор crawl-задания
     * @param runtimeFile путь к runtime-конфигурации или {@code null}
     * @param tokenFile путь к файлу admission capability-токена
     * @return карта задания с актуальным статусом и наблюдениями
     * @throws IOException при ошибках доступа, конфигурации или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static Map<String, Object> reconcileStatus(
        Path archive,
        String id,
        Path runtimeFile,
        Path tokenFile
    ) throws IOException {
        return CrawlExecution.status(archive, id, runtimeFile, tokenFile);
    }

    /**
     * <b>Закрытый конструктор JobStatusService.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private JobStatusService() {
    }
}
