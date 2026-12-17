// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.service.QueueInterface;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public class QueueMetadata implements QueueInterface {

    public QueueMetadata() {}

    /** Observation only: unlike getInProcess/isHeld this never removes expired leases. */
    public synchronized java.util.Set<String> heldURLsAt(long now) {
        return new java.util.HashSet<>(leaseExpiriesAt(now).keySet());
    }

    public synchronized java.util.Map<String, Long> leaseExpiriesAt(long now) {
        java.util.Map<String, Long> result = new java.util.HashMap<>();
        beingProcessed.forEach((url, hold) -> {
            if (hold.until > now) result.put(url, hold.until);
        });
        return result;
    }

    /** number of URLs that are not scheduled anymore * */
    private final AtomicInteger completed = new AtomicInteger(0);

    /** number of URLs scheduled in the queue * */
    private final AtomicInteger active = new AtomicInteger(0);

    private volatile int limit;

    private volatile long blockedUntil = -1;

    private volatile int delay = -1;

    private volatile long lastProduced = 0;

    private final Map<String, Hold> beingProcessed = new LinkedHashMap<>();

    /**
     * Идентичность объекта различает две выдачи даже при совпадающем сроке.
     * Только локальная запись v1: она не переживает перезапуск и не является
     * доказательством запуска задания или версией результата, полученного по RPC.
     */
    static final class Hold {
        final String url;
        final long until;
        final long issued;
        final long previous;

        Hold(String url, long until, long issued, long previous) {
            this.url = url;
            this.until = until;
            this.issued = issued;
            this.previous = previous;
        }
    }

    @Override
    public synchronized int getInProcess(long now) {
        beingProcessed.values().removeIf(hold -> hold.until <= now);
        return beingProcessed.size();
    }

    /** Полный обход истёкших записей нужен лишь при возможном исчерпании лимита. */
    synchronized boolean hasCapacity(int maximum, long now) {
        return beingProcessed.size() < maximum || getInProcess(now) < maximum;
    }

    public synchronized void holdUntil(String url, long timeinSec) {
        beingProcessed.put(url, new Hold(url, timeinSec, lastProduced, lastProduced));
    }

    public synchronized boolean isHeld(String url, long now) {
        Hold hold = beingProcessed.get(url);
        if (hold == null) return false;
        if (hold.until > now) return true;
        beingProcessed.remove(url);
        return false;
    }

    /** Вызывающий проверяет доступность URL под тем же монитором. */
    synchronized Hold reserve(String url, long now, int seconds) {
        Hold hold = new Hold(url, Math.addExact(now, seconds), now, lastProduced);
        beingProcessed.put(url, hold);
        lastProduced = now;
        return hold;
    }

    synchronized boolean owns(Hold hold) {
        return beingProcessed.get(hold.url) == hold;
    }

    /** Только до попытки уведомления. Не затрагивает последующий статус или новую выдачу. */
    synchronized void releaseUnsent(Hold hold) {
        if (beingProcessed.remove(hold.url, hold) && lastProduced == hold.issued) {
            lastProduced = hold.previous;
        }
    }

    public synchronized void removeFromProcessed(String url) {
        beingProcessed.remove(url);
    }

    @Override
    public int getCountCompleted() {
        return completed.get();
    }

    @Override
    public void setBlockedUntil(long until) {
        blockedUntil = until;
    }

    @Override
    public long getBlockedUntil() {
        return blockedUntil;
    }

    @Override
    public int getDelay() {
        return delay;
    }

    @Override
    public void setDelay(int delayRequestable) {
        this.delay = delayRequestable;
    }

    @Override
    public long getLastProduced() {
        return lastProduced;
    }

    @Override
    public void setLastProduced(long lastProduced) {
        this.lastProduced = lastProduced;
    }

    public void decrementActive() {
        active.decrementAndGet();
    }

    public void decrementCompleted() { completed.decrementAndGet(); }

    public void incrementActive() {
        active.incrementAndGet();
    }

    public void setActiveCount(int value) {
        active.set(value);
    }

    public void setCompletedCount(int value) {
        completed.set(value);
    }

    public void incrementCompleted() {
        completed.incrementAndGet();
    }

    @Override
    public int countActive() {
        return active.get();
    }

    @Override
    public void setCrawlLimit(int crawlLimit) {
        limit = crawlLimit;
    }

    @Override
    public Boolean isLimitReached() {
        int currentLimit = limit;
        return currentLimit != 0 && getCountCompleted() >= currentLimit;
    }
}
