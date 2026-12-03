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
    private Map<String, Lease> beingProcessed;
    private Object dispatchOwner;

    public QueueMetadata() {}

    /** A lease is live strictly before its expiration second, across every observation API. */
    public synchronized Map<String, Long> leaseExpiresAt(long now) {
        expireLeases(now);
        Map<String, Long> snapshot = new HashMap<>();
        if (beingProcessed != null) beingProcessed.forEach((url, lease) -> snapshot.put(url, lease.until));
        return snapshot;
    }

    private void expireLeases(long now) {
        if (beingProcessed != null) {
            beingProcessed.entrySet().removeIf(entry -> entry.getValue().until <= now);
            if (beingProcessed.isEmpty()) beingProcessed = null;
        }
    }

    @Override
    public synchronized int getInProcess(long now) {
        expireLeases(now);
        return beingProcessed == null ? 0 : beingProcessed.size();
    }

    /** Identity, rather than expiration equality, owns rollback of a temporary reservation. */
    static final class Lease {
        final long until;
        private Lease(long until) { this.until = until; }
    }

    synchronized Lease reserve(String url, long until) {
        Objects.requireNonNull(url, "url");
        if (beingProcessed == null) beingProcessed = new LinkedHashMap<>();
        Lease lease = new Lease(until);
        beingProcessed.put(url, lease);
        return lease;
    }

    synchronized Object beginDispatch() {
        if (dispatchOwner != null) return null;
        dispatchOwner = new Object();
        return dispatchOwner;
    }

    synchronized void endDispatch(Object owner) {
        if (dispatchOwner == owner) dispatchOwner = null;
    }

    synchronized boolean ownsLease(String url, Lease owner, long now) {
        return owner.until > now && beingProcessed != null && beingProcessed.get(url) == owner;
    }

    synchronized void release(String url, Lease owner) {
        if (beingProcessed != null && beingProcessed.get(url) == owner) removeFromProcessed(url);
    }

    public synchronized void holdUntil(String url, long timeInSec) {
        reserve(url, timeInSec);
    }

    public synchronized boolean isHeld(String url, long now) {
        if (beingProcessed == null) return false;
        Lease lease = beingProcessed.get(url);
        if (lease == null) return false;
        if (lease.until <= now) {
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
