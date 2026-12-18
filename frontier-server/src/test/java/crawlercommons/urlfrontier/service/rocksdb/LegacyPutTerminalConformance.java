// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.DiscoveredURLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>Проверяет завершение PutURLs после отказа задачи записи.</b>
 *
 * <p>Задача выполняется штатным пулом реального Frontier с отдельной RocksDB.
 * Контролируемый сбой вводится локально до записи; сетевой сервер и клиенты не запускаются.</p>
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class LegacyPutTerminalConformance {
    private static final String FIXTURE_HOST =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaam2dqd.onion";

    private LegacyPutTerminalConformance() {}

    /** <b>Подменяет только локальную границу одной операции для инъекции сбоя.</b> */
    private static final class FaultingService extends RocksDBService {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger calls = new AtomicInteger();

        private FaultingService(Path db) {
            super(Map.of("rocksdb.path", db.toString(), "write.thread.num", "1"), "localhost", 7071);
        }

        @Override
        protected AckMessage.Status putURLItem(URLItem item) {
            calls.incrementAndGet();
            entered.countDown();
            await(release, "local writer was not released");
            throw new IllegalStateException("fixture write failure before durable mutation");
        }
    }

    /** <b>Наблюдает только реально доставленные подтверждения и терминальные вызовы.</b> */
    private static final class Reply implements StreamObserver<AckMessage> {
        private final CountDownLatch finished = new CountDownLatch(1);
        private final AtomicInteger acks = new AtomicInteger();
        private final AtomicReference<AckMessage> lastAck = new AtomicReference<>();
        private final AtomicInteger terminals = new AtomicInteger();
        private final AtomicInteger successfulTerminals = new AtomicInteger();
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override public void onNext(AckMessage ack) {
            lastAck.set(ack);
            acks.incrementAndGet();
        }
        @Override public void onError(Throwable cause) {
            error.set(cause);
            terminals.incrementAndGet();
            finished.countDown();
        }
        @Override public void onCompleted() {
            successfulTerminals.incrementAndGet();
            terminals.incrementAndGet();
            finished.countDown();
        }
    }

    /**
     * <b>Отказывает одной штатной задаче и повторно открывает ту же временную базу.</b>
     *
     * @param args необязательный существующий родительский каталог временной базы
     * @throws Exception если среда или оракул проверки не позволяют завершить сценарий
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static void main(String[] args) throws Exception {
        Path root = args.length == 0
                ? Files.createTempDirectory("onionall-put-terminal-")
                : Files.createTempDirectory(Path.of(args[0]), "onionall-put-terminal-");
        Path db = root.resolve("db");
        URLItem item = URLItem.newBuilder().setID("local-fixture-only")
                .setDiscovered(DiscoveredURLItem.newBuilder().setInfo(URLInfo.newBuilder()
                        .setCrawlID("local-fixture").setKey(FIXTURE_HOST)
                        .setUrl("http://" + FIXTURE_HOST + "/local-fixture")))
                .build();
        healthy(root.resolve("healthy-db"), item);
        Reply reply = new Reply();
        FaultingService service = new FaultingService(db);
        try (FaultingService ignored = service) {
            StreamObserver<URLItem> input = service.putURLs(reply);
            input.onNext(item);
            await(service.entered, "production write executor did not enter the fixture");
            CountDownLatch halfCloseCalled = new CountDownLatch(1);
            CountDownLatch halfCloseReturned = new CountDownLatch(1);
            Thread caller = new Thread(() -> {
                halfCloseCalled.countDown();
                try {
                    input.onCompleted();
                } finally {
                    halfCloseReturned.countDown();
                }
            }, "onionall-local-put-half-close");
            caller.setDaemon(true);
            caller.start();
            try {
                await(halfCloseCalled, "half-close caller did not start");
            } finally {
                service.release.countDown();
            }
            await(reply.finished, "writer failure did not terminate the PutURLs response");
            await(halfCloseReturned, "half-close remained blocked after a writer failure");

            input.onCompleted();
            input.onError(Status.CANCELLED.asRuntimeException());
            input.onNext(item);
        } finally {
            service.release.countDown();
        }
        if (reply.acks.get() != 0 || reply.terminals.get() != 1
                || reply.successfulTerminals.get() != 0
                || Status.fromThrowable(reply.error.get()).getCode() != Status.Code.INTERNAL
                || service.calls.get() != 1) {
            throw new AssertionError("expected one error terminal, no false ACK, and no later work");
        }

        try (RocksDBService reopened = new RocksDBService(Map.of("rocksdb.path", db.toString()), "localhost", 7071)) {
            JsonObject lookup = new JsonObject();
            lookup.addProperty("action", "session");
            lookup.addProperty("session_id", "local-fixture");
            if (!"SESSION_NOT_FOUND".equals(reopened.admissionCommand(lookup).get("outcome").getAsString())) {
                throw new AssertionError("the local failure changed admission data");
            }
        }
        System.out.println("FRONTIER_LEGACY_PUT_TERMINAL_PASS local-writer-fault single-error no-ack reopen");
    }

    /**
     * <b>Проверяет штатный ACK и одну успешную границу потока на уже принятой записи.</b>
     *
     * @param db отдельная временная база контрольной операции
     * @param item корректная запись с синтетическим локальным идентификатором
     * @throws Exception если контрольный поток не завершился
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static void healthy(Path db, URLItem item) throws Exception {
        try (RocksDBService service = new RocksDBService(
                Map.of("rocksdb.path", db.toString()), "localhost", 7071)) {
            String url = item.getDiscovered().getInfo().getUrl();
            JsonObject open = new JsonObject();
            open.addProperty("action", "open");
            open.addProperty("session_id", "local-fixture");
            open.addProperty("origin", "http://" + FIXTURE_HOST);
            open.addProperty("approved", true);
            open.addProperty("max_pages", 2);
            open.addProperty("max_depth", 1);
            JsonArray seeds = new JsonArray();
            seeds.add(url);
            open.add("seeds", seeds);
            if (!"SESSION_OPEN".equals(service.admissionCommand(open).get("outcome").getAsString())) {
                throw new AssertionError("failed to create a local control fixture");
            }
            JsonObject reserve = new JsonObject();
            reserve.addProperty("action", "reserve");
            reserve.addProperty("session_id", "local-fixture");
            reserve.addProperty("url", url);
            reserve.addProperty("source_url", "");
            reserve.addProperty("depth", 0);
            if (!"RESERVED".equals(service.admissionCommand(reserve).get("outcome").getAsString())) {
                throw new AssertionError("failed to reserve the local control fixture");
            }
            Reply reply = new Reply();
            StreamObserver<URLItem> input = service.putURLs(reply);
            input.onNext(item);
            Thread caller = new Thread(input::onCompleted, "onionall-control-put-half-close");
            caller.setDaemon(true);
            caller.start();
            await(reply.finished, "healthy stream failed to complete");
            if (reply.acks.get() != 1 || reply.terminals.get() != 1
                    || reply.successfulTerminals.get() != 1
                    || reply.error.get() != null
                    || !item.getID().equals(reply.lastAck.get().getID())
                    || reply.lastAck.get().getStatus() != AckMessage.Status.SKIPPED) {
                throw new AssertionError("healthy retry must ACK the existing URL once before completing");
            }
            System.out.println("FRONTIER_LEGACY_PUT_HEALTHY_PASS same-id deduplicated-ack single-completed");
        }
    }

    private static void await(CountDownLatch latch, String message) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError(message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(message, e);
        }
    }
}
