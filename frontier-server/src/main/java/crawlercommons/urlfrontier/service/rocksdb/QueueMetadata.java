// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.service.QueueInterface;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * In-memory scheduling projection owned by one queue monitor. Persistent writes remain the
 * responsibility of RocksDBService; counters are published only after their write commits.
 * Callers taking multiple observations must hold this monitor for the complete snapshot.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class QueueMetadata implements QueueInterface {
    private int completed;
    private int active;
    /** Zero means unbounded, matching the public QueueInterface contract. */
    private int limit;
    private long blockedUntil = -1;
    private int delay = -1;
    private long lastProduced;
    private Map<String, Long> beingProcessed;

    public QueueMetadata() {}

    /** A lease is live strictly before its expiration second, across every observation API. */
    public synchronized Map<String, Long> leaseExpiresAt(long now) {
        expireLeases(now);
        return beingProcessed == null ? new HashMap<>() : new HashMap<>(beingProcessed);
    }

    private void expireLeases(long now) {
        if (beingProcessed != null) {
            beingProcessed.entrySet().removeIf(entry -> entry.getValue() <= now);
            if (beingProcessed.isEmpty()) beingProcessed = null;
        }
    }

    @Override
    public synchronized int getInProcess(long now) {
        expireLeases(now);
        return beingProcessed == null ? 0 : beingProcessed.size();
    }

    public synchronized void holdUntil(String url, long timeInSec) {
        Objects.requireNonNull(url, "url");
        if (beingProcessed == null) beingProcessed = new LinkedHashMap<>();
        beingProcessed.put(url, timeInSec);
    }

    public synchronized boolean isHeld(String url, long now) {
        if (beingProcessed == null) return false;
        Long timeout = beingProcessed.get(url);
        if (timeout == null) return false;
        if (timeout <= now) {
            removeFromProcessed(url);
            return false;
        }
        return true;
    }

    public synchronized void removeFromProcessed(String url) {
        if (beingProcessed != null) {
            beingProcessed.remove(url);
            if (beingProcessed.isEmpty()) beingProcessed = null;
        }
    }

    enum SchedulingState { ABSENT, ACTIVE, COMPLETED }

    /**
     * Publishes one committed URL transition without exposing an intermediate counter state.
     * The caller holds the database consistency lock before this queue monitor. Validation
     * precedes all in-memory mutations, including releasing a previous lease.
     */
    synchronized void transition(String url, SchedulingState previous, SchedulingState next) {
        validateTransition(previous, next);
        long nextActive = (long) active + (next == SchedulingState.ACTIVE ? 1 : 0)
                - (previous == SchedulingState.ACTIVE ? 1 : 0);
        long nextCompleted = (long) completed + (next == SchedulingState.COMPLETED ? 1 : 0)
                - (previous == SchedulingState.COMPLETED ? 1 : 0);
        active = (int) nextActive;
        completed = (int) nextCompleted;
        if (previous == SchedulingState.ACTIVE) removeFromProcessed(url);
    }

    /** Validates a proposed commit while the caller holds this monitor across storage and publication. */
    synchronized void validateTransition(SchedulingState previous, SchedulingState next) {
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(next, "next");
        if ((previous == SchedulingState.ACTIVE && active == 0)
                || (previous == SchedulingState.COMPLETED && completed == 0)) {
            throw new IllegalStateException("Missing previous scheduling state");
        }
        long nextActive = (long) active + (next == SchedulingState.ACTIVE ? 1 : 0)
                - (previous == SchedulingState.ACTIVE ? 1 : 0);
        long nextCompleted = (long) completed + (next == SchedulingState.COMPLETED ? 1 : 0)
                - (previous == SchedulingState.COMPLETED ? 1 : 0);
        validateCounter(nextActive);
        validateCounter(nextCompleted);
    }

    private static void validateCounter(long value) {
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw new IllegalStateException("Queue counter outside supported range");
        }
    }

    @Override public synchronized int getCountCompleted() { return completed; }
    @Override public synchronized int countActive() { return active; }
    @Override public synchronized void setBlockedUntil(long until) { blockedUntil = until; }
    @Override public synchronized long getBlockedUntil() { return blockedUntil; }
    @Override public synchronized int getDelay() { return delay; }
    @Override public synchronized void setDelay(int delayRequestable) { delay = delayRequestable; }
    @Override public synchronized long getLastProduced() { return lastProduced; }
    @Override public synchronized void setLastProduced(long value) { lastProduced = value; }

    public synchronized void decrementActive() { validateCounter((long) active - 1); active--; }
    public synchronized void decrementCompleted() { validateCounter((long) completed - 1); completed--; }
    public synchronized void incrementActive() { validateCounter((long) active + 1); active++; }
    public synchronized void incrementCompleted() { validateCounter((long) completed + 1); completed++; }

    public synchronized void setActiveCount(int value) {
        if (value < 0) throw new IllegalArgumentException("Negative active count");
        active = value;
    }

    public synchronized void setCompletedCount(int value) {
        if (value < 0) throw new IllegalArgumentException("Negative completed count");
        completed = value;
    }

    @Override
    public synchronized void setCrawlLimit(int crawlLimit) {
        if (crawlLimit < 0) throw new IllegalArgumentException("Negative crawl limit");
        limit = crawlLimit;
    }

    @Override
    public synchronized Boolean isLimitReached() {
        return limit > 0 && getCountCompleted() >= limit;
    }
}
