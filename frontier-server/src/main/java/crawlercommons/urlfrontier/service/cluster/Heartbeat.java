// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import java.time.Instant;
import org.slf4j.LoggerFactory;

/**
 * Started by Frontiers instances to send a heartbeat to a backend and as a result to be able to
 * list all the Frontier instances being part of the cluster.
 * Close wakes the owned thread; interruption terminates it while preserving interrupt status.
 */
public class Heartbeat extends Thread {

    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(Heartbeat.class);

    private final int delaySec;

    private volatile boolean closed = false;

    Instant lastQuery = Instant.EPOCH;

    protected volatile HeartbeatListener listener;

    protected Heartbeat(int delay) {
        super("Heartbeat");
        this.delaySec = delay;
    }

    protected Heartbeat(String name, int delay) {
        super(name);
        this.delaySec = delay;
    }

    public void close() {
        closed = true;
        interrupt();
    }

    public void setListener(HeartbeatListener listener) {
        this.listener = listener;
    }

    @Override
    public void run() {

        while (!closed && !Thread.currentThread().isInterrupted()) {

            // implement delay between requests
            long msecTowait =
                    delaySec * 1000L - (Instant.now().toEpochMilli() - lastQuery.toEpochMilli());
            if (msecTowait > 0) {
                try {
                    Thread.sleep(msecTowait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }

            lastQuery = Instant.now();

            LOG.debug("Sending heartbeat");

            sendHeartBeat();
        }
    }

    protected void sendHeartBeat() {}
}
