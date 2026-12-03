// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import crawlercommons.urlfrontier.service.QueueInterface;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Consumer;

public class URLQueue extends PriorityQueue<InternalURL> implements QueueInterface {
    private static final long serialVersionUID = 1787185139558575689L;

    // Service operations lock this queue for compound heap/lease changes; metadata uses the same monitor.

    URLQueue() {}

    public URLQueue(InternalURL initial) {
        this.add(initial);
    }

    // keep a hash of the completed URLs
    // these won't be refetched
    private HashSet<String> completed = new HashSet<>();

    private int crawlLimit;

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
            if (iu.leaseExpiresAt() > now)
                inproc++;
        }
        return inproc;
    }

    @Override
    public synchronized boolean contains(Object iu) {
        if (!(iu instanceof InternalURL))
            return false;
        if (completed.contains(((InternalURL) iu).url)) {
            return true;
        }
        return super.contains(iu);
    }

    public synchronized void addToCompleted(String url) {
        java.util.Objects.requireNonNull(url, "url");
        super.removeIf(item -> item.url.equals(url));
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
        if (crawlLimit < 0)
            throw new IllegalArgumentException("Crawl limit must not be negative");
        this.crawlLimit = crawlLimit;
    }

    @Override
    public synchronized Boolean isLimitReached() {
        return crawlLimit > 0 && getCountCompleted() >= crawlLimit;
    }

    /**
     * @return The unmodifiable set of completed URLs
     */
    public synchronized Set<String> getCompleted() {
        return Collections.unmodifiableSet(new HashSet<>(completed));
    }
    synchronized void reschedule(InternalURL item) {
        super.remove(item);
        completed.remove(item.url);
        super.add(item);
    }

    synchronized int capacity(long now, int requested) {
        int held = getInProcess(now);
        int available = Math.max(0, requested - held);
        return crawlLimit > 0
            ? (int) Math.min(available, Math.max(0L, (long) crawlLimit - completed.size() - held))
            : available;
    }

    // The caller holds the queue monitor; no copy of the complete set is retained for a page.
    synchronized void visitCompleted(Consumer<String> visitor) {
        completed.forEach(visitor);
    }

    private void readObject(java.io.ObjectInputStream input)
        throws java.io.IOException, ClassNotFoundException {
        input.defaultReadObject();
        if (crawlLimit < 0 || completed == null)
            throw new java.io.InvalidObjectException("Invalid queue state");
    }
}
