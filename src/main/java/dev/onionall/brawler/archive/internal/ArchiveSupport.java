package dev.onionall.brawler.archive.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.tor.TorPolicy;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/**
 * <b>Общие проверки контрактов архива.</b>
 *
 * <p>Не владеет JDBC или файлами; операции не меняют persistence.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
final class ArchiveSupport {

    /**
     * <b>Specification keys, которые observation не может переопределять в job projection.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static final Set<String> PLAN_AUTHORITY_FIELDS = Set.of(
            "plan_id", "job_id", "seeds", "origin", "scope",
            "depth", "max_pages", "provider", "approved", "created_at"
    );

    /**
     * <b>Общий mapper после создания не перенастраивается; materialized maps принадлежат callers.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static final ObjectMapper ARCHIVE_STORE_JSON_SERIALIZER = new ObjectMapper();

    /**
     * <b>Закрытый конструктор ArchiveSupport.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private ArchiveSupport() {}

    /**
     * <b>Проверяет путь и родителей на symlink.</b>
     *
     * <p>Проверка не удаляет файлы и не исправляет структуру архива.
     *
     * @param path проверяемый путь
     * @throws IOException при ошибке операции или нарушении контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static void noSymlinks(Path path) throws IOException {
        for (
                Path current = path;
                current != null;
                current = current.getParent()
        ) {
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Archive paths must not contain symbolic links");
            }
        }
    }

    /**
     * <b>Оборачивает ошибку без включения SQL/HTML в собственное diagnostic message.</b>
     *
     * @param e исходная ошибка; сохраняется как cause
     * @return IOException, не меняющая persistence outcome
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static IOException failure(Exception e) {
        return new IOException("Archive operation failed: " + e.getClass().getSimpleName(), e);
    }

    /**
     * <b>Проверяет существующий UUID-контракт идентификаторов.</b>
     *
     * @param id UUID lowercase
     * @throws IOException при неверном формате
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static void identifier(String id) throws IOException {
        if (
                id == null ||
                !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        ) {
            throw new IOException("Invalid archive identifier");
        }
    }

    /**
     * <b>Проверяет границу bounded serializableRead API.</b>
     *
     * @param value запрошенный limit
     * @throws IOException при выходе за диапазон
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static void bound(int value) throws IOException {
        if (value < 1 || value > 100) {
            throw new IOException("Require result limit1..100");
        }
    }

    /**
     * <b>Проверяет non-null строку, длину и отсутствие NUL.</b>
     *
     * @param value строка
     * @param max максимальная длина UTF-16
     * @param field имя поля для диагностики без содержимого
     * @return проверенная строка
     * @throws IOException при нарушении bound
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static String bounded(
            String value,
            int max,
            String field
    ) throws IOException {
        if (
                value == null ||
                value.length() > max ||
                value.chars().anyMatch(c -> c == 0)
        ) {
            throw new IOException("Invalid " + field);
        }
        return value;
    }

    /**
     * <b>Создаёт локальный URL validator в ONLY mode без сетевого обращения.</b>
     *
     * @param host разрешённый onion v3 hostname
     * @return scope policy
     * @throws IOException при неверном onion hostname
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static TorPolicy policy(String host) throws IOException {
        if (!TorPolicy.validOnion(host)) {
            throw new IOException("Require valid onion v3 hostname");
        }
        return new TorPolicy(
                Map.of(
                        "tor.mode", "ONLY",
                        "tor.socks.host", "127.0.0.1",
                        "tor.socks.port", 9050,
                        "tor.allowed.hosts", List.of(host)
                )
        );
    }

    /**
     * <b>Нормализует onion URL в границах origin.</b>
     *
     * <p>Использует TorPolicy и ограничение длины; не выполняет сетевой запрос.
     *
     * @param url URL страницы
     * @param origin разрешённый origin либо null
     * @return нормализованный URL
     * @throws IOException при ошибке операции или нарушении контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static String normalize(
            String url,
            String origin
    ) throws IOException {
        bounded(url, 2048, "URL");
        String host;
        try {
            host = URI.create(origin == null ? url : origin).getHost();
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid URL", e);
        }
        String result = policy(host == null ? "" : host).normalize(url);
        if (origin != null && !origin.equals(origin(result))) {
            throw new IOException("Origin is outside approved same-host scope");
        }
        URI canonical = URI.create(result);
        if (canonical.getPort() != -1) {
            result = origin(result) +
                    canonical.getRawPath() +
                    (
                            canonical.getRawQuery() == null
                                    ? ""
                                    : "?" + canonical.getRawQuery()
                    );
        }
        return result;
    }

    /**
     * <b>Выделяет scheme/host из уже проверенного canonical URL.</b>
     *
     * @param url нормализованный URL
     * @return same-origin boundary без path/query
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static String origin(String url) {
        URI u = URI.create(url);
        return u.getScheme() + "://" + u.getHost();
    }

    /**
     * <b>Читает scalar count в существующем ownership context без commit.</b>
     *
     * @param db заимствованное соединение под monitor
     * @param sql доверенный SQL с одним placeholder
     * @param id значение placeholder
     * @return число строк
     * @throws SQLException при ошибке JDBC
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static long count(Connection db, String sql, String id) throws SQLException {
        try (PreparedStatement query = db.prepareStatement(sql)) {
            query.setString(1, id);
            try (ResultSet rs = query.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }


    /**
     * <b>Считает distinct URLs HTML и text под guard; один URL не расходует бюджет дважды.</b>
     *
     * @param db borrowed connection
     * @param jobId план
     * @return число архивных URLs
     * @throws SQLException при ошибке JDBC
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    static long archivedUrlCount(Connection db, String jobId) throws SQLException {
        try (var query = db.prepareStatement("SELECT COUNT(*) FROM (SELECT canonical_url FROM pages WHERE job_id=? UNION SELECT canonical_url FROM archive_document_pages_v1 WHERE job_id=?)")) {
            query.setString(1, jobId);
            query.setString(2, jobId);
            try (var rows = query.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }
}
