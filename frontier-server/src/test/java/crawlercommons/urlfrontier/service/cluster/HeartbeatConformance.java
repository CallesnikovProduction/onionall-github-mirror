// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Exercises interval, ownership, recovery and cancellation contracts of the owned heartbeat thread.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class HeartbeatConformance {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static class Probe extends Heartbeat {
        final CountDownLatch sent = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        Probe() { this(60); }
        Probe(int delay) { super(delay); setDaemon(true); }
        Probe(String name, int delay) { super(name, delay); setDaemon(true); }
        @Override protected void sendHeartBeat() { calls.incrementAndGet(); sent.countDown(); }
    }
    private static void stop(boolean interrupt) throws Exception {
        Probe probe = new Probe(); probe.start();
        try {
            check(probe.sent.await(3, TimeUnit.SECONDS), "heartbeat did not send");
            if (interrupt) probe.interrupt(); else probe.close();
            probe.join(1000);
            check(!probe.isAlive(), "heartbeat did not stop after " + (interrupt ? "interrupt" : "close"));
            if (interrupt) check(probe.isInterrupted(), "lost interrupt status");
        } finally { probe.close(); probe.interrupt(); probe.join(1000); }
    }
    private static void delayValidation() {
        for (int delay : new int[] {0, -1, Integer.MIN_VALUE}) {
            try { new Probe(delay); throw new AssertionError("accepted nonpositive heartbeat delay"); }
            catch (IllegalArgumentException expected) {}
            try { new Probe("named", delay); throw new AssertionError("named heartbeat accepted nonpositive delay"); }
            catch (IllegalArgumentException expected) {}
        }
        Probe maximum = new Probe(Integer.MAX_VALUE);
        maximum.close();
    }
    private static void runOwnership() {
        Probe probe = new Probe() {
            @Override protected void sendHeartBeat() { super.sendHeartBeat(); close(); }
        };
        try {
            probe.run();
            throw new AssertionError("direct run accepted a foreign thread");
        } catch (IllegalStateException expected) {
            check(probe.calls.get() == 0, "foreign thread invoked heartbeat hook");
        } finally { probe.close(); }
    }
    private static void monotonicInterval() throws Exception {
        Probe probe = new Probe(1);
        // A wall-clock observation must never postpone scheduling by a day.
        probe.lastQuery = Instant.now().plusSeconds(86400);
        probe.start();
        try { check(probe.sent.await(2, TimeUnit.SECONDS), "wall-clock observation controls heartbeat interval"); }
        finally { probe.close(); probe.join(1000); }
    }
    private static void recoverableFailureAndListener() throws Exception {
        CountDownLatch first = new CountDownLatch(1), recovered = new CountDownLatch(1);
        AtomicLong firstAt = new AtomicLong(), retryAt = new AtomicLong();
        Probe probe = new Probe(1) {
            @Override protected void sendHeartBeat() {
                if (calls.incrementAndGet() == 1) {
                    firstAt.set(System.nanoTime()); first.countDown();
                    throw new IllegalStateException("intentional transient heartbeat failure");
                }
                retryAt.set(System.nanoTime());
                if (listener != null && listener.getAddress().equals("published")) recovered.countDown();
                close();
            }
        };
        probe.start();
        try {
            check(first.await(2, TimeUnit.SECONDS), "first heartbeat never attempted");
            probe.setListener(new HeartbeatListener() {
                public String getAddress() { return "published"; }
                public void setNodes(List<String> nodes) { throw new AssertionError("test hook must not publish nodes"); }
            });
            check(recovered.await(4, TimeUnit.SECONDS), "transient failure killed heartbeat or listener was not published");
            check(retryAt.get() - firstAt.get() >= TimeUnit.MILLISECONDS.toNanos(750), "failure caused hot retry loop");
            probe.join(1000); check(!probe.isAlive(), "self-close did not terminate heartbeat");
        } finally { probe.close(); probe.join(1000); }
    }
    private static void closeIsCancellationRequest() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        Probe probe = new Probe() {
            @Override protected void sendHeartBeat() {
                entered.countDown();
                while (release.getCount() != 0) {
                    try { release.await(); } catch (InterruptedException ignored) {}
                }
            }
        };
        probe.start();
        try {
            check(entered.await(2, TimeUnit.SECONDS), "hook never entered");
            probe.close();
            check(probe.isAlive(), "noncooperative hook unexpectedly terminated");
        } finally {
            release.countDown(); probe.close(); probe.join(1000);
            check(!probe.isAlive(), "released heartbeat did not terminate");
        }
        Probe neverStarted = new Probe(); neverStarted.close(); neverStarted.start(); neverStarted.join(1000);
        check(!neverStarted.isAlive() && neverStarted.calls.get() == 0, "close before start published a heartbeat");
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 0 && java.util.Set.of("delay", "ownership", "clock", "recovery").contains(args[0])) {
            switch (args[0]) {
                case "delay": delayValidation(); break;
                case "ownership": runOwnership(); break;
                case "clock": monotonicInterval(); break;
                case "recovery": recoverableFailureAndListener(); break;
                default: throw new IllegalArgumentException("unknown test");
            }
        } else {
            stop(false); stop(true); delayValidation(); runOwnership(); monotonicInterval();
            recoverableFailureAndListener(); closeIsCancellationRequest();
        }
        System.out.println("HEARTBEAT_PASS delay ownership monotonic-interval recovery listener cancellation termination");
    }
}
