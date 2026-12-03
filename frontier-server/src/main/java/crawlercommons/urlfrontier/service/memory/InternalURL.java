// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.io.Serializable;
import java.time.Instant;

/**
 * Immutable URL identity, schedule and owned Protobuf bytes, with queue-guarded leases.
 * Equality is URL-only; natural order additionally uses the next fetch date.
 * The explicit serialized identity and persisted field names are retained.
 */
class InternalURL implements Comparable<InternalURL>, Serializable {
    // Preserve the upstream serialized identity when changing non-private helper methods.
    private static final long serialVersionUID = -5236652182334996991L;

    final long nextFetchDate;
    final String url;
    private final byte[] serialised;
    final String crawlID;

    // this is set when the URL is sent for processing
    // so that a subsequent call to getURLs does not send it again
    private long heldUntil = -1;
    private transient Object leaseOwner;

    private InternalURL(URLInfo info, long due) {
        nextFetchDate = due;
        url = info.getUrl();
        crawlID = info.getCrawlID();
        serialised = info.toByteArray();
    }

    /*
     * Returns the key if any, whether it is a discovered URL or not and an internal
     * object to represent it
     **/
    static Parsed from(URLItem i) {
        if (!i.hasDiscovered() && !i.hasKnown())
            throw new IllegalArgumentException("URL item requires a payload");
        boolean discovered = i.hasDiscovered();
        URLInfo info = discovered ? i.getDiscovered().getInfo() : i.getKnown().getInfo();
        if (info.getUrl().isEmpty())
            throw new IllegalArgumentException("URL must not be empty");
        long due = discovered ? Instant.now().getEpochSecond() : i.getKnown().getRefetchableFromDate();
        return new Parsed(info.getKey(), discovered, new InternalURL(info, due));
    }

    /**
     * Named conversion result; queue policy stays in MemoryFrontierService.
     * @author Стефан Колесников
     * @author GPT-6.1 Sol
     */
    static final class Parsed {
        final String key;
        final boolean discovered;
        final InternalURL url;

        private Parsed(String key, boolean discovered, InternalURL url) {
            this.key = key;
            this.discovered = discovered;
            this.url = url;
        }
    }

    @Override
    public int compareTo(InternalURL arg0) {
        int comp = Long.compare(nextFetchDate, arg0.nextFetchDate);
        if (comp == 0) {
            return url.compareTo(arg0.url);
        }
        return comp;
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof InternalURL && url.equals(((InternalURL) obj).url);
    }

    // All lease operations are protected by the owning queue monitor.
    long leaseExpiresAt() {
        return heldUntil;
    }

    Object reserve(long until) {
        leaseOwner = new Object();
        heldUntil = until;
        return leaseOwner;
    }

    void release(Object owner) {
        if (owner != null && leaseOwner == owner) {
            heldUntil = -1;
            leaseOwner = null;
        }
    }

    @Override
    public int hashCode() {
        return url.hashCode();
    }

    public URLInfo toURLInfo(QueueWithinCrawl prefixed_key) throws InvalidProtocolBufferException {
        URLInfo unfrozen = URLInfo.parseFrom(serialised);
        return URLInfo.newBuilder()
            .setKey(prefixed_key.getQueue())
            .setCrawlID(prefixed_key.getCrawlid())
            .setUrl(url)
            .putAllMetadata(unfrozen.getMetadataMap())
            .build();
    }
}
