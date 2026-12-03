// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.io.Serializable;
import java.time.Instant;

/**
 * simpler than the objects from gRPC + sortable and have equals based on URL only. The metadata key
 * values are compressed into a single byte array.
 */
class InternalURL implements Comparable<InternalURL>, Serializable {

    // Preserve the upstream serialized identity when changing non-private helper methods.
    private static final long serialVersionUID = -5236652182334996991L;

    final long nextFetchDate;
    final String url;
    final byte[] serialised;
    final String crawlID;

    // this is set when the URL is sent for processing
    // so that a subsequent call to getURLs does not send it again
    public long heldUntil = -1;

    private InternalURL(URLInfo info, long due) {
        nextFetchDate = due; url = info.getUrl(); crawlID = info.getCrawlID();
        serialised = info.toByteArray();
    }

    /*
     * Returns the key if any, whether it is a discovered URL or not and an internal
     * object to represent it
     **/
    static Parsed from(URLItem i) {
        if (!i.hasDiscovered() && !i.hasKnown()) throw new IllegalArgumentException("URL item requires a payload");
        boolean discovered = i.hasDiscovered();
        URLInfo info = discovered ? i.getDiscovered().getInfo() : i.getKnown().getInfo();
        if (info.getUrl().isEmpty()) throw new IllegalArgumentException("URL must not be empty");
        long due = discovered ? Instant.now().getEpochSecond() : i.getKnown().getRefetchableFromDate();
        return new Parsed(info.getKey(), discovered, new InternalURL(info, due));
    }

    /** Named conversion result; queue policy stays in MemoryFrontierService.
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

    void setHeldUntil(long t) {
        heldUntil = t;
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
