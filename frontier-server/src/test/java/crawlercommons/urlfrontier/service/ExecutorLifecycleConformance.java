// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service;

import crawlercommons.urlfrontier.Urlfrontier.*;
import crawlercommons.urlfrontier.service.memory.MemoryFrontierService;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Exercises worker failure, cancellation and shutdown without allowing storage cleanup before drain.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ExecutorLifecycleConformance {
    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
    private static final class Observation<T> implements StreamObserver<T> {
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicInteger completions = new AtomicInteger();
        final List<T> values = new CopyOnWriteArrayList<>();
        public void onNext(T value) { values.add(value); }
        public void onError(Throwable failed) { check(error.compareAndSet(null, failed), "Repeated terminal error"); }
        public void onCompleted() { completions.incrementAndGet(); }
        void failed(Status.Code code) {
            check(error.get() != null && Status.fromThrowable(error.get()).getCode() == code, "Expected " + code + " but got " + error.get());
            check(completions.get() == 0, "Failed RPC also completed successfully");
        }
    }
    private static final class Probe extends MemoryFrontierService {
        volatile boolean failRead, failWrite, resourcesClosed;
        final CountDownLatch reading = new CountDownLatch(1), releaseRead = new CountDownLatch(1);
        volatile boolean holdRead;
        Probe() { super(Map.of("read.thread.num", "1", "write.thread.num", "1"), "localhost", 0); seed(); }
        void seed() { super.putURLItem(item()); }
        @Override protected int sendURLsForQueue(QueueInterface queue, QueueWithinCrawl key, int max, int delay, long now,
                SynchronizedStreamObserver<URLInfo> observer) {
            if (failRead) throw new IllegalStateException("injected read failure");
            if (holdRead) { reading.countDown(); awaitIgnoringInterrupt(releaseRead); }
            return super.sendURLsForQueue(queue, key, max, delay, now, observer);
        }
        @Override protected AckMessage.Status putURLItem(URLItem item) {
            if (failWrite) throw new IllegalStateException("injected write failure");
            return super.putURLItem(item);
        }
        @Override public void close() throws IOException { super.close(); resourcesClosed = true; }
        void reject() { readExecutorService.shutdown(); writeExecutorService.shutdown(); }
        void occupy(CountDownLatch entered, CountDownLatch release) {
            readExecutorService.execute(() -> { entered.countDown(); awaitIgnoringInterrupt(release); });
            writeExecutorService.execute(() -> { entered.countDown(); awaitIgnoringInterrupt(release); });
        }
        boolean queued() { return ((ThreadPoolExecutor) readExecutorService).getQueue().size() > 0 &&
                ((ThreadPoolExecutor) writeExecutorService).getQueue().size() > 0; }
    }
    private static URLItem item() {
        URLInfo info = URLInfo.newBuilder().setCrawlID("executor").setKey("example.org").setUrl("http://example.org/a").build();
        return URLItem.newBuilder().setDiscovered(DiscoveredURLItem.newBuilder().setInfo(info)).build();
    }
    private static GetParams request() { return GetParams.newBuilder().setCrawlID("executor").setMaxQueues(1).setMaxUrlsPerQueue(1).build(); }
    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        try { while (latch.getCount() != 0) { try { latch.await(); } catch (InterruptedException e) { interrupted = true; } } }
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
    private static FutureTask<Void> caller(Runnable action) {
        FutureTask<Void> future = new FutureTask<>(action, null);
        Thread thread = new Thread(future, "executor-test-caller"); thread.setDaemon(true); thread.start(); return future;
    }
    private static void done(FutureTask<Void> future, String reason) throws Exception {
        try { future.get(3, TimeUnit.SECONDS); } catch (TimeoutException hung) { throw new AssertionError(reason, hung); }
    }
    private static void failures() throws Exception {
        try (Probe service = new Probe()) {
            service.failRead = true;
            Observation<URLInfo> read = new Observation<>();
            done(caller(() -> service.getURLs(request(), read)), "Read counter leaked after throwing worker"); read.failed(Status.Code.INTERNAL);
            service.failWrite = true;
            Observation<AckMessage> write = new Observation<>(); StreamObserver<URLItem> input = service.putURLs(write);
            input.onNext(item()); done(caller(input::onCompleted), "Write counter leaked after throwing worker"); write.failed(Status.Code.INTERNAL);
        }
    }
    private static void rejected() throws Exception {
        try (Probe service = new Probe()) {
            service.reject();
            Observation<URLInfo> read = new Observation<>();
            done(caller(() -> service.getURLs(request(), read)), "Rejected reader hung"); read.failed(Status.Code.UNAVAILABLE);
            Observation<AckMessage> write = new Observation<>(); StreamObserver<URLItem> input = service.putURLs(write);
            input.onNext(item()); done(caller(input::onCompleted), "Rejected writer hung"); write.failed(Status.Code.UNAVAILABLE);
        }
    }
    private static void interrupted() throws Exception {
        Probe service = new Probe(); service.holdRead = true;
        Observation<URLInfo> read = new Observation<>(); AtomicBoolean restored = new AtomicBoolean();
        Thread caller = new Thread(() -> { service.getURLs(request(), read); restored.set(Thread.currentThread().isInterrupted()); });
        caller.setDaemon(true);
        try {
            caller.start(); check(service.reading.await(3, TimeUnit.SECONDS), "Read worker did not enter");
            caller.interrupt(); caller.join(3000);
            check(!caller.isAlive() && restored.get(), "Interrupted read lost cancellation or interrupt flag"); read.failed(Status.Code.CANCELLED);
        } finally { service.releaseRead.countDown(); service.close(); }
    }
    private static void undrained() throws Exception {
        Probe service = new Probe(); CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        Observation<URLInfo> read = new Observation<>(); Observation<AckMessage> write = new Observation<>();
        service.occupy(entered, release); check(entered.await(3, TimeUnit.SECONDS), "Blocking workers did not enter");
        StreamObserver<URLItem> input = service.putURLs(write); input.onNext(item());
        FutureTask<Void> reading = caller(() -> service.getURLs(request(), read)); FutureTask<Void> writing = caller(input::onCompleted);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!service.queued() && System.nanoTime() < deadline) Thread.yield();
            check(service.queued(), "Test requests were not queued");
            Thread.currentThread().interrupt();
            try { service.close(); throw new AssertionError("Closed resources while owned workers remained alive"); }
            catch (IOException expected) {
                check(Thread.currentThread().isInterrupted(), "Failed close lost interrupt flag");
                check(!service.resourcesClosed, "Native caller continued resource cleanup after failed drain");
            } finally { Thread.interrupted(); }
            release.countDown(); service.close(); check(service.resourcesClosed, "Drained close did not finish");
            done(reading, "shutdownNow discarded reader and leaked inProcess counter");
            done(writing, "shutdownNow discarded writer and leaked unacked counter");
            read.failed(Status.Code.UNAVAILABLE); write.failed(Status.Code.UNAVAILABLE);
        } finally { release.countDown(); service.close(); }
    }
    public static void main(String[] args) throws Exception {
        failures(); rejected(); interrupted(); undrained();
        System.out.println("EXECUTOR_LIFECYCLE_PASS worker-failure rejected-submission interrupted-wait undrained-close discarded-task-rejection");
    }
}
