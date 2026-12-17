package dev.onionall.brawler.crawl;

import dev.onionall.brawler.admission.runtime.WorkerConfiguration;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * <b>Построение конфигурации ограниченного Tor-обхода.</b>
 *
 * <p>Совместимый вход в {@link WorkerConfiguration}. Не запускает процессы и не обращается к Frontier.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class CrawlConfigurationFactory {

    /**
     * <b>Закрытый конструктор CrawlConfigurationFactory.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private CrawlConfigurationFactory() {
    }

    /**
     * <b>Формирует параметры worker из плана и runtime-карты.</b>
     *
     * <p>Сохраняет ограничения транспорта, admission и архива.
     *
     * @param plan утверждённый план
     * @param runtime параметры среды выполнения
     * @param archive каталог архива
     * @param tokenFile файл capability
     * @param work рабочий каталог задания
     * @param timeout таймаут HTTP в миллисекундах
     * @param retry интервал повтора в минутах
     * @return конфигурация StormCrawler
     * @throws IOException если runtime-параметры некорректны
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static Map<String, Object> build(
        Map<String, Object> plan,
        Map<String, Object> runtime,
        Path archive,
        Path tokenFile,
        Path work,
        int timeout,
        int retry
    ) throws IOException {
        return WorkerConfiguration.build(plan, runtime, archive, tokenFile, work, timeout, retry);
    }
}
