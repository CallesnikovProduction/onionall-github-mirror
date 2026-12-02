// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service;

import io.grpc.stub.StreamObserver;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Verifies token accounting and terminal event serialization for shared gRPC observers.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class StreamObserverConformance {
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void terminal(boolean error) {
        AtomicInteger next = new AtomicInteger(), done = new AtomicInteger();
        var target = new StreamObserver<Integer>() {
            public void onNext(Integer value) { next.incrementAndGet(); }
            public void onError(Throwable value) { done.incrementAndGet(); }
            public void onCompleted() { done.incrementAndGet(); }
        };
        var wrapped = (SynchronizedStreamObserver<Integer>) SynchronizedStreamObserver.wrapping(target, -1);
        wrapped.onNext(1);
        if (error) wrapped.onError(new RuntimeException("test")); else wrapped.onCompleted();
        wrapped.onNext(2); wrapped.onCompleted(); wrapped.onError(new RuntimeException("late"));
        check(next.get() == 1 && done.get() == 1, "observer must emit exactly one terminal event and no later data");
        check(!wrapped.tryTakingToken(), "terminated observer cannot acquire a queue token");
    }
    public static void main(String[] args) throws Exception {
        terminal(false); terminal(true);
        var target = new StreamObserver<Integer>() {
            public void onNext(Integer value) {}
            public void onError(Throwable value) {}
            public void onCompleted() {}
        };
        var wrapped = (SynchronizedStreamObserver<Integer>) SynchronizedStreamObserver.wrapping(target, 7);
        ExecutorService workers = Executors.newFixedThreadPool(4);
        AtomicInteger acquired = new AtomicInteger();
        try {
            var tasks = new java.util.ArrayList<Callable<Void>>();
            for (int i = 0; i < 40; i++) tasks.add(() -> { if (wrapped.tryTakingToken()) acquired.incrementAndGet(); return null; });
            for (Future<Void> f : workers.invokeAll(tasks)) f.get();
            check(acquired.get() == 7, "concurrent token budget");
        } finally { workers.shutdownNow(); }
        System.out.println("STREAM_OBSERVER_PASS terminal-dedup no-post-terminal-data atomic-tokens");
    }
}
