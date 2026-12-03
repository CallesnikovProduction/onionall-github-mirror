// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/**
 * Started by Frontiers instances to send a heartbeat to a backend and as a result to be able to
 * list all the Frontier instances being part of the cluster.
 * Start with {@link #start()}; attempts run only on this Thread. Intervals use a monotonic
 * clock and recoverable hook failures are retried at the normal cadence. Close requests
 * cancellation; callers needing proof of termination must join and check isAlive().
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class Heartbeat extends Thread {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(Heartbeat.class);

    private final long intervalNanos;

    private volatile boolean closed = false;

    // Retained as the last wall-clock observation; it never controls interval calculation.
    Instant lastQuery = Instant.EPOCH;

    protected volatile HeartbeatListener listener;

    protected Heartbeat(int delay) {
        super("Heartbeat");
        if (delay <= 0) throw new IllegalArgumentException("Heartbeat delay must be positive");
        this.intervalNanos = TimeUnit.SECONDS.toNanos(delay);
    }

    protected Heartbeat(String name, int delay) {
        super(name);
        if (delay <= 0) throw new IllegalArgumentException("Heartbeat delay must be positive");
        this.intervalNanos = TimeUnit.SECONDS.toNanos(delay);
    }

    /** Requests cancellation without waiting for an in-flight hook to return. */
    public void close() {
        closed = true;
        interrupt();
    }

    /** Publishes or clears the listener for subsequent attempts; callbacks retain their own state ownership. */
    public void setListener(HeartbeatListener listener) {
        this.listener = listener;
    }

    @Override
    public void run() {
        if (Thread.currentThread() != this)
            throw new IllegalStateException("Heartbeat must execute on its own started thread");
        long lastAttempt = 0;
        boolean attempted = false;
        while (!closed && !isInterrupted()) {
            if (attempted) {
                long remaining = intervalNanos - (System.nanoTime() - lastAttempt);
                if (remaining > 0) {
                    try {
                        TimeUnit.NANOSECONDS.sleep(remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
            }
            lastAttempt = System.nanoTime();
            attempted = true;
            lastQuery = Instant.now();
            LOG.debug("Sending heartbeat");
            try {
                sendHeartBeat();
            } catch (RuntimeException failure) {
                LOG.warn("Heartbeat attempt failed; retrying at the configured interval", failure);
            }
        }
    }

    /** Extension hook for backend-specific publication; the base implementation performs no I/O. */
    protected void sendHeartBeat() {}
}
