// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.URLFrontierGrpc.URLFrontierBlockingStub;
import crawlercommons.urlfrontier.Urlfrontier.*;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.*;

/** Per-call alternative-cluster aggregation; never used by the authenticated Admission backend.
 * A membership snapshot and one shared deadline bound fan-out. Mutations are sequential and
 * non-atomic: an error may follow an applied shard mutation and must not be retried blindly.
 * Listings collect at most 10000 distinct values before deterministic global pagination.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
final class ClusterOperations {
    static final int LIST_LIMIT = 10000;
    private final List<String> membership;
    private final String address;
    private final Function<String, URLFrontierBlockingStub> frontiers;
    private final Deadline deadline;
    private List<String> peers;

    ClusterOperations(List<String> membership, String address, Function<String, URLFrontierBlockingStub> frontiers) {
        this.membership = membership == null ? null : new ArrayList<>(membership);
        this.address = address;
        this.frontiers = frontiers;
        Deadline own = Deadline.after(5, TimeUnit.SECONDS);
        Deadline caller = Context.current().getDeadline();
        deadline = caller == null ? own : own.minimum(caller);
    }

    private void ready() {
        if (Context.current().isCancelled()) {
            if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
            throw Status.CANCELLED.asRuntimeException();
        }
        if (deadline.isExpired()) throw Status.DEADLINE_EXCEEDED.asRuntimeException();
        if (peers == null) {
            if (membership == null || membership.isEmpty()) throw Status.FAILED_PRECONDITION.asRuntimeException();
            TreeSet<String> snapshot = new TreeSet<>();
            for (String node : membership) {
                if (node == null || node.isBlank()) throw Status.FAILED_PRECONDITION.asRuntimeException();
                if (!snapshot.add(node)) throw Status.FAILED_PRECONDITION.asRuntimeException();
            }
            if (!snapshot.remove(address)) throw Status.FAILED_PRECONDITION.asRuntimeException();
            peers = List.copyOf(snapshot);
        }
    }

    private URLFrontierBlockingStub remote(String node) {
        ready();
        return frontiers.apply(node).withDeadline(deadline);
    }

    private <T> void reply(StreamObserver<T> observer, boolean mutation, Supplier<T> operation) {
        T result;
        try {
            ready();
            result = operation.get();
            ready();
        } catch (RuntimeException failed) {
            Status status = Status.fromThrowable(failed);
            if (status.getCode() == Status.Code.UNKNOWN) status = Status.UNAVAILABLE;
            observer.onError(status.withDescription(mutation
                    ? "Cluster operation failed; partial application possible; inspect state before retry"
                    : "Cluster read failed; no complete result available").withCause(null).asRuntimeException());
            return;
        }
        // Delivery errors belong to the transport; never issue a second terminal event.
        observer.onNext(result);
        observer.onCompleted();
    }

    private static <T> T local(Consumer<StreamObserver<T>> invocation) {
        class Result implements StreamObserver<T> {
            T value;
            RuntimeException failure;
            int count;
            boolean complete;
            public void onNext(T item) { value = item; count++; }
            public void onError(Throwable error) { failure = Status.fromThrowable(error).asRuntimeException(); }
            public void onCompleted() { complete = true; }
        }
        Result result = new Result(); invocation.accept(result);
        if (result.failure != null) throw result.failure;
        if (!result.complete || result.count != 1 || result.value == null) throw Status.INTERNAL.asRuntimeException();
        return result.value;
    }

    private static long count(long value) {
        if (value < 0) throw Status.UNAVAILABLE.asRuntimeException();
        return value;
    }

    private static long add(long a, long b) {
        try { return Math.addExact(a, b); }
        catch (ArithmeticException overflow) { throw Status.RESOURCE_EXHAUSTED.asRuntimeException(); }
    }

    void deleteQueue(QueueWithinCrawlParams request, StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer, LongSupplier localDelete) {
        reply(observer, true, () -> {
            long total = 0;
            QueueWithinCrawlParams localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers) total = add(total, count(remote(node).deleteQueue(localRequest).getValue()));
            ready(); total = add(total, count(localDelete.getAsLong()));
            return crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(total).build();
        });
    }

    void deleteCrawl(DeleteCrawlMessage request, StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer, LongSupplier localDelete) {
        reply(observer, true, () -> {
            long total = 0;
            DeleteCrawlMessage localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers) total = add(total, count(remote(node).deleteCrawl(localRequest).getValue()));
            ready(); total = add(total, count(localDelete.getAsLong()));
            return crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(total).build();
        });
    }

    void setLogLevel(LogLevelParams request, StreamObserver<Empty> observer, Consumer<StreamObserver<Empty>> localChange) {
        reply(observer, true, () -> {
            LogLevelParams localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers) remote(node).setLogLevel(localRequest);
            ready(); return local(localChange);
        });
    }

    void getStats(QueueWithinCrawlParams request, StreamObserver<Stats> observer, Consumer<StreamObserver<Stats>> localRead) {
        reply(observer, false, () -> {
            List<Stats> rows = new ArrayList<>();
            QueueWithinCrawlParams localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers) {
                try { rows.add(remote(node).getStats(localRequest)); }
                catch (RuntimeException failure) {
                    if (request.getKey().isEmpty() || Status.fromThrowable(failure).getCode() != Status.Code.NOT_FOUND) throw failure;
                }
            }
            ready();
            try { rows.add(local(localRead)); }
            catch (RuntimeException failure) {
                if (request.getKey().isEmpty() || Status.fromThrowable(failure).getCode() != Status.Code.NOT_FOUND) throw failure;
            }
            if (rows.isEmpty()) throw Status.NOT_FOUND.asRuntimeException();
            long queues = 0, size = 0, processing = 0;
            Map<String, java.lang.Long> counts = new TreeMap<>();
            for (Stats row : rows) {
                queues = add(queues, count(row.getNumberOfQueues()));
                size = add(size, count(row.getSize())); processing = add(processing, count(row.getInProcess()));
                row.getCountsMap().forEach((name, value) -> counts.put(name, add(counts.getOrDefault(name, 0L), count(value))));
            }
            if (processing > Integer.MAX_VALUE) throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
            return Stats.newBuilder().setCrawlID(CrawlID.normaliseCrawlID(request.getCrawlID()))
                    .setNumberOfQueues(queues).setSize(size).setInProcess((int) processing).putAllCounts(counts).build();
        });
    }

    private static void collect(TreeSet<String> values, List<String> incoming) {
        if (incoming.size() > LIST_LIMIT) throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
        values.addAll(incoming);
        if (values.size() > LIST_LIMIT) throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
    }

    void listCrawls(Local request, StreamObserver<StringList> observer, Consumer<StreamObserver<StringList>> localRead) {
        reply(observer, false, () -> {
            TreeSet<String> values = new TreeSet<>();
            Local localRequest = request.toBuilder().setLocal(true).build();
            for (String node : peers) collect(values, remote(node).listCrawls(localRequest).getValuesList());
            ready(); collect(values, local(localRead).getValuesList());
            return StringList.newBuilder().addAllValues(values).build();
        });
    }

    void listQueues(Pagination request, StreamObserver<QueueList> observer, Consumer<StreamObserver<QueueList>> localRead) {
        reply(observer, false, () -> {
            long start = request.getStart(), size = request.getSize() == 0 ? 100 : request.getSize();
            if (start < 0 || size < 0) throw Status.INVALID_ARGUMENT.asRuntimeException();
            Pagination localRequest = request.toBuilder().setLocal(true).setStart(0).setSize(LIST_LIMIT + 1).build();
            TreeSet<String> values = new TreeSet<>();
            for (String node : peers) collect(values, remote(node).listQueues(localRequest).getValuesList());
            ready(); collect(values, local(localRead).getValuesList());
            return QueueList.newBuilder().addAllValues(values.stream().skip(start).limit(size).collect(java.util.stream.Collectors.toList())).build();
        });
    }
}
