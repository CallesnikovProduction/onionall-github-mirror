package dev.onionall.brawler.archive.internal;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.onionall.brawler.archive.internal.ArchiveSupport.identifier;

/**
 * <b>Ограниченное чтение метаданных версий HTML и текста.</b>
 *
 * <p>Сохраняет прежний порядок по точному времени записи и UUID. Курсор
 * указывает на существующую версию той же страницы; выдача между вызовами
 * остаётся живой, не замороженной. Не читает blobs и не меняет latest.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class RevisionHistory {

    /**
     * <b>Число версий по умолчанию и максимальный размер окна.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static final int DEFAULT_LIMIT = 100;

    /** <b>Гранулярность прежнего хронологического порядка (до наносекунд).</b> */
    private static final String RECORDED_TIME = "CAST(recorded_at AS TIMESTAMP(9) WITH TIME ZONE)";

    /** <b>Признак того, что разные страницы выдачи не закреплены за одним снимком каталога.</b> */
    private static final String VIEW = "LIVE_KEYSET";

    /**
     * <b>Разрешённые SQL-источники истории.</b>
     *
     * <p>Названия таблиц и столбцов не поступают из параметров CLI.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    enum Source {
        /** <b>HTML-страницы и снимки.</b> */
        HTML("pages", "snapshots", ""),
        /** <b>Текстовые документы с сохранённым форматом каждой версии.</b> */
        TEXT("archive_document_pages_v1", "archive_document_versions_v1", ",document_format");

        /** <b>Таблица владельцев версий.</b> */
        private final String pages;
        /** <b>Таблица метаданных версий.</b> */
        private final String revisions;
        /** <b>Дополнительный столбец, если его требует прежний контракт.</b> */
        private final String extraColumn;

        /**
         * <b>Привязывает формат к фиксированным таблицам.</b>
         *
         * @param pages таблица владельцев
         * @param revisions таблица версий
         * @param extraColumn дополнительные столбцы проекции или пустая строка
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        Source(String pages, String revisions, String extraColumn) {
            this.pages = pages;
            this.revisions = revisions;
            this.extraColumn = extraColumn;
        }
    }

    /**
     * <b>Страница истории и курсор на последнюю выданную строку, если есть продолжение.</b>
     *
     * @param rows метаданные от старых версий к новым
     * @param nextCursor UUID последней выданной версии либо null
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private record Window(List<Map<String, Object>> rows, String nextCursor) {}

    /** <b>У класса нет состояния и JDBC lifecycle.</b> */
    private RevisionHistory() {}

    /**
     * <b>Читает отдельное локальное окно истории HTML или текста.</b>
     *
     * <p>Курсор должен быть UUID уже сохранённой версии запрошенной страницы.
     * Полнота относится только к этому чтению; обычные writer-операции могут
     * изменить состав дальнейших страниц. Ошибочный курсор не сбрасывается.
     *
     * @param context владелец JDBC и catalog_guard
     * @param pageId UUID страницы либо документа
     * @param after UUID последней выданной версии либо null для начала
     * @param limit от 1 до 100 возвращаемых метаданных
     * @return history, limit, truncated, next_cursor, view и page_id
     * @throws IOException при неверном ID, курсоре, лимите или ошибке чтения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static Map<String, Object> list(ArchiveContext context, String pageId, String after, int limit)
            throws IOException {
        identifier(pageId);
        if (after != null) identifier(after);
        if (limit < 1 || limit > DEFAULT_LIMIT) {
            throw new IOException("Require history limit1.." + DEFAULT_LIMIT);
        }
        return context.consistentRead(() -> {
            var connection = context.connection();
            Source source = sourceOf(connection, pageId);
            Window window = window(connection, source, pageId, after, limit);
            var result = new LinkedHashMap<String, Object>();
            result.put("page_id", pageId);
            result.put("history", window.rows());
            result.put("limit", limit);
            result.put("truncated", window.nextCursor() != null);
            result.put("next_cursor", window.nextCursor());
            result.put("view", VIEW);
            return result;
        });
    }

    /**
     * <b>Обогащает существующую проекцию первыми 100 revision metadata.</b>
     *
     * <p>Выбранный snapshot и его содержимое уже определены вызывающим кодом
     * и не зависят от положения snapshot в этой истории.
     *
     * @param connection соединение во владении вызывающего контекста
     * @param source фиксированный формат каталога
     * @param pageId UUID владельца
     * @param result проекция выбранного snapshot
     * @throws SQLException при ошибке JDBC
     * @throws IOException при недоступном курсоре
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static void appendPreview(Connection connection, Source source, String pageId, Map<String, Object> result)
            throws SQLException, IOException {
        Window window = window(connection, source, pageId, null, DEFAULT_LIMIT);
        result.put("history", window.rows());
        result.put("history_limit", DEFAULT_LIMIT);
        result.put("history_truncated", window.nextCursor() != null);
        result.put("history_next_cursor", window.nextCursor());
        result.put("history_view", VIEW);
    }

    /**
     * <b>Определяет источник по реально существующему владельцу.</b>
     *
     * @param connection соединение во владении текущего каталога
     * @param pageId UUID владельца
     * @return формат проекции
     * @throws SQLException при ошибке JDBC
     * @throws IOException если страница неизвестна
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static Source sourceOf(Connection connection, String pageId) throws SQLException, IOException {
        for (Source source : Source.values()) {
            try (var query = connection.prepareStatement("SELECT 1 FROM " + source.pages + " WHERE id=?")) {
                query.setString(1, pageId);
                try (var row = query.executeQuery()) {
                    if (row.next()) return source;
                }
            }
        }
        throw new IOException("Unknown archived page");
    }

    /**
     * <b>Берёт точное время записи существующей версии этой страницы.</b>
     *
     * @param connection соединение во владении текущего каталога
     * @param source фиксированный формат проекции
     * @param pageId UUID владельца
     * @param after UUID версии для продолжения
     * @return исходная запись времени без потери точности
     * @throws SQLException при ошибке JDBC
     * @throws IOException если курсор не принадлежит странице
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static String cursorTime(Connection connection, Source source, String pageId, String after)
            throws SQLException, IOException {
        try (var query = connection.prepareStatement(
                "SELECT recorded_at FROM " + source.revisions + " WHERE page_id=? AND id=?")) {
            query.setString(1, pageId);
            query.setString(2, after);
            try (var row = query.executeQuery()) {
                if (row.next()) return row.getString(1);
            }
        }
        throw new IOException("History cursor does not belong to the requested page");
    }

    /**
     * <b>Читает только окно и одну контрольную строку по тому же ключу сортировки.</b>
     *
     * <p>Ограничивает объём проекции, не обещает ограниченный объём сканирования в H2.
     *
     * @param connection соединение во владении текущего каталога
     * @param source фиксированный формат проекции
     * @param pageId UUID владельца
     * @param after UUID версии для продолжения либо null
     * @param limit число возвращаемых метаданных
     * @return окно и курсор следующей выдачи
     * @throws SQLException при ошибке JDBC
     * @throws IOException при неверном владельце курсора
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static Window window(Connection connection, Source source, String pageId, String after, int limit)
            throws SQLException, IOException {
        String afterTime = after == null ? null : cursorTime(connection, source, pageId, after);
        String cursorFilter = after == null ? "" :
            " AND (" + RECORDED_TIME + ">CAST(? AS TIMESTAMP(9) WITH TIME ZONE) OR ("
                + RECORDED_TIME + "=CAST(? AS TIMESTAMP(9) WITH TIME ZONE) AND id>?))";
        String sql = "SELECT id,content_hash,recorded_at" + source.extraColumn + " FROM " + source.revisions
            + " WHERE page_id=?" + cursorFilter + " ORDER BY " + RECORDED_TIME + ",id LIMIT ?";
        var result = new ArrayList<Map<String, Object>>(limit);
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, pageId);
            int parameter = 2;
            if (after != null) {
                query.setString(parameter++, afterTime);
                query.setString(parameter++, afterTime);
                query.setString(parameter++, after);
            }
            query.setInt(parameter, limit + 1);
            try (var rows = query.executeQuery()) {
                while (result.size() < limit && rows.next()) result.add(metadata(rows, source));
                String cursor = result.size() == limit && rows.next()
                    ? (String) result.getLast().get("snapshot_id")
                    : null;
                return new Window(result, cursor);
            }
        }
    }

    /**
     * <b>Сохраняет поля прежнего ответа истории, не раскрывая тело версии.</b>
     *
     * @param row текущая строка выборки
     * @param source фиксированный формат проекции
     * @return прежние поля метаданных с версией формата для текста
     * @throws SQLException при ошибке чтения строки
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static Map<String, Object> metadata(ResultSet row, Source source) throws SQLException {
        var result = new LinkedHashMap<String, Object>();
        result.put("snapshot_id", row.getString("id"));
        result.put("content_hash", row.getString("content_hash"));
        if (source == Source.TEXT) result.put("document_format", row.getString("document_format"));
        result.put("recorded_at", row.getString("recorded_at"));
        return result;
    }
}
