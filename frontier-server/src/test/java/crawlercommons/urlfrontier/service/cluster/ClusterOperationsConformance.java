// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import crawlercommons.urlfrontier.URLFrontierGrpc;
import crawlercommons.urlfrontier.Urlfrontier.*;
import io.grpc.*;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.*;

/** Real loopback fan-out: aggregate windows, shard failures and one caller-bounded deadline.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ClusterOperationsConformance {
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static final class Result<T> implements StreamObserver<T> {
        T value; Throwable error; int responses, completions;
        public void onNext(T item) { value = item; responses++; }
        public void onError(Throwable failure) { check(error == null, "Repeated terminal event"); error = failure; }
        public void onCompleted() { completions++; }
        T success() { check(error == null && responses == 1 && completions == 1, "Incomplete aggregation: " + error); return value; }
        void failed(Status.Code code) {
            check(error != null && Status.fromThrowable(error).getCode() == code, "Incorrect error: " + error);
            check(responses == 0 && completions == 0, "Partial aggregation reported as successful");
        }
    }
    private static <T> void send(StreamObserver<T> observer, T value) { observer.onNext(value); observer.onCompleted(); }
    private static final class Shard extends URLFrontierGrpc.URLFrontierImplBase {
        final AtomicInteger deletes = new AtomicInteger(), logs = new AtomicInteger();
        volatile boolean fail, hang, missing;
        volatile List<String> queues;
        volatile Pagination last;
        Shard(List<String> queues) { this.queues = queues; }
        private boolean unavailable(StreamObserver<?> observer) {
            if (fail) { observer.onError(Status.UNAVAILABLE.withDescription("private shard detail").asRuntimeException()); return true; }
            return hang;
        }
        @Override public void deleteQueue(QueueWithinCrawlParams request, StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer) {
            check(request.getLocal(), "Recursive deleteQueue fan-out"); if (unavailable(observer)) return;
            deletes.incrementAndGet(); send(observer, crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(2).build());
        }
        @Override public void deleteCrawl(DeleteCrawlMessage request, StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer) {
            check(request.getLocal(), "Recursive deleteCrawl fan-out"); if (unavailable(observer)) return;
            deletes.incrementAndGet(); send(observer, crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(3).build());
        }
        @Override public void setLogLevel(LogLevelParams request, StreamObserver<Empty> observer) {
            check(request.getLocal(), "Recursive log fan-out"); if (unavailable(observer)) return;
            logs.incrementAndGet(); send(observer, Empty.getDefaultInstance());
        }
        @Override public void listQueues(Pagination request, StreamObserver<QueueList> observer) {
            check(request.getLocal(), "Recursive listQueues fan-out"); last = request; if (unavailable(observer)) return;
            send(observer, QueueList.newBuilder().addAllValues(queues).build());
        }
        @Override public void listCrawls(Local request, StreamObserver<StringList> observer) {
            check(request.getLocal(), "Recursive listCrawls fan-out"); if (unavailable(observer)) return;
            send(observer, StringList.newBuilder().addValues("z").addValues("a").build());
        }
        @Override public void getStats(QueueWithinCrawlParams request, StreamObserver<Stats> observer) {
            check(request.getLocal(), "Recursive getStats fan-out"); if (unavailable(observer)) return;
            if (missing) { observer.onError(Status.NOT_FOUND.asRuntimeException()); return; }
            send(observer, Stats.newBuilder().setNumberOfQueues(2).setSize(3).setInProcess(1).putCounts("completed", 4).build());
        }
    }
    private static final class Fixture implements AutoCloseable {
        final Shard a = new Shard(List.of("d", "a")), b = new Shard(List.of("b", "d"));
        final Server first, second;
        final Map<String, ManagedChannel> channels = new HashMap<>();
        final List<String> membership;
        Fixture() throws Exception {
            first = start(a); second = start(b);
            String one = "127.0.0.1:" + first.getPort(), two = "127.0.0.1:" + second.getPort();
            channels.put(one, ManagedChannelBuilder.forTarget(one).usePlaintext().build());
            channels.put(two, ManagedChannelBuilder.forTarget(two).usePlaintext().build());
            membership = List.of(two, "local", one);
        }
        private Server start(Shard shard) throws Exception {
            return io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forAddress(new java.net.InetSocketAddress("127.0.0.1", 0))
                    .addService(shard).build().start();
        }
        ClusterOperations operations() {
            return new ClusterOperations(membership, "local", target -> URLFrontierGrpc.newBlockingStub(channels.get(target)));
        }
        Shard earlier() { return Integer.toString(first.getPort()).compareTo(Integer.toString(second.getPort())) < 0 ? a : b; }
        Shard later() { return Integer.toString(first.getPort()).compareTo(Integer.toString(second.getPort())) < 0 ? b : a; }
        public void close() throws Exception {
            channels.values().forEach(ManagedChannel::shutdownNow); first.shutdownNow(); second.shutdownNow();
            for (ManagedChannel channel : channels.values()) check(channel.awaitTermination(5, TimeUnit.SECONDS), "Channel leaked");
            check(first.awaitTermination(5, TimeUnit.SECONDS) && second.awaitTermination(5, TimeUnit.SECONDS), "Server leaked");
        }
    }
    public static void main(String[] args) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Pagination page = Pagination.newBuilder().setCrawlID("crawl").setStart(1).setSize(2).setIncludeInactive(true).build();
            Consumer<StreamObserver<QueueList>> localQueues = observer -> send(observer, QueueList.newBuilder().addValues("c").addValues("a").build());
            Result<QueueList> listing = new Result<>(); fixture.operations().listQueues(page, listing, localQueues);
            check(listing.success().getValuesList().equals(List.of("b", "c")), "Pagination was applied per shard instead of globally");
            check(fixture.a.last.getStart() == 0 && fixture.a.last.getSize() == ClusterOperations.LIST_LIMIT + 1 && fixture.a.last.getIncludeInactive(), "Shard pagination changed filter/cap");
            Result<QueueList> defaultPage = new Result<>(); fixture.operations().listQueues(Pagination.getDefaultInstance(), defaultPage, localQueues);
            check(defaultPage.success().getValuesList().equals(List.of("a", "b", "c", "d")), "Default page/dedup/order changed");
            Result<StringList> crawls = new Result<>(); fixture.operations().listCrawls(Local.getDefaultInstance(), crawls,
                    observer -> send(observer, StringList.newBuilder().addValues("local").addValues("a").build()));
            check(crawls.success().getValuesList().equals(List.of("a", "local", "z")), "Crawl listing not deterministic");
            Result<Stats> stats = new Result<>(); fixture.operations().getStats(QueueWithinCrawlParams.getDefaultInstance(), stats,
                    observer -> send(observer, Stats.newBuilder().setNumberOfQueues(1).setSize(2).setInProcess(1).putCounts("completed", 1).build()));
            check(stats.success().getNumberOfQueues() == 5 && stats.value.getSize() == 8 && stats.value.getInProcess() == 3 && stats.value.getCountsOrThrow("completed") == 9, "Aggregate statistics differ");
            fixture.b.missing = true;
            Result<Stats> specific = new Result<>(); fixture.operations().getStats(QueueWithinCrawlParams.newBuilder().setKey("only-a").build(), specific,
                    observer -> observer.onError(Status.NOT_FOUND.asRuntimeException()));
            check(specific.success().getNumberOfQueues() == 2, "A missing shard hid another shard's queue"); fixture.b.missing = false;
            Result<Empty> logs = new Result<>(); AtomicInteger localLogs = new AtomicInteger();
            fixture.operations().setLogLevel(LogLevelParams.getDefaultInstance(), logs,
                    observer -> { localLogs.incrementAndGet(); send(observer, Empty.getDefaultInstance()); });
            logs.success(); check(fixture.a.logs.get() == 1 && fixture.b.logs.get() == 1 && localLogs.get() == 1, "Log-level fan-out duplicated or omitted a node");
            fixture.later().fail = true;
            Result<Empty> partialLogs = new Result<>(); fixture.operations().setLogLevel(LogLevelParams.getDefaultInstance(), partialLogs,
                    observer -> { localLogs.incrementAndGet(); send(observer, Empty.getDefaultInstance()); });
            partialLogs.failed(Status.Code.UNAVAILABLE); check(localLogs.get() == 1, "Local logging changed after remote failure");
            fixture.later().fail = false;
            AtomicInteger terminalCalls = new AtomicInteger(), errorCalls = new AtomicInteger();
            try {
                fixture.operations().listCrawls(Local.getDefaultInstance(), new StreamObserver<StringList>() {
                    public void onNext(StringList value) {}
                    public void onCompleted() { terminalCalls.incrementAndGet(); throw new IllegalStateException("observer terminal"); }
                    public void onError(Throwable failure) { errorCalls.incrementAndGet(); }
                }, observer -> send(observer, StringList.getDefaultInstance()));
                throw new AssertionError("Observer delivery exception was swallowed");
            } catch (IllegalStateException expected) {
                check(terminalCalls.get() == 1 && errorCalls.get() == 0, "Delivery exception triggered a second terminal event");
            }
            Result<QueueList> invalidWindow = new Result<>(); fixture.operations().listQueues(page.toBuilder().setStart(-1).build(), invalidWindow, localQueues);
            invalidWindow.failed(Status.Code.INVALID_ARGUMENT);
            List<String> many = new ArrayList<>(); for (int i = 0; i < 101; i++) many.add(String.format("q%03d", i));
            Result<QueueList> boundedDefault = new Result<>(); fixture.operations().listQueues(Pagination.getDefaultInstance(), boundedDefault,
                    observer -> send(observer, QueueList.newBuilder().addAllValues(many).build()));
            check(boundedDefault.success().getValuesCount() == 100, "Default global page size is not 100");
            Result<StringList> missingMembership = new Result<>();
            new ClusterOperations(List.of("other"), "local", node -> { throw new AssertionError("Missing membership should fail before remote dispatch"); })
                    .listCrawls(Local.getDefaultInstance(), missingMembership, observer -> send(observer, StringList.getDefaultInstance()));
            missingMembership.failed(Status.Code.FAILED_PRECONDITION);
            Result<StringList> duplicateMembership = new Result<>();
            new ClusterOperations(List.of("local", "local"), "local", node -> { throw new AssertionError("Duplicate membership dispatched"); })
                    .listCrawls(Local.getDefaultInstance(), duplicateMembership, observer -> send(observer, StringList.getDefaultInstance()));
            duplicateMembership.failed(Status.Code.FAILED_PRECONDITION);
            AtomicInteger localDeletes = new AtomicInteger();
            Result<crawlercommons.urlfrontier.Urlfrontier.Long> deleted = new Result<>();
            fixture.operations().deleteQueue(QueueWithinCrawlParams.getDefaultInstance(), deleted, () -> { localDeletes.incrementAndGet(); return 1; });
            check(deleted.success().getValue() == 5 && localDeletes.get() == 1 && fixture.a.deletes.get() == 1 && fixture.b.deletes.get() == 1, "Fan-out counted/mutated a node twice");
            fixture.a.deletes.set(0); fixture.b.deletes.set(0); fixture.later().fail = true;
            Result<crawlercommons.urlfrontier.Urlfrontier.Long> partial = new Result<>();
            fixture.operations().deleteCrawl(DeleteCrawlMessage.getDefaultInstance(), partial, () -> { localDeletes.incrementAndGet(); return 1; });
            partial.failed(Status.Code.UNAVAILABLE);
            check(fixture.earlier().deletes.get() == 1 && localDeletes.get() == 1, "Unexpected rollback, retry or local mutation after shard failure");
            check(Status.fromThrowable(partial.error).getDescription().contains("partial application possible") && !Status.fromThrowable(partial.error).getDescription().contains("private"), "Missing partial-failure contract or leaked diagnostics");
            Result<QueueList> failedRead = new Result<>(); fixture.operations().listQueues(page, failedRead, localQueues); failedRead.failed(Status.Code.UNAVAILABLE);
            fixture.later().fail = false;
            List<String> excess = new ArrayList<>(); for (int i = 0; i <= ClusterOperations.LIST_LIMIT; i++) excess.add("queue-" + i);
            fixture.a.queues = excess;
            Result<QueueList> overflow = new Result<>(); fixture.operations().listQueues(page, overflow, localQueues); overflow.failed(Status.Code.RESOURCE_EXHAUSTED);
            fixture.a.queues = List.of("a"); fixture.a.hang = true;
            java.util.concurrent.ScheduledExecutorService timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            Context.CancellableContext caller = Context.current().withDeadlineAfter(150, TimeUnit.MILLISECONDS, timer);
            try {
                Result<QueueList> timed = new Result<>(); long before = System.nanoTime();
                caller.run(() -> fixture.operations().listQueues(page, timed, localQueues));
                timed.failed(Status.Code.DEADLINE_EXCEEDED);
                check(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(2), "Fan-out ignored shorter caller deadline");
            } finally { caller.cancel(null); timer.shutdownNow(); check(timer.awaitTermination(5, TimeUnit.SECONDS), "Deadline scheduler leaked"); }
        }
        System.out.println("CLUSTER_OPERATIONS_PASS real-shards global-pagination deterministic-dedup stats partial-mutation-failure bounded-list caller-deadline");
    }
}
