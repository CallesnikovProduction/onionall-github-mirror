// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import java.util.concurrent.*;

/** Verifies that owned heartbeat threads wake and terminate on close or interruption.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class HeartbeatConformance {
    private static final class Probe extends Heartbeat {
        final CountDownLatch sent = new CountDownLatch(1);
        Probe() { super(60); setDaemon(true); }
        protected void sendHeartBeat() { sent.countDown(); }
    }
    private static void stop(boolean interrupt) throws Exception {
        Probe probe = new Probe(); probe.start();
        try {
            if (!probe.sent.await(3, TimeUnit.SECONDS)) throw new AssertionError("heartbeat did not send");
            if (interrupt) probe.interrupt(); else probe.close();
            probe.join(1000);
            if (probe.isAlive()) throw new AssertionError("heartbeat did not stop after " + (interrupt ? "interrupt" : "close"));
            if (interrupt && !probe.isInterrupted()) throw new AssertionError("lost interrupt status");
        } finally { probe.close(); probe.interrupt(); }
    }
    public static void main(String[] args) throws Exception {
        stop(false); stop(true);
        System.out.println("HEARTBEAT_PASS sleeping-close interruption");
    }
}
