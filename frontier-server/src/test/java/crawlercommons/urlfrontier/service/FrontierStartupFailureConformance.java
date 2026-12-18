// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service;

import com.google.gson.JsonObject;
import crawlercommons.urlfrontier.service.rocksdb.RocksDBService;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * <b>Проверяет освобождение временной RocksDB после отказа bind.</b>
 *
 * <p>Вызывает реальный URLFrontierServer.start; порт занят loopback-сокетом,
 * соединения и обработка URL не нужны. Подтверждение освобождения — успешное
 * открытие той же базы внутри процесса до вызова stop и чтение Admission.</p>
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class FrontierStartupFailureConformance {
    private FrontierStartupFailureConformance() {}

    public static void main(String[] args) throws Exception {
        String token = System.getenv("ONIONALL_ADMISSION_TOKEN");
        if (token == null || token.length() < 32 || token.length() > 256) {
            throw new IllegalStateException("Fixture requires a disposable 32..256-character admission token");
        }
        Path root = args.length == 0
                ? Files.createTempDirectory("onionall-startup-")
                : Files.createTempDirectory(Path.of(args[0]), "onionall-startup-");
        Path db = root.resolve("db");
        URLFrontierServer frontier = new URLFrontierServer();

        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(false);
            occupied.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1);
            frontier.host = "localhost";
            frontier.port = occupied.getLocalPort();
            frontier.positional = List.of("rocksdb.path=" + db.toAbsolutePath());
            frontier.prometheus_server = 0;

            FutureTask<Exception> startup = new FutureTask<>(() -> {
                try {
                    frontier.start();
                    throw new AssertionError("start unexpectedly returned without a bind failure");
                } catch (Exception failure) {
                    return failure;
                }
            });
            Thread thread = new Thread(startup, "frontier-startup-bind-fixture");
            thread.setDaemon(true);
            thread.start();

            try {
                Exception failure = startup.get(12, TimeUnit.SECONDS);
                if (!bindFailure(failure)) {
                    throw new AssertionError("Expected the occupied socket to reject the gRPC bind", failure);
                }
                if (!Files.isRegularFile(db.resolve("CURRENT"))) {
                    throw new AssertionError("Startup did not reach disposable backend acquisition");
                }
                try (RocksDBService reopened = new RocksDBService(
                        Map.of("rocksdb.path", db.toString()), "localhost", frontier.port)) {
                    JsonObject lookup = new JsonObject();
                    lookup.addProperty("action", "session");
                    lookup.addProperty("session_id", "startup-fixture-missing");
                    String outcome = reopened.admissionCommand(lookup).get("outcome").getAsString();
                    if (!"SESSION_NOT_FOUND".equals(outcome)) {
                        throw new AssertionError("Disposable DB did not reopen for the expected read: " + outcome);
                    }
                } catch (RuntimeException failureToReopen) {
                    throw new AssertionError(
                            "Could not reopen same RocksDB immediately after startup bind failure", failureToReopen);
                }
            } catch (TimeoutException timeout) {
                startup.cancel(true);
                throw new AssertionError("Startup did not return its occupied-port failure in time", timeout);
            } finally {
                // Baseline cleanup is attempted only AFTER the reopen oracle.
                try {
                    frontier.stop();
                } catch (RuntimeException ignored) {
                    // The failed candidate may not have a started transport.
                    // Do not replace the bind/reopen assertion with teardown failure.
                }
            }
        }

        System.out.println("FRONTIER_STARTUP_BIND_CLEANUP_PASS same-process-disposable-rocksdb-reopen " + root);
    }

    private static boolean bindFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof BindException) return true;
            if (cause instanceof IOException && cause.getMessage() != null
                    && cause.getMessage().toLowerCase(Locale.ROOT).contains("failed to bind")) {
                return true;
            }
        }
        return false;
    }
}
