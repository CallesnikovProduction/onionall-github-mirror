// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import crawlercommons.urlfrontier.service.QueueInterface;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

public class URLQueue extends PriorityQueue<InternalURL> implements QueueInterface {
    private static final long serialVersionUID = 1787185139558575689L;

    // Service operations lock this queue for compound heap/lease changes; metadata uses the same monitor.

    public URLQueue(InternalURL initial) {
        this.add(initial);
    }

    // keep a hash of the completed URLs
    // these won't be refetched
    private HashSet<String> completed = new HashSet<>();

    private Optional<Integer> limit = Optional.empty();

    private long blockedUntil = -1;

    private int delay = -1;

    private long lastProduced = 0;

    @Override
    public synchronized int getInProcess(long now) {
        // Heap iteration is unordered: every entry can contain an outstanding lease.
        Iterator<InternalURL> iter = this.iterator();
        int inproc = 0;
        while (iter.hasNext()) {
            InternalURL iu = iter.next();
            if (iu.heldUntil > now) inproc++;
        }
        return inproc;
    }

    @Override
    public synchronized boolean contains(Object iu) {
        // been fetched before?
        if (completed.contains(((InternalURL) iu).url)) {
            return true;
        }
        return super.contains(iu);
    }

    public synchronized void addToCompleted(String url) {
        completed.add(url);
    }

    @Override
    public synchronized int getCountCompleted() {
        return completed.size();
    }

    @Override
    public synchronized void setBlockedUntil(long until) {
        blockedUntil = until;
    }

    @Override
    public synchronized long getBlockedUntil() {
        return blockedUntil;
    }

    @Override
    public synchronized void setDelay(int delayRequestable) {
        this.delay = delayRequestable;
    }

    @Override
    public synchronized long getLastProduced() {
        return lastProduced;
    }

    @Override
    public synchronized void setLastProduced(long lastProduced) {
        this.lastProduced = lastProduced;
    }

    @Override
    public synchronized int getDelay() {
        return delay;
    }

    @Override
    public synchronized int countActive() {
        return this.size();
    }

    public synchronized boolean isCompleted(String url) {
        return completed.contains(url);
    }

    @Override
    public synchronized void setCrawlLimit(int crawlLimit) {
        if (crawlLimit == 0) {
            limit = Optional.empty();
        } else {
            limit = Optional.of(crawlLimit);
        }
    }

    @Override
    public synchronized Boolean isLimitReached() {
        if (limit.isEmpty()) {
            return false;
        }

        return getCountCompleted() >= limit.get();
    }

    /**
     * @return The unmodifiable set of completed URLs
     */
    public synchronized Set<String> getCompleted() {
        return Collections.unmodifiableSet(new HashSet<>(completed));
    }
}
