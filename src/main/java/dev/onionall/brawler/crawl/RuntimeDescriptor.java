package dev.onionall.brawler.crawl;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * <b>Загрузка и валидация конфигурации среды выполнения crawler.</b>
 *
 * <p>Совместимый вход в {@link dev.onionall.brawler.admission.runtime.RuntimeDescriptor}.
 * Предоставляет методы для чтения JSON-дескриптора
 * и извлечения строковых и числовых параметров с проверкой
 * их типов, допустимых значений и ограничений.
 * Проверяет значения конфигурации; не открывает соединение с Frontier.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class RuntimeDescriptor {

    /**
     * <b>Загрузка конфигурации среды выполнения из JSON-файла.</b>
     *
     * <p>Проверяет, что указанный путь ведёт к обычному файлу
     * размером не более 32 КиБ, без перехода по символическим ссылкам
     * при проверке. Затем считывает JSON и десериализует его
     * в карту параметров {@code Map<String, Object>}.
     *
     * @param file путь к JSON-файлу конфигурации
     * @return карта параметров среды выполнения
     * @throws IOException при ошибке доступа, превышении размера
     *                     или некорректном формате JSON
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static Map<String, Object> descriptor(Path file) throws IOException {
        return dev.onionall.brawler.admission.runtime.RuntimeDescriptor.descriptor(file);
    }

    /**
     * <b>Извлечение и проверка строкового параметра конфигурации.</b>
     *
     * <p>Получает значение по указанному ключу и проверяет,
     * что оно является непустой строкой длиной не более 4096.
     *
     * @param value карта параметров конфигурации
     * @param key ключ запрашиваемого параметра
     * @return проверенное строковое значение
     * @throws IOException если параметр отсутствует или некорректен
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static String text(Map<String, Object> value, String key) throws IOException {
        return dev.onionall.brawler.admission.runtime.RuntimeDescriptor.text(value, key);
    }

    /**
     * <b>Извлечение и проверка целочисленного параметра конфигурации.</b>
     *
     * <p>Получает числовое значение по ключу либо использует
     * значение по умолчанию. Проверяет целочисленность
     * и принадлежность диапазону от 1 до указанного максимума.
     *
     * @param value карта параметров конфигурации
     * @param key ключ запрашиваемого параметра
     * @param fallback значение при отсутствии параметра
     * @param max максимально допустимое значение
     * @return проверенное целочисленное значение
     * @throws IOException если значение некорректно или вне диапазона
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static int number(Map<String, Object> value, String key, int fallback, int max) throws IOException {
        return dev.onionall.brawler.admission.runtime.RuntimeDescriptor.number(value, key, fallback, max);
    }
}
