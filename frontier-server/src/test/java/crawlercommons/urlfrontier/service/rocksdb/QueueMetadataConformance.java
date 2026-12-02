// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

/** Exercises queue state without opening native storage.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class QueueMetadataConformance {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void rejected(Runnable operation, String message) {
        try { operation.run(); } catch (IllegalArgumentException | IllegalStateException expected) { return; }
        throw new AssertionError(message);
    }

    private static void transitions() {
        QueueMetadata queue = new QueueMetadata();
        rejected(() -> queue.transition("url", QueueMetadata.SchedulingState.ACTIVE,
                QueueMetadata.SchedulingState.ACTIVE), "missing previous scheduling state accepted");
        queue.validateTransition(QueueMetadata.SchedulingState.ABSENT, QueueMetadata.SchedulingState.ACTIVE);
        check(queue.countActive() == 0 && queue.getCountCompleted() == 0, "precommit validation published counters");
        queue.transition("url", QueueMetadata.SchedulingState.ABSENT, QueueMetadata.SchedulingState.ACTIVE);
        queue.holdUntil("url", 100);
        queue.transition("url", QueueMetadata.SchedulingState.ACTIVE, QueueMetadata.SchedulingState.COMPLETED);
        check(queue.countActive() == 0 && queue.getCountCompleted() == 1 && !queue.isHeld("url", 99), "completion transition");
        queue.transition("url", QueueMetadata.SchedulingState.COMPLETED, QueueMetadata.SchedulingState.ACTIVE);
        check(queue.countActive() == 1 && queue.getCountCompleted() == 0, "reschedule transition");
        queue.holdUntil("url", 100);
        queue.transition("url", QueueMetadata.SchedulingState.ACTIVE, QueueMetadata.SchedulingState.ACTIVE);
        check(queue.countActive() == 1 && !queue.isHeld("url", 99), "reschedule releases lease without changing counts");
        queue.holdUntil("url", 100);
        rejected(() -> queue.transition("url", QueueMetadata.SchedulingState.COMPLETED,
                QueueMetadata.SchedulingState.ACTIVE), "invalid transition accepted");
        check(queue.countActive() == 1 && queue.getCountCompleted() == 0 && queue.isHeld("url", 99), "rejected transition mutated state");
        queue.setActiveCount(Integer.MAX_VALUE);
        rejected(queue::incrementActive, "active overflow accepted");
        rejected(() -> queue.transition("other", QueueMetadata.SchedulingState.ABSENT,
                QueueMetadata.SchedulingState.ACTIVE), "transition overflow accepted");
        check(queue.countActive() == Integer.MAX_VALUE, "overflow changed active count");
        queue.setCompletedCount(Integer.MAX_VALUE);
        rejected(queue::incrementCompleted, "completed overflow accepted");
        check(queue.getCountCompleted() == Integer.MAX_VALUE, "overflow changed completed count");
    }

    private static void concurrentTransitions() throws Exception {
        QueueMetadata queue = new QueueMetadata();
        queue.incrementActive();
        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.atomic.AtomicBoolean();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread writer = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < 100000; i++) {
                    queue.transition("url", QueueMetadata.SchedulingState.ACTIVE, QueueMetadata.SchedulingState.COMPLETED);
                    queue.transition("url", QueueMetadata.SchedulingState.COMPLETED, QueueMetadata.SchedulingState.ACTIVE);
                }
            } catch (Throwable error) { failure.compareAndSet(null, error); }
            finally { done.set(true); }
        }, "queue-state-writer");
        Thread reader = new Thread(() -> {
            try {
                start.await();
                do {
                    synchronized (queue) {
                        int active = queue.countActive(), completed = queue.getCountCompleted();
                        check(active >= 0 && completed >= 0 && active + completed == 1, "torn counter transition");
                    }
                } while (!done.get());
            } catch (Throwable error) { failure.compareAndSet(null, error); }
        }, "queue-state-reader");
        writer.start(); reader.start(); start.countDown();
        writer.join(10000); reader.join(10000);
        check(!writer.isAlive() && !reader.isAlive(), "queue state concurrency timeout");
        if (failure.get() != null) throw new AssertionError("queue state concurrency failure", failure.get());
        check(queue.countActive() == 1 && queue.getCountCompleted() == 0, "final transition state");
    }

    public static void main(String[] args) throws Exception {
        QueueMetadata queue = new QueueMetadata();
        queue.holdUntil("url", 100);
        check(queue.isHeld("url", 99), "live lease");
        check(!queue.isHeld("url", 100), "lease must expire exactly at deadline");
        check(queue.getInProcess(100) == 0 && queue.leaseExpiresAt(100).isEmpty(), "lease views disagree");
        rejected(queue::decrementActive, "active counter underflow accepted");
        rejected(queue::decrementCompleted, "completed counter underflow accepted");
        rejected(() -> queue.setActiveCount(-1), "negative active count accepted");
        rejected(() -> queue.setCompletedCount(-1), "negative completed count accepted");
        rejected(() -> queue.setCrawlLimit(-1), "negative crawl limit accepted");
        queue.setCrawlLimit(1); queue.incrementCompleted();
        check(queue.isLimitReached(), "positive crawl limit");
        queue.setCrawlLimit(0);
        check(!queue.isLimitReached(), "zero crawl limit is unbounded");
        queue.setBlockedUntil(12); queue.setDelay(7); queue.setLastProduced(42);
        check(queue.getBlockedUntil() == 12 && queue.getDelay() == 7 && queue.getLastProduced() == 42, "scheduling fields");
        QueueMetadata leases = new QueueMetadata();
        leases.holdUntil("expired", 20); leases.holdUntil("live", 21);
        java.util.Map<String, Long> snapshot = leases.leaseExpiresAt(20);
        check(snapshot.size() == 1 && snapshot.get("live") == 21, "lease snapshot expiration");
        snapshot.clear();
        check(leases.getInProcess(20) == 1, "lease snapshot leaked mutable ownership");
        leases.removeFromProcessed("live");
        check(leases.getInProcess(20) == 0, "explicit lease release");
        transitions();
        concurrentTransitions();
        System.out.println("QUEUE_METADATA_CONFORMANCE_PASS boundary counters overflow limits leases transitions concurrency");
    }
}
